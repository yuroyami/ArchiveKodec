/*
 * Ported from Zopfli (squeeze.c, tree.c).
 *
 * Copyright 2011 Google Inc. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 *
 * Changed from the original: translated to Kotlin; the natural logarithm is computed here from
 * + - * / so results are the same on every platform; path costs are doubles rounded to single
 * precision, as Zopfli's float array holds them.
 */

package io.github.yuroyami.archivekodec.codec.deflate

internal const val ZOPFLI_LARGE_FLOAT = 1e30
private const val LN2 = 0.6931471805599453
private const val SQRT2 = 1.4142135623730951
private const val INV_LOG2 = 1.4426950408889

/**
 * Natural logarithm of [x] > 0 from IEEE-754 bit extraction and + - * / only, so it gives the
 * same bits on every platform: x = 2^e * m, m near 1, and ln m = 2 atanh((m - 1) / (m + 1)).
 */
internal fun zopfliLn(x: Double): Double {
    var bits = x.toRawBits()
    var e = ((bits ushr 52) and 0x7FF).toInt()
    if (e == 0) {
        // Subnormal: scale into the normal range first.
        bits = (x * 18014398509481984.0).toRawBits()
        e = ((bits ushr 52) and 0x7FF).toInt() - 54
    }
    e -= 1023
    var m = Double.fromBits((bits and 0xFFFFFFFFFFFFFL) or (1023L shl 52))
    if (m > SQRT2) {
        m *= 0.5
        e++
    }
    val s = (m - 1.0) / (m + 1.0)
    val s2 = s * s
    // 2 * (s + s^3/3 + ... + s^23/23); |s| <= 0.1716, so the next term is below 1e-19.
    var term = s2 / 23.0
    term = s2 * (term + 1.0 / 21.0)
    term = s2 * (term + 1.0 / 19.0)
    term = s2 * (term + 1.0 / 17.0)
    term = s2 * (term + 1.0 / 15.0)
    term = s2 * (term + 1.0 / 13.0)
    term = s2 * (term + 1.0 / 11.0)
    term = s2 * (term + 1.0 / 9.0)
    term = s2 * (term + 1.0 / 7.0)
    term = s2 * (term + 1.0 / 5.0)
    term = s2 * (term + 1.0 / 3.0)
    val lnM = 2.0 * s * (1.0 + term)
    return e * LN2 + lnM
}

/** `ZopfliCalculateEntropy`: the cost in bits of each of [n] symbols from their counts. */
internal fun zopfliCalculateEntropy(count: IntArray, n: Int, bitLengths: DoubleArray) {
    var sum = 0L
    for (i in 0 until n) sum += count[i]
    sum = sum and 0xFFFFFFFFL
    val log2sum = (if (sum == 0L) zopfliLn(n.toDouble()) else zopfliLn(sum.toDouble())) * INV_LOG2
    for (i in 0 until n) {
        bitLengths[i] = if (count[i] == 0) log2sum else log2sum - zopfliLn(count[i].toDouble()) * INV_LOG2
        if (bitLengths[i] < 0 && bitLengths[i] > -1e-5) bitLengths[i] = 0.0
    }
}

/** [ZOPFLI_LARGE_FLOAT] rounded to single precision, as Zopfli's `float` path costs hold it. */
private val LARGE_SINGLE = toSinglePrecision(ZOPFLI_LARGE_FLOAT)

/**
 * [x] (positive, in single-precision's normal range) rounded to the nearest single-precision
 * value, ties to even, as Zopfli's `float` cost array stores it; computed on the bits of the double.
 */
private fun toSinglePrecision(x: Double): Double {
    val bits = x.toRawBits()
    val low = bits and 0x1FFFFFFFL
    var rounded = bits and 0x1FFFFFFFL.inv()
    if (low > 0x10000000L || (low == 0x10000000L && (rounded and 0x20000000L) != 0L)) rounded += 0x20000000L
    return Double.fromBits(rounded)
}

/** Zopfli's `SymbolStats`: symbol counts and their costs in bits. */
private class SymbolStats {
    val litlens = IntArray(ZOPFLI_NUM_LL)
    val dists = IntArray(ZOPFLI_NUM_D)
    val llSymbols = DoubleArray(ZOPFLI_NUM_LL)
    val dSymbols = DoubleArray(ZOPFLI_NUM_D)

    /** `CopyStats`. */
    fun copyFrom(source: SymbolStats) {
        source.litlens.copyInto(litlens)
        source.dists.copyInto(dists)
        source.llSymbols.copyInto(llSymbols)
        source.dSymbols.copyInto(dSymbols)
    }

    /** `AddWeighedStatFreqs` with this as both the first input and the result. */
    fun addWeighed(w1: Double, other: SymbolStats, w2: Double) {
        for (i in 0 until ZOPFLI_NUM_LL) litlens[i] = (litlens[i] * w1 + other.litlens[i] * w2).toLong().toInt()
        for (i in 0 until ZOPFLI_NUM_D) dists[i] = (dists[i] * w1 + other.dists[i] * w2).toLong().toInt()
        litlens[256] = 1
    }

    /** `ClearStatFreqs`. */
    fun clearFreqs() {
        litlens.fill(0)
        dists.fill(0)
    }

    /** `CalculateStatistics`. */
    fun calculate() {
        zopfliCalculateEntropy(litlens, ZOPFLI_NUM_LL, llSymbols)
        zopfliCalculateEntropy(dists, ZOPFLI_NUM_D, dSymbols)
    }

    /** `GetStatistics`: add the counts of [store] and recompute the costs. */
    fun gather(store: ZopfliLz77Store) {
        for (i in 0 until store.size) {
            if (store.dists[i] == 0) {
                litlens[store.litlens[i]]++
            } else {
                litlens[zopfliLengthSymbol(store.litlens[i])]++
                dists[zopfliDistSymbol(store.dists[i])]++
            }
        }
        litlens[256] = 1
        calculate()
    }
}

/** Zopfli's `RanState`: George Marsaglia's multiply-with-carry generator. */
private class RanState {
    private var mW = 1
    private var mZ = 2

    /** `Ran`: the next 32-bit value, as an unsigned number in a Long. */
    fun next(): Long {
        mZ = 36969 * (mZ and 65535) + (mZ ushr 16)
        mW = 18000 * (mW and 65535) + (mW ushr 16)
        return ((mZ shl 16) + mW).toLong() and 0xFFFFFFFFL
    }

    /** `RandomizeFreqs`: replace about a third of the counts with randomly chosen others. */
    private fun randomizeFreqs(freqs: IntArray, n: Int) {
        for (i in 0 until n) {
            if ((next() ushr 4) % 3 == 0L) freqs[i] = freqs[(next() % n).toInt()]
        }
    }

    /** `RandomizeStatFreqs`. */
    fun randomize(stats: SymbolStats) {
        randomizeFreqs(stats.litlens, ZOPFLI_NUM_LL)
        randomizeFreqs(stats.dists, ZOPFLI_NUM_D)
        stats.litlens[256] = 1
    }
}

/** The cost model of a squeeze run: the fixed tree's (`GetCostFixed`) when [stats] is null, else `GetCostStat`. */
private fun cost(litlen: Int, dist: Int, stats: SymbolStats?): Double {
    if (stats == null) {
        if (dist == 0) return if (litlen <= 143) 8.0 else 9.0
        val dbits = zopfliDistExtraBits(dist)
        val lbits = zopfliLengthExtraBits(litlen)
        val lsym = zopfliLengthSymbol(litlen)
        var c = if (lsym <= 279) 7 else 8
        c += 5
        return (c + dbits + lbits).toDouble()
    }
    if (dist == 0) return stats.llSymbols[litlen]
    val lsym = zopfliLengthSymbol(litlen)
    val lbits = zopfliLengthExtraBits(litlen)
    val dsym = zopfliDistSymbol(dist)
    val dbits = zopfliDistExtraBits(dist)
    return lbits + dbits + stats.llSymbols[lsym] + stats.dSymbols[dsym]
}

private val DSYMBOLS = intArrayOf(
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513,
    769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
)

/** `GetCostModelMinCost`. */
private fun costModelMinCost(stats: SymbolStats?): Double {
    var bestLength = 0
    var bestDist = 0
    var minCost = ZOPFLI_LARGE_FLOAT
    for (i in 3 until 259) {
        val c = cost(i, 1, stats)
        if (c < minCost) {
            bestLength = i
            minCost = c
        }
    }
    minCost = ZOPFLI_LARGE_FLOAT
    for (i in 0 until 30) {
        val c = cost(3, DSYMBOLS[i], stats)
        if (c < minCost) {
            bestDist = DSYMBOLS[i]
            minCost = c
        }
    }
    return cost(bestLength, bestDist, stats)
}

/** Working arrays of one squeeze over a block: `length_array`, `costs`, the path and the hash. */
private class SqueezeWork(blockSize: Int) {
    val lengthArray = IntArray(blockSize + 1)
    val costs = DoubleArray(blockSize + 1)
    var path = IntArray(64)
    var pathSize = 0
    val h = ZopfliHash()
    val sublen = IntArray(259)
}

/** `GetBestLengths`: the forward pass, the cheapest way to reach each byte under the cost model. */
private fun getBestLengths(s: ZopfliBlockState, input: ByteArray, instart: Int, inend: Int, stats: SymbolStats?, w: SqueezeWork): Double {
    val blockSize = inend - instart
    if (instart == inend) return 0.0
    val windowStart = if (instart > ZOPFLI_WINDOW_SIZE) instart - ZOPFLI_WINDOW_SIZE else 0
    val minCost = costModelMinCost(stats)
    val h = w.h
    val costs = w.costs
    val lengthArray = w.lengthArray
    val sublen = w.sublen
    h.reset()
    h.warmup(input, windowStart, inend)
    for (i in windowStart until instart) h.update(input, i, inend)
    for (i in 1..blockSize) costs[i] = LARGE_SINGLE
    costs[0] = 0.0
    lengthArray[0] = 0

    var i = instart
    while (i < inend) {
        var j = i - instart
        h.update(input, i, inend)
        if (h.same[i and ZOPFLI_WINDOW_MASK] > ZOPFLI_MAX_MATCH * 2 && i > instart + ZOPFLI_MAX_MATCH + 1 &&
            i + ZOPFLI_MAX_MATCH * 2 + 1 < inend && h.same[(i - ZOPFLI_MAX_MATCH) and ZOPFLI_WINDOW_MASK] > ZOPFLI_MAX_MATCH
        ) {
            val symbolCost = cost(ZOPFLI_MAX_MATCH, 1, stats)
            for (k in 0 until ZOPFLI_MAX_MATCH) {
                costs[j + ZOPFLI_MAX_MATCH] = toSinglePrecision(costs[j] + symbolCost)
                lengthArray[j + ZOPFLI_MAX_MATCH] = ZOPFLI_MAX_MATCH
                i++
                j++
                h.update(input, i, inend)
            }
        }
        s.findLongestMatch(h, input, i, inend, ZOPFLI_MAX_MATCH, sublen)
        val leng = s.foundLength
        if (i + 1 <= inend) {
            val newCost = cost(input[i].toInt() and 0xFF, 0, stats) + costs[j]
            if (newCost < costs[j + 1]) {
                costs[j + 1] = toSinglePrecision(newCost)
                lengthArray[j + 1] = 1
            }
        }
        val kend = minOf(leng, inend - i)
        val minCostAddCostJ = minCost + costs[j]
        for (k in 3..kend) {
            if (costs[j + k] <= minCostAddCostJ) continue
            val newCost = cost(k, sublen[k], stats) + costs[j]
            if (newCost < costs[j + k]) {
                costs[j + k] = toSinglePrecision(newCost)
                lengthArray[j + k] = k
            }
        }
        i++
    }
    return costs[blockSize]
}

/** `TraceBackwards`: the lengths of the cheapest path, first to last. */
private fun traceBackwards(size: Int, w: SqueezeWork) {
    w.pathSize = 0
    if (size == 0) return
    var index = size
    while (true) {
        if (w.pathSize == w.path.size) w.path = w.path.copyOf(w.path.size * 2)
        w.path[w.pathSize++] = w.lengthArray[index]
        index -= w.lengthArray[index]
        if (index == 0) break
    }
    w.path.reverse(0, w.pathSize)
}

/** `FollowPath`: store the path's literals and matches, finding each match's distance again. */
private fun followPath(s: ZopfliBlockState, input: ByteArray, instart: Int, inend: Int, w: SqueezeWork, store: ZopfliLz77Store) {
    if (instart == inend) return
    val windowStart = if (instart > ZOPFLI_WINDOW_SIZE) instart - ZOPFLI_WINDOW_SIZE else 0
    val h = w.h
    h.reset()
    h.warmup(input, windowStart, inend)
    for (i in windowStart until instart) h.update(input, i, inend)
    var pos = instart
    for (i in 0 until w.pathSize) {
        var length = w.path[i]
        h.update(input, pos, inend)
        if (length >= ZOPFLI_MIN_MATCH) {
            s.findLongestMatch(h, input, pos, inend, length, null)
            store.store(length, s.foundDistance, pos)
        } else {
            length = 1
            store.store(input[pos].toInt() and 0xFF, 0, pos)
        }
        for (j in 1 until length) h.update(input, pos + j, inend)
        pos += length
    }
}

/** `LZ77OptimalRun`: one squeeze under the cost model, its path stored in [store]. */
private fun lz77OptimalRun(s: ZopfliBlockState, input: ByteArray, instart: Int, inend: Int, stats: SymbolStats?, w: SqueezeWork, store: ZopfliLz77Store): Double {
    val c = getBestLengths(s, input, instart, inend, stats, w)
    traceBackwards(inend - instart, w)
    followPath(s, input, instart, inend, w, store)
    return c
}

/** `ZopfliLZ77Optimal`: iterated squeezes, each with the statistics of the last, perturbed once they stall. */
internal fun zopfliLz77Optimal(s: ZopfliBlockState, input: ByteArray, instart: Int, inend: Int, numIterations: Int, store: ZopfliLz77Store) {
    val w = SqueezeWork(inend - instart)
    val currentStore = ZopfliLz77Store(input)
    val stats = SymbolStats()
    val bestStats = SymbolStats()
    val lastStats = SymbolStats()
    var bestCost = ZOPFLI_LARGE_FLOAT
    var lastCost = 0.0
    val ranState = RanState()
    var lastRandomStep = -1

    zopfliLz77Greedy(s, input, instart, inend, currentStore, w.h)
    stats.gather(currentStore)
    for (i in 0 until numIterations) {
        currentStore.clear()
        lz77OptimalRun(s, input, instart, inend, stats, w, currentStore)
        val cost = zopfliCalculateBlockSize(currentStore, 0, currentStore.size, 2)
        if (cost < bestCost) {
            store.copyFrom(currentStore)
            bestStats.copyFrom(stats)
            bestCost = cost
        }
        lastStats.copyFrom(stats)
        stats.clearFreqs()
        stats.gather(currentStore)
        if (lastRandomStep != -1) {
            stats.addWeighed(1.0, lastStats, 0.5)
            stats.calculate()
        }
        if (i > 5 && cost == lastCost) {
            stats.copyFrom(bestStats)
            ranState.randomize(stats)
            stats.calculate()
            lastRandomStep = i
        }
        lastCost = cost
    }
}

/** `ZopfliLZ77OptimalFixed`: one squeeze under the fixed tree's costs. */
internal fun zopfliLz77OptimalFixed(s: ZopfliBlockState, input: ByteArray, instart: Int, inend: Int, store: ZopfliLz77Store) {
    val w = SqueezeWork(inend - instart)
    lz77OptimalRun(s, input, instart, inend, null, w, store)
}
