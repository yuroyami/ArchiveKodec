/*
 * Ported from zstd 1.5.5 (lib/compress: fse_compress.c, huf_compress.c, hist.c).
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

// The entropy stage of the zstd encoder: Huffman literals and FSE sequence tables, each chosen
// by the bits it costs. Costs are in 1/256 bits and use integer arithmetic only, so every
// platform makes the same choices and writes the same bytes.

/** 256 * log2([x]) for x >= 1, rounded down. */
internal fun log2Q8(x: Int): Int {
    val n = highBit(x)
    var m = x.toLong() shl (30 - n) // in [2^30, 2^31): x / 2^n as Q30
    var fraction = 0
    for (i in 0 until 8) {
        m = (m * m) ushr 30
        fraction = fraction shl 1
        if (m >= 1L shl 31) { m = m ushr 1; fraction = fraction or 1 }
    }
    return (n shl 8) + fraction
}

/** FSE_optimalTableLog: the accuracy log for [total] symbols of at most [maxSymbol], capped at [maxLog]. */
internal fun optimalTableLog(maxLog: Int, total: Int, maxSymbol: Int, minus: Int = 2): Int {
    val maxBitsSource = highBit(total - 1) - minus
    val minBits = minOf(highBit(total) + 1, highBit(maxSymbol) + 2)
    var log = maxLog
    if (maxBitsSource < log) log = maxBitsSource
    if (minBits > log) log = minBits
    return log.coerceIn(5, 12)
}

private val RTB = longArrayOf(0, 473195, 504333, 520860, 550000, 700000, 750000, 830000)

/**
 * FSE_normalizeCount: scale counts[0..maxSymbol] (summing to [total]) to 2^[log], giving every
 * present symbol at least one cell; with [lowProbability], the rarest get -1 ("less than one").
 */
internal fun normalizeCounts(counts: IntArray, maxSymbol: Int, total: Int, log: Int, lowProbability: Boolean): IntArray {
    val norm = IntArray(maxSymbol + 1)
    val low = if (lowProbability) -1 else 1
    val scale = 62 - log
    val step = (1L shl 62) / total
    val vStep = 1L shl (scale - 20)
    var still = 1 shl log
    var largest = 0
    var largestP = 0
    val lowThreshold = total ushr log
    for (s in 0..maxSymbol) {
        val c = counts[s]
        if (c == 0) continue
        if (c <= lowThreshold) { norm[s] = low; still-- } else {
            val scaled = c * step
            var p = (scaled ushr scale).toInt()
            if (p < 8) {
                val rest = vStep * RTB[p]
                if (scaled - (p.toLong() shl scale) > rest) p++
            }
            if (p > largestP) { largestP = p; largest = s }
            norm[s] = p
            still -= p
        }
    }
    if (-still >= norm[largest] shr 1) normalizeSlow(norm, counts, maxSymbol, total, log, low)
    else norm[largest] += still
    return norm
}

/** FSE_normalizeM2, for distributions the fast method cannot settle. */
private fun normalizeSlow(norm: IntArray, counts: IntArray, maxSymbol: Int, totalIn: Int, log: Int, low: Int) {
    val unassigned = -2
    var total = totalIn.toLong()
    var distributed = 0
    val lowThreshold = (total ushr log)
    var lowOne = (total * 3) ushr (log + 1)
    for (s in 0..maxSymbol) {
        val c = counts[s].toLong()
        norm[s] = when {
            c == 0L -> 0
            c <= lowThreshold -> { distributed++; total -= c; low }
            c <= lowOne -> { distributed++; total -= c; 1 }
            else -> unassigned
        }
    }
    var toDistribute = (1 shl log) - distributed
    if (toDistribute == 0) return
    if (total / toDistribute > lowOne) {
        lowOne = (total * 3) / (toDistribute * 2)
        for (s in 0..maxSymbol) {
            if (norm[s] == unassigned && counts[s] <= lowOne) { norm[s] = 1; distributed++; total -= counts[s] }
        }
        toDistribute = (1 shl log) - distributed
    }
    if (distributed == maxSymbol + 1) {
        var maxV = 0
        for (s in 0..maxSymbol) if (counts[s] > counts[maxV]) maxV = s
        norm[maxV] += toDistribute
        return
    }
    if (total == 0L) {
        var s = 0
        while (toDistribute > 0) {
            if (norm[s] > 0) { toDistribute--; norm[s]++ }
            s = (s + 1) % (maxSymbol + 1)
        }
        return
    }
    val vStepLog = 62 - log
    val mid = (1L shl (vStepLog - 1)) - 1
    val rStep = (((1L shl vStepLog) * toDistribute) + mid) / total
    var tmpTotal = mid
    for (s in 0..maxSymbol) {
        if (norm[s] == unassigned) {
            val end = tmpTotal + counts[s] * rStep
            norm[s] = ((end ushr vStepLog) - (tmpTotal ushr vStepLog)).toInt()
            tmpTotal = end
        }
    }
}

/** FSE_writeNCount: the table description of [norm] (RFC 8878 4.1.1). */
internal fun writeNCount(out: ByteArrayBuilder, norm: IntArray, log: Int) {
    var buffer = 0L
    var count = 0
    fun put(value: Int, n: Int) {
        buffer = buffer or (value.toLong() shl count)
        count += n
        while (count >= 8) { out.append(buffer.toByte()); buffer = buffer ushr 8; count -= 8 }
    }
    val size = 1 shl log
    put(log - 5, 4)
    var remaining = size + 1
    var threshold = size
    var nbBits = log + 1
    var symbol = 0
    var previousZero = false
    val alphabet = norm.size
    while (symbol < alphabet && remaining > 1) {
        if (previousZero) {
            var start = symbol
            while (symbol < alphabet && norm[symbol] == 0) symbol++
            while (symbol >= start + 24) { start += 24; put(0xFFFF, 16) }
            while (symbol >= start + 3) { start += 3; put(3, 2) }
            put(symbol - start, 2)
        }
        var c = norm[symbol++]
        val max = (2 * threshold - 1) - remaining
        remaining -= if (c < 0) -c else c
        c++
        if (c >= threshold) c += max
        put(c, nbBits - if (c < max) 1 else 0)
        previousZero = c == 1
        while (remaining < threshold) { nbBits--; threshold = threshold ushr 1 }
    }
    if (count > 0) out.append(buffer.toByte())
}

/** The cost, in 1/256 bits, of coding [counts] with [norm] at accuracy [log]; -1 when a symbol has no cell. */
internal fun crossEntropy(norm: IntArray, log: Int, counts: IntArray, maxSymbol: Int): Long {
    var cost = 0L
    for (s in 0..maxSymbol) {
        val c = counts[s]
        if (c == 0) continue
        val n = if (s < norm.size) norm[s] else 0
        if (n == 0) return -1
        cost += c.toLong() * ((log shl 8) - log2Q8(if (n < 0) 1 else n))
    }
    return cost
}

/** An FSE table this encoder can reuse: its normalized counts, accuracy and encoder. */
internal class FseChoice(val norm: IntArray, val log: Int, val encoder: FseEncoder)

/** The literals Huffman code: lengths and code values per byte, and the weights' description. */
internal class HuffmanCode(val lengths: IntArray, val codes: IntArray, val maxBits: Int) {
    /** Bits to code [counts] with this code, or -1 when a present byte has no code. */
    fun cost(counts: IntArray): Long {
        var bits = 0L
        for (s in 0 until 256) {
            if (counts[s] == 0) continue
            if (lengths[s] == 0) return -1
            bits += counts[s].toLong() * lengths[s]
        }
        return bits
    }

    /**
     * The tree description (RFC 8878 4.2.1): FSE-compressed or direct weights, whichever is
     * smaller, or null when neither can describe it (more than 128 weights that FSE does not shrink).
     */
    fun description(): ByteArray? {
        var last = 255
        while (lengths[last] == 0) last--
        val weights = IntArray(last) { if (lengths[it] == 0) 0 else maxBits + 1 - lengths[it] }
        val compressed = compressWeights(weights)
        if (last > 128) return compressed
        val direct = ByteArrayBuilder(1 + (last + 1) / 2)
        direct.append((127 + last).toByte())
        for (i in 0 until last step 2) {
            direct.append(((weights[i] shl 4) or (if (i + 1 < last) weights[i + 1] else 0)).toByte())
        }
        return if (compressed != null && compressed.size < direct.size) compressed else direct.takeByteArray()
    }

    /** Write literals[[from] until [to]) as one backward Huffman stream. */
    fun stream(out: ByteArrayBuilder, literals: ByteArray, from: Int, to: Int) {
        val bits = ForwardBits(out)
        for (i in to - 1 downTo from) {
            val s = literals[i].toInt() and 0xFF
            bits.write(codes[s].toLong(), lengths[s])
        }
        bits.close()
    }

    companion object {
        const val MAX_BITS = 11

        /** The optimal code of at most [MAX_BITS] bits for [counts], which have at least two present bytes. */
        fun build(counts: IntArray): HuffmanCode {
            val lengths = limitedLengths(counts, MAX_BITS)
            var maxBits = 0
            for (l in lengths) if (l > maxBits) maxBits = l
            return fromLengths(lengths, maxBits)
        }

        fun fromLengths(lengths: IntArray, maxBits: Int): HuffmanCode {
            // Codes are canonical in the decoder's order: by weight, lowest first, bytes ascending.
            val rankStart = IntArray(maxBits + 2)
            val rankCount = IntArray(maxBits + 2)
            for (s in 0 until 256) if (lengths[s] > 0) rankCount[maxBits + 1 - lengths[s]]++
            var next = 0
            for (w in 1..maxBits) { rankStart[w] = next; next += rankCount[w] shl (w - 1) }
            val codes = IntArray(256)
            for (s in 0 until 256) {
                if (lengths[s] == 0) continue
                val w = maxBits + 1 - lengths[s]
                codes[s] = rankStart[w] ushr (w - 1)
                rankStart[w] += 1 shl (w - 1)
            }
            return HuffmanCode(lengths, codes, maxBits)
        }

        /** Package-merge: optimal code lengths of at most [limit] bits; absent symbols get 0. */
        fun limitedLengths(counts: IntArray, limit: Int): IntArray {
            val present = (counts.indices).filter { counts[it] > 0 }
                .sortedWith(compareBy<Int>({ counts[it] }, { it }))
            val n = present.size
            val lengths = IntArray(counts.size)
            val leafWeight = LongArray(n) { counts[present[it]].toLong() }
            // Each level's list: weights, and for each item either a leaf index (>= 0) or the
            // package of items (2k, 2k + 1) of the level before (-1 - k).
            val weights = arrayOfNulls<LongArray>(limit)
            val items = arrayOfNulls<IntArray>(limit)
            var previousWeights = LongArray(0)
            for (level in 0 until limit) {
                val packages = previousWeights.size / 2
                val size = n + packages
                val w = LongArray(size)
                val item = IntArray(size)
                var leaf = 0
                var pack = 0
                for (i in 0 until size) {
                    val packWeight = if (pack < packages) previousWeights[2 * pack] + previousWeights[2 * pack + 1] else Long.MAX_VALUE
                    if (leaf < n && leafWeight[leaf] <= packWeight) { w[i] = leafWeight[leaf]; item[i] = leaf++ }
                    else { w[i] = packWeight; item[i] = -1 - pack++ }
                }
                weights[level] = w
                items[level] = item
                previousWeights = w
            }
            var take = 2 * n - 2
            for (level in limit - 1 downTo 0) {
                val item = items[level]!!
                var packages = 0
                for (i in 0 until take) {
                    if (item[i] >= 0) lengths[present[item[i]]]++ else packages++
                }
                take = 2 * packages
            }
            return lengths
        }

        /** HUF_compressWeights: the weights FSE-coded with two interleaved states, or null. */
        private fun compressWeights(weights: IntArray): ByteArray? {
            val n = weights.size
            if (n <= 1) return null
            val counts = IntArray(13)
            var maxSymbol = 0
            for (w in weights) { counts[w]++; if (w > maxSymbol) maxSymbol = w }
            val maxCount = counts.max()
            if (maxCount == n || maxCount == 1) return null
            val log = optimalTableLog(6, n, maxSymbol)
            val norm = normalizeCounts(counts, maxSymbol, n, log, false)
            val body = ByteArrayBuilder(64)
            writeNCount(body, norm, log)
            val encoder = FseEncoder(norm, log)
            val bits = ForwardBits(body)
            var i = n
            var s1: Int
            var s2: Int
            if (n and 1 != 0) {
                s1 = encoder.initial(weights[--i]); s2 = encoder.initial(weights[--i])
                s1 = encoder.encode(bits, s1, weights[--i])
            } else {
                s2 = encoder.initial(weights[--i]); s1 = encoder.initial(weights[--i])
            }
            while (i > 0) {
                s2 = encoder.encode(bits, s2, weights[--i])
                s1 = encoder.encode(bits, s1, weights[--i])
            }
            encoder.flush(bits, s2)
            encoder.flush(bits, s1)
            bits.close()
            if (body.size >= 128) return null
            val out = ByteArrayBuilder(body.size + 1)
            out.append(body.size.toByte())
            out.append(body.takeByteArray())
            return out.takeByteArray()
        }
    }
}
