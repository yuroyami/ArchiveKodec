/*
 * Ported from zstd 1.5.5 (lib/compress: zstd_compress_literals.c, zstd_compress_sequences.c, zstd_compress.c).
 *
 * Copyright (c) Meta Platforms, Inc. and affiliates. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification, are
 * permitted provided that the following conditions are met:
 *  - Redistributions of source code must retain the above copyright notice, this list of
 *    conditions and the following disclaimer.
 *  - Redistributions in binary form must reproduce the above copyright notice, this list of
 *    conditions and the following disclaimer in the documentation and/or other materials
 *    provided with the distribution.
 *  - Neither the name Facebook, nor Meta, nor the names of its contributors may be used to
 *    endorse or promote products derived from this software without specific prior written
 *    permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS
 * OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF
 * MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE
 * COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
 * EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE
 * GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
 * NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
 * OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

private val LL_CODE = IntArray(64) { v -> (35 downTo 0).first { LL_BASE[it] <= v } }
private val ML_CODE = IntArray(128) { b -> (52 downTo 0).first { ML_BASE[it] <= b + 3 } }

/** The literal-length code of [value] (RFC 8878 3.1.1.3.2.1.1). */
internal fun llCode(value: Int): Int = if (value < 64) LL_CODE[value] else highBit(value) + 19

/** The match-length code of a match of [length] bytes. */
internal fun mlCode(length: Int): Int = (length - 3).let { if (it < 128) ML_CODE[it] else highBit(it) + 36 }

/**
 * One block's sequences, as the parsers find them: literal lengths, match lengths and offset
 * values (1 to 3 for the repeat offsets, an offset plus 3 otherwise), with the literals in
 * order. [reps] are the decoder's repeat offsets after the sequences stored so far.
 */
internal class SequenceStore(blockCapacity: Int = MAX_BLOCK_SIZE) {
    val literals = ByteArray(blockCapacity)
    var literalCount = 0
    var count = 0
    var literalLengths = IntArray(minOf(1024, blockCapacity / 3 + 1))
    var matchLengths = IntArray(literalLengths.size)
    var offsetValues = IntArray(literalLengths.size)
    val reps = intArrayOf(1, 4, 8)

    /** Literals [addLast] stored that no sequence holds yet; a long-distance match takes them. */
    private var pending = 0

    fun reset() { literalCount = 0; count = 0; pending = 0 }

    /** The offset value a match at [offset] after [literalLength] literals is coded with. */
    fun offsetValue(offset: Int, literalLength: Int): Int {
        if (literalLength > 0) {
            if (offset == reps[0]) return 1
            if (offset == reps[1]) return 2
            if (offset == reps[2]) return 3
        } else {
            if (offset == reps[1]) return 1
            if (offset == reps[2]) return 2
            if (offset == reps[0] - 1) return 3
        }
        return offset + 3
    }

    /** Store data[[anchor], anchor + [literalLength]) and a match of [matchLength] at [offset]. */
    fun add(data: ByteArray, anchor: Int, literalLength: Int, offset: Int, matchLength: Int) =
        addValue(data, anchor, literalLength, offsetValue(offset, literalLength), matchLength)

    /** As [add], with the offset value already chosen. */
    fun addValue(data: ByteArray, anchor: Int, literalLength: Int, value: Int, matchLength: Int) {
        data.copyInto(literals, literalCount, anchor, anchor + literalLength)
        literalCount += literalLength
        append(literalLength, value, matchLength)
    }

    /**
     * A long-distance match of [matchLength] at [offset] after the literals [addLast] stored,
     * its offset coded in full, as ZSTD_ldm_blockCompress stores it.
     */
    fun addLongMatch(offset: Int, matchLength: Int) {
        val literalLength = pending
        pending = 0
        append(literalLength, offset + 3, matchLength)
    }

    private fun append(literalLength: Int, value: Int, matchLength: Int) {
        if (count == literalLengths.size) {
            literalLengths = literalLengths.copyOf(count * 2)
            matchLengths = matchLengths.copyOf(count * 2)
            offsetValues = offsetValues.copyOf(count * 2)
        }
        literalLengths[count] = literalLength
        matchLengths[count] = matchLength
        offsetValues[count] = value
        count++
        updateReps(reps, value, literalLength == 0)
    }

    /** The literals after the last match. */
    fun addLast(data: ByteArray, from: Int, to: Int) {
        data.copyInto(literals, literalCount, from, to)
        literalCount += to - from
        pending += to - from
    }
}

/** The repeat offsets after a sequence with offset [value] (RFC 8878 3.1.2.5). */
internal fun updateReps(reps: IntArray, value: Int, literalLengthZero: Boolean) {
    if (value > 3) { reps[2] = reps[1]; reps[1] = reps[0]; reps[0] = value - 3; return }
    val index = value - 1 + if (literalLengthZero) 1 else 0
    if (index == 0) return
    val offset = if (index == 3) reps[0] - 1 else reps[index]
    if (index > 1) reps[2] = reps[1]
    reps[1] = reps[0]
    reps[0] = offset
}

/**
 * The tables a frame's next block may reuse: the last Huffman code and the last FSE table of
 * each sequence field. A block that ends up stored raw leaves them as they were.
 */
internal class EntropyState {
    var huffman: HuffmanCode? = null
    var ll: FseChoice? = null
    var of: FseChoice? = null
    var ml: FseChoice? = null

    fun copyFrom(other: EntropyState) { huffman = other.huffman; ll = other.ll; of = other.of; ml = other.ml }
}

private val LL_PREDEFINED = FseChoice(LL_DEFAULT, 6, FseEncoder(LL_DEFAULT, 6))
private val ML_PREDEFINED = FseChoice(ML_DEFAULT, 6, FseEncoder(ML_DEFAULT, 6))
private val OF_PREDEFINED = FseChoice(OF_DEFAULT, 5, FseEncoder(OF_DEFAULT, 5))

/**
 * Writes a compressed block body from a [SequenceStore]: literals raw, RLE, Huffman-coded with a
 * new tree or the last one, and each sequence field with the predefined table, RLE, a new
 * table or the last one, whichever costs the fewest bits. [compressLiterals] false keeps the
 * literals raw, as zstd's negative levels do.
 */
internal class BlockWriter(private val compressLiterals: Boolean, private val strategy: Int, blockCapacity: Int = MAX_BLOCK_SIZE) {
    private val counts = IntArray(256)

    /** The block body, updating [next] (a copy of [previous]) with the tables it defines. */
    fun write(store: SequenceStore, previous: EntropyState, next: EntropyState): ByteArray {
        next.copyFrom(previous)
        val out = ByteArrayBuilder(store.literalCount + 4 * store.count + 64)
        writeLiterals(out, store.literals, store.literalCount, previous, next)
        writeSequences(out, store, previous, next)
        return out.takeByteArray()
    }

    private fun rawLiterals(out: ByteArrayBuilder, literals: ByteArray, n: Int, type: Int) {
        when {
            n < 32 -> out.append((type or (n shl 3)).toByte())
            n < 4096 -> { out.append((type or 0x04 or (n shl 4)).toByte()); out.append((n ushr 4).toByte()) }
            else -> {
                out.append((type or 0x0C or (n shl 4)).toByte())
                out.append((n ushr 4).toByte()); out.append((n ushr 12).toByte())
            }
        }
        if (type == 0) out.append(literals, 0, n) else out.append(literals[0])
    }

    /** ZSTD_minGain: how much smaller than raw a coded section or block must be. */
    fun minGain(n: Int): Int = (n ushr (if (strategy >= Strategy.BTULTRA) strategy - 1 else 6)) + 2

    private fun rawLiteralsSize(n: Int) = n + when { n < 32 -> 1; n < 4096 -> 2; else -> 3 }

    private fun writeLiterals(out: ByteArrayBuilder, literals: ByteArray, n: Int, previous: EntropyState, next: EntropyState) {
        if (!compressLiterals || n == 0) { rawLiterals(out, literals, n, 0); return }
        counts.fill(0)
        for (i in 0 until n) counts[literals[i].toInt() and 0xFF]++
        var distinct = 0
        for (c in counts) if (c > 0) distinct++
        if (distinct == 1) {
            if (n < 4) rawLiterals(out, literals, n, 0) else rawLiterals(out, literals, n, 1)
            return
        }
        // zstd's thresholds: too few literals to be worth a table, and a minimum gain.
        if (n < (if (previous.huffman != null) 6 else 8 shl minOf(9 - strategy, 3))) { rawLiterals(out, literals, n, 0); return }
        var best: ByteArray? = null
        var bestSize = rawLiteralsSize(n) - minGain(n)
        val fresh = HuffmanCode.build(counts)
        val description = fresh.description()
        val old = previous.huffman
        val oldBits = old?.cost(counts) ?: -1
        // The last tree when it costs no more than a new tree with its description.
        val reuse = oldBits >= 0 && (description == null || oldBits <= fresh.cost(counts) + 8L * description.size)
        if (!reuse && description == null) { rawLiterals(out, literals, n, 0); return }
        val code = if (reuse) old!! else fresh
        for (four in booleanArrayOf(false, true)) {
            if (!four && n >= 1024) continue
            val section = huffmanLiterals(code, if (reuse) null else description, literals, n, four) ?: continue
            if (section.size < bestSize) { best = section; bestSize = section.size }
        }
        if (best == null) { rawLiterals(out, literals, n, 0); return }
        out.append(best)
        if (!reuse) next.huffman = fresh
    }

    /** A Huffman literals section with [description] (or treeless when null), or null when it does not fit. */
    private fun huffmanLiterals(code: HuffmanCode, description: ByteArray?, literals: ByteArray, n: Int, four: Boolean): ByteArray? {
        val body = ByteArrayBuilder(n)
        if (description != null) body.append(description)
        if (!four) code.stream(body, literals, 0, n) else {
            val segment = (n + 3) / 4
            if (segment * 3 > n) return null
            val streams = Array(4) { i ->
                val s = ByteArrayBuilder(segment)
                code.stream(s, literals, i * segment, if (i == 3) n else (i + 1) * segment)
                s.takeByteArray()
            }
            for (i in 0 until 3) {
                if (streams[i].size > 0xFFFF) return null
                body.append(streams[i].size.toByte()); body.append((streams[i].size ushr 8).toByte())
            }
            for (s in streams) body.append(s)
        }
        val compressed = body.size
        val headerSize = when {
            !four -> if (n < 1024 && compressed < 1024) 3 else return null
            n < 1024 && compressed < 1024 -> 3
            n < 16384 && compressed < 16384 -> 4
            else -> 5
        }
        val format = if (!four) 0 else headerSize - 2
        val sizeBits = when (headerSize) { 3 -> 10; 4 -> 14; else -> 18 }
        val type = if (description != null) 2 else 3
        val header = type.toLong() or (format.toLong() shl 2) or (n.toLong() shl 4) or (compressed.toLong() shl (4 + sizeBits))
        val out = ByteArrayBuilder(headerSize + compressed)
        for (i in 0 until headerSize) out.append((header ushr (8 * i)).toByte())
        out.append(body.takeByteArray())
        return out.takeByteArray()
    }

    private var llCodes = IntArray(minOf(1024, blockCapacity / 3 + 1))
    private var mlCodes = IntArray(llCodes.size)
    private var ofCodes = IntArray(llCodes.size)
    private val llCounts = IntArray(36)
    private val mlCounts = IntArray(53)
    private val ofCounts = IntArray(32)

    private fun writeSequences(out: ByteArrayBuilder, store: SequenceStore, previous: EntropyState, next: EntropyState) {
        val count = store.count
        when {
            count < 128 -> out.append(count.toByte())
            count < 0x7F00 -> { out.append(((count ushr 8) + 128).toByte()); out.append(count.toByte()) }
            else -> { out.append(255.toByte()); out.append((count - 0x7F00).toByte()); out.append(((count - 0x7F00) ushr 8).toByte()) }
        }
        if (count == 0) return
        if (count > llCodes.size) { llCodes = IntArray(count); mlCodes = IntArray(count); ofCodes = IntArray(count) }
        llCounts.fill(0); mlCounts.fill(0); ofCounts.fill(0)
        for (i in 0 until count) {
            val ll = llCode(store.literalLengths[i]); llCodes[i] = ll; llCounts[ll]++
            val ml = mlCode(store.matchLengths[i]); mlCodes[i] = ml; mlCounts[ml]++
            val of = highBit(store.offsetValues[i]); ofCodes[i] = of; ofCounts[of]++
        }
        val tables = ByteArrayBuilder(64)
        val (llMode, llTable) = choose(llCounts, 35, llCodes, count, LL_PREDEFINED, previous.ll, 9, tables)
        val (ofMode, ofTable) = choose(ofCounts, 31, ofCodes, count, OF_PREDEFINED, previous.of, 8, tables)
        val (mlMode, mlTable) = choose(mlCounts, 52, mlCodes, count, ML_PREDEFINED, previous.ml, 9, tables)
        // The decoder keeps an RLE table as the "last" one; this encoder never repeats it.
        next.ll = llTable; next.of = ofTable; next.ml = mlTable
        out.append(((llMode shl 6) or (ofMode shl 4) or (mlMode shl 2)).toByte())
        out.append(tables.takeByteArray())

        val bits = ForwardBits(out)
        val lls = store.literalLengths; val mls = store.matchLengths; val ofs = store.offsetValues
        fun extras(n: Int) {
            val llc = llCodes[n]; val mlc = mlCodes[n]; val ofc = ofCodes[n]
            bits.write((lls[n] - LL_BASE[llc]).toLong(), LL_BITS[llc])
            bits.write((mls[n] - ML_BASE[mlc]).toLong(), ML_BITS[mlc])
            bits.write((ofs[n] - (1 shl ofc)).toLong(), ofc)
        }
        val llEnc = llTable?.encoder; val mlEnc = mlTable?.encoder; val ofEnc = ofTable?.encoder
        val last = count - 1
        var mlState = mlEnc?.initial(mlCodes[last]) ?: 0
        var ofState = ofEnc?.initial(ofCodes[last]) ?: 0
        var llState = llEnc?.initial(llCodes[last]) ?: 0
        extras(last)
        for (n in count - 2 downTo 0) {
            if (ofEnc != null) ofState = ofEnc.encode(bits, ofState, ofCodes[n])
            if (mlEnc != null) mlState = mlEnc.encode(bits, mlState, mlCodes[n])
            if (llEnc != null) llState = llEnc.encode(bits, llState, llCodes[n])
            extras(n)
        }
        mlEnc?.flush(bits, mlState)
        ofEnc?.flush(bits, ofState)
        llEnc?.flush(bits, llState)
        bits.close()
    }

    /**
     * The cheapest coding of one field's [codes]: mode 0 predefined, 1 RLE, 2 a new table
     * (its description written to [tables]) or 3 the last table. Returns the mode and the table
     * to encode with, null for RLE.
     */
    private fun choose(
        counts: IntArray, maxSymbolLimit: Int, codes: IntArray, count: Int,
        predefined: FseChoice, last: FseChoice?, maxLog: Int, tables: ByteArrayBuilder,
    ): Pair<Int, FseChoice?> {
        var maxSymbol = maxSymbolLimit
        while (counts[maxSymbol] == 0) maxSymbol--
        var mostFrequent = 0
        for (s in 0..maxSymbol) if (counts[s] > mostFrequent) mostFrequent = counts[s]
        val basicCost = if (maxSymbol < predefined.norm.size) crossEntropy(predefined.norm, predefined.log, counts, maxSymbol) else -1
        if (mostFrequent == count) {
            if (basicCost >= 0 && basicCost <= 8 * 256) return 0 to predefined
            tables.append(codes[0].toByte())
            return 1 to null
        }
        if (strategy < Strategy.LAZY && basicCost >= 0) {
            // zstd's heuristic for its fast strategies: the last table for short blocks, the
            // predefined one when there are too few sequences or no dominant code.
            if (last != null && count < 1000 && crossEntropy(last.norm, last.log, counts, maxSymbol) >= 0) return 3 to last
            if (count < ((1 shl predefined.log) * (10 - strategy)) shr 3 || mostFrequent < count shr (predefined.log - 1)) return 0 to predefined
        }
        val repeatCost = if (last != null) crossEntropy(last.norm, last.log, counts, maxSymbol) else -1
        // A new table: the last code's count drops by one, since the initial state carries it.
        val log = optimalTableLog(maxLog, count, maxSymbol)
        val adjusted = counts.copyOf(maxSymbol + 1)
        var total = count
        if (adjusted[codes[count - 1]] > 1) { adjusted[codes[count - 1]]--; total-- }
        val norm = normalizeCounts(adjusted, maxSymbol, total, log, total >= 2048)
        val description = ByteArrayBuilder(32)
        writeNCount(description, norm, log)
        val compressedCost = 8L * 256 * description.size + crossEntropy(norm, log, counts, maxSymbol)
        if (basicCost >= 0 && (repeatCost < 0 || basicCost <= repeatCost) && basicCost <= compressedCost) return 0 to predefined
        if (repeatCost >= 0 && repeatCost <= compressedCost) return 3 to last
        tables.append(description.takeByteArray())
        return 2 to FseChoice(norm, log, FseEncoder(norm, log))
    }
}
