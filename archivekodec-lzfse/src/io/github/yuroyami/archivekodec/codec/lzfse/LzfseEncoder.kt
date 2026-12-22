/*
 * Ported from Apple's LZFSE reference implementation (https://github.com/lzfse/lzfse,
 * lzfse_encode.c, lzfse_encode_base.c, lzfse_fse.c, lzfse_fse.h).
 * Copyright (c) 2015-2016, Apple Inc. All rights reserved.
 * BSD 3-Clause license; the full notice is in LzfseDecoder.kt and the NOTICE file.
 */
package io.github.yuroyami.archivekodec.codec.lzfse

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.util.commonLength
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.D_BASE_VALUE
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.D_EXTRA_BITS
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.D_STATES
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.D_SYMBOLS
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.LITERALS_PER_BLOCK
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.LITERAL_STATES
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.LITERAL_SYMBOLS
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.L_BASE_VALUE
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.L_EXTRA_BITS
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.L_STATES
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.L_SYMBOLS
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.MATCHES_PER_BLOCK
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.M_BASE_VALUE
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.M_EXTRA_BITS
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.M_STATES
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseDecoder.Companion.M_SYMBOLS

/**
 * The encoder of `lzfse -encode`: `lzfse_encode_buffer` with an output buffer large enough,
 * which is what the tool ends up calling, so the bytes are the tool's. Input under 8 bytes is
 * stored; under 4 KiB it is one LZVN block, or stored if that is no smaller; else LZFSE `bvx2`
 * blocks from a 4-way hash of 4-byte matches.
 */
internal class LzfseEncoder private constructor(private val src: ByteArray, private val out: LzfseOut) : WindowEncoder {
    // The history: HASH_WIDTH positions and 4-byte values per hash, the most recent first.
    private val historyPos = IntArray(HASH_VALUES * HASH_WIDTH) { INVALID_POS }
    private val historyValue = IntArray(HASH_VALUES * HASH_WIDTH)

    private var srcEnd = 0
    private var at = 0
    private var srcLiteral = 0
    private var pendingPos = 0
    private var pendingRef = 0
    private var pendingLength = 0

    // One block's matches and literals.
    private var nMatches = 0
    private var nLiterals = 0
    private val lValues = IntArray(MATCHES_PER_BLOCK)
    private val mValues = IntArray(MATCHES_PER_BLOCK)
    private val dValues = IntArray(MATCHES_PER_BLOCK)
    private val literals = ByteArray(LITERALS_PER_BLOCK + 64)

    private val lFreq = IntArray(L_SYMBOLS)
    private val mFreq = IntArray(M_SYMBOLS)
    private val dFreq = IntArray(D_SYMBOLS)
    private val literalFreq = IntArray(LITERAL_SYMBOLS)
    private val lTable = FseEncoderTable(L_SYMBOLS)
    private val mTable = FseEncoderTable(M_SYMBOLS)
    private val dTable = FseEncoderTable(D_SYMBOLS)
    private val literalTable = FseEncoderTable(LITERAL_SYMBOLS)

    // One byte more than the longest distance, since a match grows backward while a byte is before it.
    override val keepFrom: Int get() = maxOf(0, minOf(srcLiteral, at) - MAX_D_VALUE - 1)

    override fun slide(by: Int) {
        at -= by
        srcLiteral -= by
        pendingPos -= by
        pendingRef -= by
        // Positions this old are out of reach whatever they are.
        for (i in historyPos.indices) historyPos[i] = maxOf(INVALID_POS, historyPos[i] - by)
    }

    override fun encode(end: Int, until: Int) {
        srcEnd = end
        var pos = at
        while (pos < until) {
            val x = load4(src, pos)
            val line = hashX(x) * HASH_WIDTH
            if (pos >= srcLiteral) searchAt(pos, x, line)
            for (k in line + HASH_WIDTH - 1 downTo line + 1) {
                historyPos[k] = historyPos[k - 1]
                historyValue[k] = historyValue[k - 1]
            }
            historyPos[line] = pos
            historyValue[line] = x
            pos++
        }
        at = pos
    }

    private fun searchAt(pos: Int, x: Int, line: Int) {
        var inPos = pos
        var inRef = 0
        var inLength = 0
        for (k in 0 until HASH_WIDTH) {
            if (historyValue[line + k] != x) continue
            val ref = historyPos[line + k]
            if (ref + MAX_D_VALUE < pos) continue
            // liblzfse compares eight bytes at a time while eight remain past the last ones.
            val length = 4 + commonLength(src, ref + 4, pos + 4, (srcEnd - pos - 12 + 7) / 8 * 8)
            if (length > inLength) {
                inLength = length
                inRef = ref
            }
        }
        if (inLength == 0) {
            if (pos - srcLiteral > 8 * MAX_L_VALUE) {
                if (pendingLength > 0) {
                    backendMatch(pendingPos, pendingRef, pendingLength)
                    pendingLength = 0; pendingPos = 0; pendingRef = 0
                } else {
                    backendLiterals(MAX_L_VALUE)
                }
            }
            return
        }
        if (inLength > MAX_MATCH_LENGTH) inLength = MAX_MATCH_LENGTH
        while (inPos > srcLiteral && inRef > 0 && src[inRef - 1] == src[inPos - 1]) {
            inPos--
            inRef--
        }
        inLength += pos - inPos
        if (inLength >= GOOD_MATCH) {
            backendMatch(inPos, inRef, inLength)
            pendingLength = 0; pendingPos = 0; pendingRef = 0
            return
        }
        if (pendingLength == 0) {
            pendingPos = inPos; pendingRef = inRef; pendingLength = inLength
            return
        }
        if (pendingPos + pendingLength <= inPos) {
            backendMatch(pendingPos, pendingRef, pendingLength)
            pendingPos = inPos; pendingRef = inRef; pendingLength = inLength
            return
        }
        if (inLength > pendingLength) backendMatch(inPos, inRef, inLength)
        else backendMatch(pendingPos, pendingRef, pendingLength)
        pendingLength = 0; pendingPos = 0; pendingRef = 0
    }

    override fun finish(end: Int) {
        encode(end, end - 8)
        if (pendingLength > 0) {
            backendMatch(pendingPos, pendingRef, pendingLength)
            pendingLength = 0
        }
        val l = srcEnd - srcLiteral
        if (l > 0) backendLiterals(l)
        encodeMatches()
        out.u32(LzfseDecoder.END_OF_STREAM)
    }

    private fun backendLiterals(l: Int) {
        val pos = srcLiteral + l
        backendMatch(pos, pos - 1, 0)
    }

    private fun backendMatch(pos: Int, ref: Int, length: Int) {
        if (pushMatch(pos, ref, length)) return
        encodeMatches()
        check(pushMatch(pos, ref, length)) { "lzfse: a match does not fit an empty block" }
    }

    /** Split a match into (L, M, D) parts in range; false, with nothing changed, if the block is full. */
    private fun pushMatch(pos: Int, ref: Int, length: Int): Boolean {
        val nMatches0 = nMatches
        val nLiterals0 = nLiterals
        val srcLiteral0 = srcLiteral
        var l = pos - srcLiteral
        var m = length
        val d = pos - ref
        var ok = true
        while (ok && l > MAX_L_VALUE) {
            ok = pushLmd(MAX_L_VALUE, 0, 1)
            l -= MAX_L_VALUE
        }
        while (ok && m > MAX_M_VALUE) {
            ok = pushLmd(l, MAX_M_VALUE, d)
            l = 0
            m -= MAX_M_VALUE
        }
        if (ok && (l > 0 || m > 0)) ok = pushLmd(l, m, d)
        if (!ok) {
            nMatches = nMatches0
            nLiterals = nLiterals0
            srcLiteral = srcLiteral0
        }
        return ok
    }

    private fun pushLmd(l: Int, m: Int, d: Int): Boolean {
        if (nMatches + 1 + 8 > MATCHES_PER_BLOCK) return false
        if (nLiterals + l + 16 > LITERALS_PER_BLOCK) return false
        lValues[nMatches] = l
        mValues[nMatches] = m
        dValues[nMatches] = d
        nMatches++
        src.copyInto(literals, nLiterals, srcLiteral, srcLiteral + l)
        nLiterals += l
        srcLiteral += l + m
        return true
    }

    /** Write the block of the stored matches and literals, and empty them. */
    private fun encodeMatches() {
        if (nLiterals == 0 && nMatches == 0) return
        while (nLiterals and 3 != 0) literals[nLiterals++] = 0
        var dPrev = 0
        for (i in 0 until nMatches) {
            val d = dValues[i]
            if (d == dPrev) dValues[i] = 0 else dPrev = d
        }
        val lOcc = IntArray(L_SYMBOLS)
        val mOcc = IntArray(M_SYMBOLS)
        val dOcc = IntArray(D_SYMBOLS)
        val literalOcc = IntArray(LITERAL_SYMBOLS)
        var rawBytes = 0
        for (i in 0 until nMatches) {
            rawBytes += lValues[i] + mValues[i]
            lOcc[symbolOf(L_BASE_VALUE, lValues[i])]++
            mOcc[symbolOf(M_BASE_VALUE, mValues[i])]++
            dOcc[symbolOf(D_BASE_VALUE, dValues[i])]++
        }
        for (i in 0 until nLiterals) literalOcc[literals[i].toInt() and 0xFF]++
        normalizeFreq(L_STATES, lOcc, lFreq)
        normalizeFreq(M_STATES, mOcc, mFreq)
        normalizeFreq(D_STATES, dOcc, dFreq)
        normalizeFreq(LITERAL_STATES, literalOcc, literalFreq)

        val header = out.size
        out.u32(LzfseDecoder.V2)
        out.u32(rawBytes)
        out.zeros(24)
        writeFreqTable()
        val headerSize = out.size - header

        lTable.init(L_STATES, lFreq)
        mTable.init(M_STATES, mFreq)
        dTable.init(D_STATES, dFreq)
        literalTable.init(LITERAL_STATES, literalFreq)

        val bits = FseOut(out)
        val literalStart = out.size
        var state0 = 0
        var state1 = 0
        var state2 = 0
        var state3 = 0
        var i = nLiterals
        while (i > 0) {
            i -= 4
            state3 = literalTable.encode(state3, bits, literals[i + 3].toInt() and 0xFF)
            state2 = literalTable.encode(state2, bits, literals[i + 2].toInt() and 0xFF)
            state1 = literalTable.encode(state1, bits, literals[i + 1].toInt() and 0xFF)
            state0 = literalTable.encode(state0, bits, literals[i].toInt() and 0xFF)
            bits.flush()
        }
        val literalBits = bits.finish()
        val literalPayload = out.size - literalStart

        val lmdStart = out.size
        out.zeros(8)
        var lState = 0
        var mState = 0
        var dState = 0
        i = nMatches
        while (i > 0) {
            i--
            val dValue = dValues[i]
            val dSymbol = symbolOf(D_BASE_VALUE, dValue)
            bits.push(D_EXTRA_BITS[dSymbol], dValue - D_BASE_VALUE[dSymbol])
            dState = dTable.encode(dState, bits, dSymbol)
            val mValue = mValues[i]
            val mSymbol = symbolOf(M_BASE_VALUE, mValue)
            bits.push(M_EXTRA_BITS[mSymbol], mValue - M_BASE_VALUE[mSymbol])
            mState = mTable.encode(mState, bits, mSymbol)
            val lValue = lValues[i]
            val lSymbol = symbolOf(L_BASE_VALUE, lValue)
            bits.push(L_EXTRA_BITS[lSymbol], lValue - L_BASE_VALUE[lSymbol])
            lState = lTable.encode(lState, bits, lSymbol)
            bits.flush()
        }
        val lmdBits = bits.finish()
        val lmdPayload = out.size - lmdStart

        out.setU64(
            header + 8,
            nLiterals.toLong() or (literalPayload.toLong() shl 20) or (nMatches.toLong() shl 40) or ((7L + literalBits) shl 60),
        )
        out.setU64(
            header + 16,
            state0.toLong() or (state1.toLong() shl 10) or (state2.toLong() shl 20) or (state3.toLong() shl 30) or
                (lmdPayload.toLong() shl 40) or ((7L + lmdBits) shl 60),
        )
        out.setU64(
            header + 24,
            headerSize.toLong() or (lState.toLong() shl 32) or (mState.toLong() shl 42) or (dState.toLong() shl 52),
        )
        nLiterals = 0
        nMatches = 0
    }

    /** The four normalized frequency tables in the v2 header's variable-length code. */
    private fun writeFreqTable() {
        var accum = 0
        var accumBits = 0
        for (table in arrayOf(lFreq, mFreq, dFreq, literalFreq)) {
            for (value in table) {
                val nbits: Int
                val code: Int
                when {
                    value < 8 -> {
                        nbits = FREQ_CODE_BITS[value]
                        code = FREQ_CODE[value]
                    }
                    value < 24 -> {
                        nbits = 8
                        code = 7 + ((value - 8) shl 4)
                    }
                    else -> {
                        nbits = 14
                        code = ((value - 24) shl 4) + 15
                    }
                }
                accum = accum or (code shl accumBits)
                accumBits += nbits
                while (accumBits >= 8) {
                    out.u8(accum)
                    accum = accum ushr 8
                    accumBits -= 8
                }
            }
        }
        if (accumBits > 0) out.u8(accum)
    }

    companion object {
        const val HASH_BITS = 14
        const val HASH_VALUES = 1 shl HASH_BITS
        const val HASH_WIDTH = 4
        const val GOOD_MATCH = 40
        const val LZVN_THRESHOLD = 4096
        const val MAX_L_VALUE = 315
        const val MAX_M_VALUE = 2359
        const val MAX_D_VALUE = 262139
        const val MAX_MATCH_LENGTH = 100 * MAX_M_VALUE
        const val INVALID_POS = -4 * MAX_D_VALUE

        private val FREQ_CODE_BITS = intArrayOf(2, 2, 3, 3, 5, 5, 5, 5)
        private val FREQ_CODE = intArrayOf(0, 2, 1, 5, 3, 11, 19, 27)

        /**
         * Working memory beyond the input and output: the history, one block's matches and
         * literals, and the LZVN table.
         */
        const val MEMORY = HASH_VALUES * HASH_WIDTH * 8L + 3L * 4 * MATCHES_PER_BLOCK + LITERALS_PER_BLOCK + LzvnEncoder.MEMORY

        /** [data] as `lzfse -encode` writes it. */
        fun encode(data: ByteArray): ByteArray {
            val n = data.size
            val out = LzfseOut(maxOf(64, n / 2 + 64))
            if (n >= LzvnEncoder.MIN_SRC_SIZE && n < LZVN_THRESHOLD) {
                val payload = LzvnEncoder.encode(data)
                if (payload.size < n) {
                    out.u32(LzfseDecoder.LZVN)
                    out.u32(n)
                    out.u32(payload.size)
                    out.bytes(payload)
                    out.u32(LzfseDecoder.END_OF_STREAM)
                    return out.toByteArray()
                }
            } else if (n >= LZVN_THRESHOLD) {
                LzfseEncoder(data, out).finish(n)
                return out.toByteArray()
            }
            out.u32(LzfseDecoder.UNCOMPRESSED)
            out.u32(n)
            out.bytes(data)
            out.u32(LzfseDecoder.END_OF_STREAM)
            return out.toByteArray()
        }

        /** The window a session keeps, and what it needs past a position: the longest match. */
        private const val WINDOW = 1 shl 20
        private const val LOOKAHEAD = MAX_MATCH_LENGTH + 32

        /** A streaming [encode]. */
        fun session(sink: ByteSink): EncoderSession = WindowSession(sink, WINDOW, LOOKAHEAD, ::encode) { window, out -> LzfseEncoder(window, out) }

        private fun hashX(x: Int): Int = (x * -1640531535) ushr (32 - HASH_BITS)

        /** The symbol of [value]: the last whose base is not above it. */
        fun symbolOf(base: IntArray, value: Int): Int {
            var lo = 0
            var hi = base.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (base[mid] <= value) lo = mid else hi = mid - 1
            }
            return lo
        }

        /** `fse_normalize_freq`: scale [occ] to frequencies summing to [nstates]. */
        fun normalizeFreq(nstates: Int, occ: IntArray, freq: IntArray) {
            var count = 0L
            for (t in occ) count += t
            var remaining = nstates
            var maxFreq = 0
            var maxSymbol = 0
            val shift = nstates.countLeadingZeroBits() - 1
            val step = if (count == 0L) 0L else (1L shl 31) / count
            for (i in occ.indices) {
                var f = ((((occ[i] * step) and 0xFFFFFFFFL) ushr shift).toInt() + 1) shr 1
                if (f == 0 && occ[i] != 0) f = 1
                freq[i] = f
                remaining -= f
                if (f > maxFreq) {
                    maxFreq = f
                    maxSymbol = i
                }
            }
            if (-remaining < (maxFreq shr 2)) {
                freq[maxSymbol] += remaining
            } else {
                var overrun = -remaining
                var s = 3
                while (overrun != 0) {
                    for (sym in freq.indices) {
                        if (freq[sym] > 1) {
                            var n = (freq[sym] - 1) shr s
                            if (n > overrun) n = overrun
                            freq[sym] -= n
                            overrun -= n
                            if (overrun == 0) break
                        }
                    }
                    s--
                }
            }
        }

        fun load4(b: ByteArray, p: Int): Int =
            (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or
                ((b[p + 2].toInt() and 0xFF) shl 16) or (b[p + 3].toInt() shl 24)


    }
}

/** An FSE encoding table (`fse_encoder_entry` per symbol). */
internal class FseEncoderTable(symbols: Int) {
    private val s0 = IntArray(symbols)
    private val k = IntArray(symbols)
    private val delta0 = IntArray(symbols)
    private val delta1 = IntArray(symbols)

    /** `fse_init_encoder_table`. */
    fun init(nstates: Int, freq: IntArray) {
        var offset = 0
        val nClz = nstates.countLeadingZeroBits()
        for (i in freq.indices) {
            val f = freq[i]
            if (f == 0) continue
            val kk = f.countLeadingZeroBits() - nClz
            s0[i] = (f shl kk) - nstates
            k[i] = kk
            delta0[i] = offset - f + (nstates shr kk)
            // With all states on one symbol (kk 0) the low branch is never taken.
            delta1[i] = offset - f + (if (kk == 0) 0 else nstates shr (kk - 1))
            offset += f
        }
    }

    /** `fse_encode`: write the low bits of [state] for [symbol], and return the next state. */
    fun encode(state: Int, out: FseOut, symbol: Int): Int {
        val hi = state >= s0[symbol]
        val nbits = if (hi) k[symbol] else k[symbol] - 1
        val delta = if (hi) delta0[symbol] else delta1[symbol]
        out.push(nbits, state and ((1 shl nbits) - 1))
        return (delta + (state shr nbits)) and 0xFFFF
    }
}

/** FSE's forward bit writer, with a 64-bit accumulator (`fse_out_stream64`). */
internal class FseOut(private val out: LzfseOut) {
    private var accum = 0L
    private var bits = 0

    fun push(n: Int, b: Int) {
        accum = accum or (b.toLong() shl bits)
        bits += n
    }

    fun flush() {
        val n = bits and -8
        for (i in 0 until (n shr 3)) out.u8((accum ushr (8 * i)).toInt())
        accum = if (n == 64) 0 else accum ushr n
        bits -= n
    }

    /** Write the last bytes, padded with zeros, and return the padding as -7..0; reset. */
    fun finish(): Int {
        val n = (bits + 7) and -8
        for (i in 0 until (n shr 3)) out.u8((accum ushr (8 * i)).toInt())
        val padding = bits - n
        accum = 0
        bits = 0
        return padding
    }
}

/** A growable little-endian byte buffer. */
internal class LzfseOut(capacity: Int) {
    private var buf = ByteArray(capacity)
    var size = 0
        private set

    private fun room(n: Int) {
        if (size + n > buf.size) {
            val want = maxOf(size + n, if (buf.size >= Int.MAX_VALUE / 2) Int.MAX_VALUE - 8 else buf.size * 2)
            if (want < size + n) throw io.github.yuroyami.archivekodec.base.ArchiveSizeException("lzfse: the output does not fit in one array")
            buf = buf.copyOf(want)
        }
    }

    fun u8(v: Int) {
        room(1)
        buf[size++] = v.toByte()
    }

    fun u16(v: Int) {
        room(2)
        buf[size++] = v.toByte()
        buf[size++] = (v ushr 8).toByte()
    }

    fun u32(v: Int) {
        room(4)
        for (i in 0 until 4) buf[size++] = (v ushr (8 * i)).toByte()
    }

    fun zeros(n: Int) {
        room(n)
        buf.fill(0, size, size + n)
        size += n
    }

    fun bytes(b: ByteArray, from: Int = 0, to: Int = b.size) {
        room(to - from)
        b.copyInto(buf, size, from, to)
        size += to - from
    }

    fun setU64(at: Int, v: Long) {
        for (i in 0 until 8) buf[at + i] = (v ushr (8 * i)).toByte()
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)

    fun drainTo(sink: ByteSink) {
        if (size > 0) sink.write(buf, 0, size)
        size = 0
    }
}
