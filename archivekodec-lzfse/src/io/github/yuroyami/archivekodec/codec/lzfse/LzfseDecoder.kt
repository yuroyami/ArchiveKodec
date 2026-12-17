/*
 * Ported from Apple's LZFSE reference implementation (https://github.com/lzfse/lzfse,
 * lzfse_decode_base.c, lzfse_fse.c, lzfse_fse.h, lzfse_internal.h and lzvn_decode_base.c).
 *
 * Copyright (c) 2015-2016, Apple Inc. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted
 * provided that the following conditions are met:
 *
 * 1.  Redistributions of source code must retain the above copyright notice, this list of
 *     conditions and the following disclaimer.
 *
 * 2.  Redistributions in binary form must reproduce the above copyright notice, this list of
 *     conditions and the following disclaimer in the documentation and/or other materials
 *     provided with the distribution.
 *
 * 3.  Neither the name of the copyright holder(s) nor the names of any contributors may be used
 *     to endorse or promote products derived from this software without specific prior written
 *     permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
 * IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
 * FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR
 * CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
 * WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN
 * ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package io.github.yuroyami.archivekodec.codec.lzfse

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.LzOutput

private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("lzfse: $message", offset)

/**
 * Decodes LZFSE streams: a sequence of blocks, each named by a four-byte magic (`bvx-` raw,
 * `bvx1` and `bvx2` LZFSE, `bvxn` LZVN), ending with `bvx$`. Matches may reach back into earlier
 * blocks, at most [WINDOW] bytes, so a sliding output of that size is enough. An LZFSE block is
 * held whole while it decodes: at most [MAX_PAYLOAD] bytes of each of its two payloads, the
 * literals and the tables, which is [MEMORY] with the window. An LZVN block's payload is held
 * whole too and counts against [ArchiveLimits.maxDecoderMemory].
 */
internal class LzfseDecoder(private val input: SourceBuffer, private val out: LzOutput, private val limits: ArchiveLimits) {
    private val literalTable = IntArray(LITERAL_STATES)
    private val lTable = IntArray(L_STATES)
    private val lBase = IntArray(L_STATES)
    private val mTable = IntArray(M_STATES)
    private val mBase = IntArray(M_STATES)
    private val dTable = IntArray(D_STATES)
    private val dBase = IntArray(D_STATES)
    private val literals = ByteArray(LITERALS_PER_BLOCK + 64)
    private val freq = IntArray(L_SYMBOLS + M_SYMBOLS + D_SYMBOLS + LITERAL_SYMBOLS)
    private val chunk = ByteArray(64 * 1024)

    /** Decode one stream, up to and including its end-of-stream block. */
    fun decodeStream() {
        val start = input.streamPosition
        while (true) {
            val at = input.streamPosition
            if (!input.ensure(4)) fail(if (at == start) "empty input" else "stream ends without an end-of-stream block", at)
            val magic = u32(input.buffer, input.position)
            input.position += 4
            when (magic) {
                END_OF_STREAM -> return
                UNCOMPRESSED -> raw(at)
                LZVN -> lzvnBlock(at)
                V1, V2 -> lzfseBlock(magic, at)
                else -> fail("unknown block magic 0x${magic.toString(16)}", at)
            }
        }
    }

    private fun readU32(what: String): Long {
        if (!input.ensure(4)) fail("$what is truncated", input.streamPosition)
        val v = u32(input.buffer, input.position).toLong() and 0xFFFFFFFFL
        input.position += 4
        return v
    }

    private fun raw(at: Long) {
        var left = readU32("raw block header")
        limits.checkOutputSize(out.produced + left)
        while (left > 0) {
            val n = minOf(left, chunk.size.toLong()).toInt()
            input.readFully(chunk, 0, n, "lzfse raw block")
            out.put(chunk, 0, n)
            left -= n
        }
    }

    private fun lzvnBlock(at: Long) {
        val rawBytes = readU32("LZVN block header")
        val payloadBytes = readU32("LZVN block header")
        if (payloadBytes > limits.maxDecoderMemory - MEMORY) {
            throw DecompressionBombException("lzfse: a $payloadBytes B LZVN block exceeds the decoder memory limit ${limits.maxDecoderMemory} B", at, null, null)
        }
        limits.checkOutputSize(out.produced + rawBytes)
        if (payloadBytes > Int.MAX_VALUE - 16) fail("LZVN block of $payloadBytes B is too large", at)
        val payload = readPayload(payloadBytes.toInt(), "LZVN block")
        val before = out.produced
        val end = Lzvn.decode(payload, 0, payload.size, out, rawBytes, at + 12)
        if (end != payload.size) fail("LZVN block has ${payload.size - end} B after its end marker", at)
        if (out.produced - before != rawBytes) fail("LZVN block decoded ${out.produced - before} B, not $rawBytes", at)
    }

    /**
     * Read [n] payload bytes after [prefix] zero bytes, growing with what the input actually holds.
     * The FSE reader's last refill may load up to 7 bytes before its payload, bits it never uses,
     * so the reference reads into what precedes the payload; here those bytes are zeros.
     */
    private fun readPayload(n: Int, what: String, prefix: Int = 0): ByteArray {
        val builder = ByteArrayBuilder(minOf(n + prefix, 1 shl 16))
        if (prefix > 0) builder.append(ByteArray(prefix))
        var left = n
        while (left > 0) {
            val k = minOf(left, chunk.size)
            input.readFully(chunk, 0, k, "lzfse $what")
            builder.append(chunk, 0, k)
            left -= k
        }
        return builder.takeByteArray()
    }

    private fun lzfseBlock(magic: Int, at: Long) {
        val rawBytes: Long
        val nLiterals: Int
        val nMatches: Int
        val literalPayload: Long
        val lmdPayload: Long
        val literalBits: Int
        val lmdBits: Int
        val literalState = IntArray(4)
        val lState: Int
        val mState: Int
        val dState: Int
        if (magic == V2) {
            if (!input.ensure(28)) fail("block header is truncated", at)
            val b = input.buffer
            val p = input.position
            rawBytes = u32(b, p).toLong() and 0xFFFFFFFFL
            val v0 = u64(b, p + 4)
            val v1 = u64(b, p + 12)
            val v2 = u64(b, p + 20)
            input.position += 28
            nLiterals = field(v0, 0, 20)
            literalPayload = field(v0, 20, 20).toLong()
            nMatches = field(v0, 40, 20)
            literalBits = field(v0, 60, 3) - 7
            for (i in 0 until 4) literalState[i] = field(v1, 10 * i, 10)
            lmdPayload = field(v1, 40, 20).toLong()
            lmdBits = field(v1, 60, 3) - 7
            val headerSize = (v2 and 0xFFFFFFFFL)
            lState = field(v2, 32, 10)
            mState = field(v2, 42, 10)
            dState = field(v2, 52, 10)
            if (headerSize < 32 || headerSize > 32 + 2 * freq.size) fail("block header size $headerSize is out of range", at)
            val tableBytes = (headerSize - 32).toInt()
            if (!input.ensure(tableBytes)) fail("block header is truncated", at)
            decodeFrequencies(input.buffer, input.position, tableBytes, at)
            input.position += tableBytes
        } else {
            // The C structure, padded to a multiple of four bytes, is the header.
            val b = ByteArray(V1_HEADER)
            input.readFully(b, 4, V1_HEADER - 4, "lzfse block header")
            val p = 0
            rawBytes = u32(b, p + 4).toLong() and 0xFFFFFFFFL
            nLiterals = u32(b, p + 12).toCheckedInt(at)
            nMatches = u32(b, p + 16).toCheckedInt(at)
            literalPayload = u32(b, p + 20).toLong() and 0xFFFFFFFFL
            lmdPayload = u32(b, p + 24).toLong() and 0xFFFFFFFFL
            literalBits = u32(b, p + 28)
            for (i in 0 until 4) literalState[i] = u16(b, p + 32 + 2 * i)
            lmdBits = u32(b, p + 40)
            lState = u16(b, p + 44)
            mState = u16(b, p + 46)
            dState = u16(b, p + 48)
            for (i in freq.indices) freq[i] = u16(b, p + 50 + 2 * i)
        }
        if (nLiterals > LITERALS_PER_BLOCK || nMatches > MATCHES_PER_BLOCK) fail("block declares too many literals or matches", at)
        if (literalState.any { it >= LITERAL_STATES } || lState >= L_STATES || mState >= M_STATES || dState >= D_STATES) {
            fail("block header has an initial state out of range", at)
        }
        if (literalPayload > MAX_PAYLOAD || lmdPayload > MAX_PAYLOAD) fail("block payload is larger than any encoder writes", at)
        limits.checkOutputSize(out.produced + rawBytes)
        checkFrequencies(0, L_SYMBOLS, L_STATES, at)
        checkFrequencies(L_SYMBOLS, M_SYMBOLS, M_STATES, at)
        checkFrequencies(L_SYMBOLS + M_SYMBOLS, D_SYMBOLS, D_STATES, at)
        checkFrequencies(L_SYMBOLS + M_SYMBOLS + D_SYMBOLS, LITERAL_SYMBOLS, LITERAL_STATES, at)
        initDecoderTable()
        initValueTable(0, L_SYMBOLS, L_STATES, L_EXTRA_BITS, L_BASE_VALUE, lTable, lBase)
        initValueTable(L_SYMBOLS, M_SYMBOLS, M_STATES, M_EXTRA_BITS, M_BASE_VALUE, mTable, mBase)
        initValueTable(L_SYMBOLS + M_SYMBOLS, D_SYMBOLS, D_STATES, D_EXTRA_BITS, D_BASE_VALUE, dTable, dBase)

        val literalBytes = readPayload(literalPayload.toInt(), "literal payload", PAD)
        val lmdBytes = readPayload(lmdPayload.toInt(), "match payload", PAD)

        // Literals, four interleaved FSE states, read backwards from the end of their payload.
        val lit = FseIn(literalBytes, PAD, literalBytes.size, at)
        lit.init(literalBits)
        var s0 = literalState[0]
        var s1 = literalState[1]
        var s2 = literalState[2]
        var s3 = literalState[3]
        var i = 0
        while (i < nLiterals) {
            lit.flush()
            var e = literalTable[s0]; s0 = (e shr 16) + lit.pull(e and 0xFF); literals[i] = (e ushr 8).toByte()
            e = literalTable[s1]; s1 = (e shr 16) + lit.pull(e and 0xFF); literals[i + 1] = (e ushr 8).toByte()
            e = literalTable[s2]; s2 = (e shr 16) + lit.pull(e and 0xFF); literals[i + 2] = (e ushr 8).toByte()
            e = literalTable[s3]; s3 = (e shr 16) + lit.pull(e and 0xFF); literals[i + 3] = (e ushr 8).toByte()
            i += 4
        }

        // Literal length, match length and distance triples, read backwards like the literals.
        val lmd = FseIn(lmdBytes, PAD, lmdBytes.size, at)
        lmd.init(lmdBits)
        var ls = lState
        var ms = mState
        var ds = dState
        var d = -1
        var litPos = 0
        val before = out.produced
        repeat(nMatches) {
            lmd.flush()
            var e = lTable[ls]
            var vb = (e ushr 8) and 0xFF
            var bits = lmd.pull(e and 0xFF)
            val l = lBase[ls] + (bits and ((1 shl vb) - 1))
            ls = (e shr 16) + (bits ushr vb)
            e = mTable[ms]
            vb = (e ushr 8) and 0xFF
            bits = lmd.pull(e and 0xFF)
            val m = mBase[ms] + (bits and ((1 shl vb) - 1))
            ms = (e shr 16) + (bits ushr vb)
            e = dTable[ds]
            vb = (e ushr 8) and 0xFF
            bits = lmd.pull(e and 0xFF)
            val newD = dBase[ds] + (bits and ((1 shl vb) - 1))
            ds = (e shr 16) + (bits ushr vb)
            if (newD != 0) d = newD
            if (litPos + l > nLiterals) fail("literal run reaches past the block's literals", at)
            out.put(literals, litPos, l)
            litPos += l
            if (d <= 0 || !out.hasDistance(d - 1)) fail("match distance $d reaches before the start of the output", at)
            if (m > 0) out.copy(d - 1, m)
        }
        if (out.produced - before != rawBytes) fail("block decoded ${out.produced - before} B, not $rawBytes", at)
    }

    /** Unpack a `bvx2` header's frequency tables: a variable-length code of 2 to 14 bits per value. */
    private fun decodeFrequencies(b: ByteArray, from: Int, length: Int, at: Long) {
        if (length == 0) {
            freq.fill(0)
            return
        }
        var p = from
        val end = from + length
        var accum = 0L
        var accumBits = 0
        for (i in freq.indices) {
            while (p < end && accumBits + 8 <= 32) {
                accum = accum or ((b[p].toLong() and 0xFF) shl accumBits)
                accumBits += 8
                p++
            }
            val low = (accum and 31).toInt()
            val n = FREQ_NBITS[low]
            freq[i] = when (n) {
                8 -> 8 + ((accum ushr 4) and 0xF).toInt()
                14 -> 24 + ((accum ushr 4) and 0x3FF).toInt()
                else -> FREQ_VALUE[low]
            }
            if (n > accumBits) fail("frequency tables are truncated", at)
            accum = accum ushr n
            accumBits -= n
        }
        if (accumBits >= 8 || p != end) fail("frequency tables do not fill their header exactly", at)
    }

    private fun checkFrequencies(from: Int, count: Int, states: Int, at: Long) {
        var sum = 0
        for (i in from until from + count) sum += freq[i]
        if (sum > states) fail("frequencies sum to $sum, more than $states states", at)
    }

    /** The literal decoder: per state, bits to read (0..7), symbol (8..15) and next-state base (16..31). */
    private fun initDecoderTable() {
        literalTable.fill(0)
        val nClz = LITERAL_STATES.countLeadingZeroBits()
        var t = 0
        for (i in 0 until LITERAL_SYMBOLS) {
            val f = freq[L_SYMBOLS + M_SYMBOLS + D_SYMBOLS + i]
            if (f == 0) continue
            val k = f.countLeadingZeroBits() - nClz
            val j0 = ((2 * LITERAL_STATES) shr k) - f
            for (j in 0 until f) {
                literalTable[t++] = if (j < j0) {
                    k or (i shl 8) or ((((f + j) shl k) - LITERAL_STATES) shl 16)
                } else {
                    (k - 1) or (i shl 8) or (((j - j0) shl (k - 1)) shl 16)
                }
            }
        }
    }

    /** A value decoder: per state, total bits (0..7), extra value bits (8..15), next-state base (16..31); [base] the value base. */
    private fun initValueTable(from: Int, symbols: Int, states: Int, extra: IntArray, values: IntArray, table: IntArray, base: IntArray) {
        table.fill(0)
        base.fill(0)
        val nClz = states.countLeadingZeroBits()
        var t = 0
        for (i in 0 until symbols) {
            val f = freq[from + i]
            if (f == 0) continue
            val k = f.countLeadingZeroBits() - nClz
            val j0 = ((2 * states) shr k) - f
            for (j in 0 until f) {
                table[t] = if (j < j0) {
                    (k + extra[i]) or (extra[i] shl 8) or ((((f + j) shl k) - states) shl 16)
                } else {
                    (k - 1 + extra[i]) or (extra[i] shl 8) or (((j - j0) shl (k - 1)) shl 16)
                }
                base[t] = values[i]
                t++
            }
        }
    }

    internal companion object {
        /** The farthest an LZFSE match reaches back: the largest distance base plus its extra bits. */
        const val WINDOW = 1 shl 18
        const val MAX_PAYLOAD = 1L shl 20
        const val PAD = 8

        /** Window, tables, literals and both payloads of one block. */
        const val MEMORY = WINDOW + (1L shl 20) + 2 * MAX_PAYLOAD + 64 * 1024

        const val END_OF_STREAM = 0x24787662
        const val UNCOMPRESSED = 0x2d787662
        const val V1 = 0x31787662
        const val V2 = 0x32787662
        const val LZVN = 0x6e787662
        const val V1_HEADER = 772

        const val L_SYMBOLS = 20
        const val M_SYMBOLS = 20
        const val D_SYMBOLS = 64
        const val LITERAL_SYMBOLS = 256
        const val L_STATES = 64
        const val M_STATES = 64
        const val D_STATES = 256
        const val LITERAL_STATES = 1024
        const val MATCHES_PER_BLOCK = 10000
        const val LITERALS_PER_BLOCK = 4 * MATCHES_PER_BLOCK

        val FREQ_NBITS = intArrayOf(2, 3, 2, 5, 2, 3, 2, 8, 2, 3, 2, 5, 2, 3, 2, 14, 2, 3, 2, 5, 2, 3, 2, 8, 2, 3, 2, 5, 2, 3, 2, 14)
        val FREQ_VALUE = intArrayOf(0, 2, 1, 4, 0, 3, 1, -1, 0, 2, 1, 5, 0, 3, 1, -1, 0, 2, 1, 6, 0, 3, 1, -1, 0, 2, 1, 7, 0, 3, 1, -1)

        val L_EXTRA_BITS = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 3, 5, 8)
        val L_BASE_VALUE = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 20, 28, 60)
        val M_EXTRA_BITS = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3, 5, 8, 11)
        val M_BASE_VALUE = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 24, 56, 312)
        val D_EXTRA_BITS = IntArray(64) { if (it < 4) 0 else (it - 4) / 4 + 1 }
        val D_BASE_VALUE = intArrayOf(
            0, 1, 2, 3, 4, 6, 8, 10, 12, 16,
            20, 24, 28, 36, 44, 52, 60, 76, 92, 108,
            124, 156, 188, 220, 252, 316, 380, 444, 508, 636,
            764, 892, 1020, 1276, 1532, 1788, 2044, 2556, 3068, 3580,
            4092, 5116, 6140, 7164, 8188, 10236, 12284, 14332, 16380, 20476,
            24572, 28668, 32764, 40956, 49148, 57340, 65532, 81916, 98300, 114684,
            131068, 163836, 196604, 229372,
        )

        fun u16(b: ByteArray, p: Int): Int = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
        fun u32(b: ByteArray, p: Int): Int = u16(b, p) or (u16(b, p + 2) shl 16)
        fun u64(b: ByteArray, p: Int): Long = (u32(b, p).toLong() and 0xFFFFFFFFL) or (u32(b, p + 4).toLong() shl 32)
        fun field(v: Long, offset: Int, bits: Int): Int = ((v ushr offset) and ((1L shl bits) - 1)).toInt()
        private fun Int.toCheckedInt(at: Long): Int = if (this < 0) fail("block header count is out of range", at) else this
    }
}

/**
 * FSE's backward bit reader: an accumulator of 56 to 63 bits, refilled a whole byte count at a
 * time from the end of [buffer] towards [start].
 */
internal class FseIn(private val buffer: ByteArray, private val start: Int, end: Int, private val at: Long) {
    private var accum = 0L
    private var bits = 0
    private var pos = end

    /**
     * Load the first word; [n] (-7..0) is the count of padding bits the encoder left at its top.
     * Like the reference decoder, which reads the bytes before a short payload from the block
     * header, the word may reach into the [LzfseDecoder.PAD] zero bytes before [start]; a valid
     * stream never consumes them.
     */
    fun init(n: Int) {
        if (n != 0) {
            if (pos < start - LzfseDecoder.PAD + 8) fail("bit stream is shorter than its first word", at)
            pos -= 8
            accum = load(pos, 8)
            bits = n + 64
        } else {
            if (pos < start - LzfseDecoder.PAD + 7) fail("bit stream is shorter than its first word", at)
            pos -= 7
            accum = load(pos, 7)
            bits = 56
        }
        if (bits < 56 || bits >= 64 || (accum ushr bits) != 0L) fail("bit stream does not start where its header says", at)
    }

    fun flush() {
        val n = (63 - bits) and -8
        if (n == 0) return
        val p = pos - (n shr 3)
        if (p < start - LzfseDecoder.PAD) fail("bit stream is truncated", at)
        pos = p
        accum = (accum shl n) or load(p, n shr 3)
        bits += n
    }

    fun pull(n: Int): Int {
        if (n > bits) fail("bit stream is exhausted", at)
        bits -= n
        val result = (accum ushr bits).toInt()
        accum = accum and ((1L shl bits) - 1)
        return result
    }

    private fun load(p: Int, count: Int): Long {
        var v = 0L
        for (i in 0 until count) v = v or ((buffer[p + i].toLong() and 0xFF) shl (8 * i))
        return v
    }
}
