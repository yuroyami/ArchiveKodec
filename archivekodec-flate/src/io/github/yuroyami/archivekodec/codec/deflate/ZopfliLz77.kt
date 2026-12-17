/*
 * Ported from Zopfli (hash.c, cache.c, lz77.c, symbols.h).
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
 * Changed from the original: translated to Kotlin; the window may be smaller than 32 KiB.
 */

package io.github.yuroyami.archivekodec.codec.deflate

internal const val ZOPFLI_MAX_MATCH = 258
internal const val ZOPFLI_MIN_MATCH = 3
internal const val ZOPFLI_NUM_LL = 288
internal const val ZOPFLI_NUM_D = 32
internal const val ZOPFLI_WINDOW_SIZE = 32768
internal const val ZOPFLI_WINDOW_MASK = ZOPFLI_WINDOW_SIZE - 1
private const val ZOPFLI_CACHE_LENGTH = 8
private const val ZOPFLI_MAX_CHAIN_HITS = 8192
private const val HASH_SHIFT = 5
private const val HASH_MASK = 32767

private val LENGTH_BASES = intArrayOf(
    3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31,
    35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258,
)
private val LENGTH_SYMBOL_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
private val DIST_SYMBOL_EXTRA = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)
private val LENGTH_SLOTS = IntArray(ZOPFLI_MAX_MATCH + 1).also { t ->
    for (slot in 0 until 29) {
        val end = if (slot == 28) 259 else LENGTH_BASES[slot + 1]
        for (len in LENGTH_BASES[slot] until end) t[len] = slot
    }
}

/** Zopfli's `ZopfliGetLengthSymbol`: the litlen symbol, 257 to 285, of match length [l]. */
internal fun zopfliLengthSymbol(l: Int): Int = 257 + LENGTH_SLOTS[l]

/** Zopfli's `ZopfliGetLengthExtraBits`. */
internal fun zopfliLengthExtraBits(l: Int): Int = LENGTH_SYMBOL_EXTRA[LENGTH_SLOTS[l]]

/** Zopfli's `ZopfliGetLengthExtraBitsValue`. */
internal fun zopfliLengthExtraBitsValue(l: Int): Int = l - LENGTH_BASES[LENGTH_SLOTS[l]]

/** Zopfli's `ZopfliGetLengthSymbolExtraBits` for symbol [s], 257 to 285. */
internal fun zopfliLengthSymbolExtraBits(s: Int): Int = LENGTH_SYMBOL_EXTRA[s - 257]

/** Zopfli's `ZopfliGetDistSymbolExtraBits`. */
internal fun zopfliDistSymbolExtraBits(s: Int): Int = DIST_SYMBOL_EXTRA[s]

/** Zopfli's `ZopfliGetDistSymbol`. */
internal fun zopfliDistSymbol(dist: Int): Int {
    if (dist < 5) return dist - 1
    val l = 31 - (dist - 1).countLeadingZeroBits()
    val r = ((dist - 1) ushr (l - 1)) and 1
    return l * 2 + r
}

/** Zopfli's `ZopfliGetDistExtraBits`. */
internal fun zopfliDistExtraBits(dist: Int): Int = if (dist < 5) 0 else 30 - (dist - 1).countLeadingZeroBits()

/** Zopfli's `ZopfliGetDistExtraBitsValue`. */
internal fun zopfliDistExtraBitsValue(dist: Int): Int {
    if (dist < 5) return 0
    val l = 31 - (dist - 1).countLeadingZeroBits()
    return (dist - (1 + (1 shl l))) and ((1 shl (l - 1)) - 1)
}

/** Zopfli's `ZopfliHash`: the rolling hash chains, with the second hash and the run lengths of `ZOPFLI_HASH_SAME`. */
internal class ZopfliHash {
    val head = IntArray(65536)
    val prev = IntArray(ZOPFLI_WINDOW_SIZE)
    val hashval = IntArray(ZOPFLI_WINDOW_SIZE)
    var value = 0
    val head2 = IntArray(65536)
    val prev2 = IntArray(ZOPFLI_WINDOW_SIZE)
    val hashval2 = IntArray(ZOPFLI_WINDOW_SIZE)
    var value2 = 0
    val same = IntArray(ZOPFLI_WINDOW_SIZE)

    /** `ZopfliResetHash`. */
    fun reset() {
        value = 0
        head.fill(-1)
        for (i in 0 until ZOPFLI_WINDOW_SIZE) {
            prev[i] = i
            hashval[i] = -1
        }
        same.fill(0)
        value2 = 0
        head2.fill(-1)
        for (i in 0 until ZOPFLI_WINDOW_SIZE) {
            prev2[i] = i
            hashval2[i] = -1
        }
    }

    /** `UpdateHashValue`: roll byte [c] into the hash. */
    private fun updateValue(c: Int) {
        value = ((value shl HASH_SHIFT) xor c) and HASH_MASK
    }

    /** `ZopfliUpdateHash`: add position [pos]; calls must be for consecutive positions. */
    fun update(array: ByteArray, pos: Int, end: Int) {
        val hpos = pos and ZOPFLI_WINDOW_MASK
        updateValue(if (pos + ZOPFLI_MIN_MATCH <= end) array[pos + ZOPFLI_MIN_MATCH - 1].toInt() and 0xFF else 0)
        hashval[hpos] = value
        prev[hpos] = if (head[value] != -1 && hashval[head[value]] == value) head[value] else hpos
        head[value] = hpos

        var amount = 0
        val previousSame = same[(pos - 1) and ZOPFLI_WINDOW_MASK]
        if (previousSame > 1) amount = previousSame - 1
        while (pos + amount + 1 < end && array[pos] == array[pos + amount + 1] && amount < 65535) amount++
        same[hpos] = amount

        value2 = ((same[hpos] - ZOPFLI_MIN_MATCH) and 255) xor value
        hashval2[hpos] = value2
        prev2[hpos] = if (head2[value2] != -1 && hashval2[head2[value2]] == value2) head2[value2] else hpos
        head2[value2] = hpos
    }

    /** `ZopfliWarmupHash`. */
    fun warmup(array: ByteArray, pos: Int, end: Int) {
        updateValue(array[pos].toInt() and 0xFF)
        if (pos + 1 < end) updateValue(array[pos + 1].toInt() and 0xFF)
    }
}

/** Zopfli's `ZopfliLongestMatchCache`: per position the longest match and the distances of up to eight shorter lengths. */
internal class ZopfliMatchCache(blockSize: Int) {
    val length = IntArray(blockSize).also { it.fill(1) }
    val dist = IntArray(blockSize)
    val sublen = ByteArray(ZOPFLI_CACHE_LENGTH * 3 * blockSize)

    /** The cache byte at [i], unsigned. */
    private fun at(i: Int): Int = sublen[i].toInt() and 0xFF

    /** `ZopfliSublenToCache`. */
    fun sublenToCache(sub: IntArray, pos: Int, len: Int) {
        val cache = ZOPFLI_CACHE_LENGTH * pos * 3
        if (len < 3) return
        var j = 0
        var bestLength = 0
        for (i in 3..len) {
            if (i == len || sub[i] != sub[i + 1]) {
                sublen[cache + j * 3] = (i - 3).toByte()
                sublen[cache + j * 3 + 1] = sub[i].toByte()
                sublen[cache + j * 3 + 2] = (sub[i] ushr 8).toByte()
                bestLength = i
                j++
                if (j >= ZOPFLI_CACHE_LENGTH) break
            }
        }
        if (j < ZOPFLI_CACHE_LENGTH) sublen[cache + (ZOPFLI_CACHE_LENGTH - 1) * 3] = (bestLength - 3).toByte()
    }

    /** `ZopfliCacheToSublen`. */
    fun cacheToSublen(pos: Int, len: Int, sub: IntArray) {
        if (len < 3) return
        val maxLength = maxCachedSublen(pos)
        var prevLength = 0
        val cache = ZOPFLI_CACHE_LENGTH * pos * 3
        for (j in 0 until ZOPFLI_CACHE_LENGTH) {
            val length = at(cache + j * 3) + 3
            val d = at(cache + j * 3 + 1) + 256 * at(cache + j * 3 + 2)
            for (i in prevLength..length) sub[i] = d
            if (length == maxLength) break
            prevLength = length + 1
        }
    }

    /** `ZopfliMaxCachedSublen`. */
    fun maxCachedSublen(pos: Int): Int {
        val cache = ZOPFLI_CACHE_LENGTH * pos * 3
        if (at(cache + 1) == 0 && at(cache + 2) == 0) return 0
        return at(cache + (ZOPFLI_CACHE_LENGTH - 1) * 3) + 3
    }
}

/**
 * Zopfli's `ZopfliLZ77Store`: literals and length/distance pairs with their positions, symbols,
 * and cumulative histograms every 288 (and 32) entries.
 */
internal class ZopfliLz77Store(val data: ByteArray) {
    var size = 0
        private set
    var litlens = IntArray(16)
        private set
    var dists = IntArray(16)
        private set
    var pos = IntArray(16)
        private set
    var llSymbol = IntArray(16)
        private set
    var dSymbol = IntArray(16)
        private set
    private var llCounts = IntArray(ZOPFLI_NUM_LL)
    private var dCounts = IntArray(ZOPFLI_NUM_D)

    /** `ZopfliCleanLZ77Store` and `ZopfliInitLZ77Store`: empty the store. */
    fun clear() {
        size = 0
    }

    /** Grow the arrays to hold [n] entries and their histogram chunks. */
    private fun ensure(n: Int) {
        if (n > litlens.size) {
            val cap = maxOf(n, litlens.size * 2)
            litlens = litlens.copyOf(cap)
            dists = dists.copyOf(cap)
            pos = pos.copyOf(cap)
            llSymbol = llSymbol.copyOf(cap)
            dSymbol = dSymbol.copyOf(cap)
        }
        val llNeed = ZOPFLI_NUM_LL * ((n + ZOPFLI_NUM_LL - 1) / ZOPFLI_NUM_LL)
        if (llNeed > llCounts.size) llCounts = llCounts.copyOf(maxOf(llNeed, llCounts.size * 2))
        val dNeed = ZOPFLI_NUM_D * ((n + ZOPFLI_NUM_D - 1) / ZOPFLI_NUM_D)
        if (dNeed > dCounts.size) dCounts = dCounts.copyOf(maxOf(dNeed, dCounts.size * 2))
    }

    /** `ZopfliStoreLitLenDist`. */
    fun store(length: Int, dist: Int, position: Int) {
        val origSize = size
        ensure(origSize + 1)
        val llStart = ZOPFLI_NUM_LL * (origSize / ZOPFLI_NUM_LL)
        val dStart = ZOPFLI_NUM_D * (origSize / ZOPFLI_NUM_D)
        if (origSize % ZOPFLI_NUM_LL == 0) {
            for (i in 0 until ZOPFLI_NUM_LL) llCounts[origSize + i] = if (origSize == 0) 0 else llCounts[origSize - ZOPFLI_NUM_LL + i]
        }
        if (origSize % ZOPFLI_NUM_D == 0) {
            for (i in 0 until ZOPFLI_NUM_D) dCounts[origSize + i] = if (origSize == 0) 0 else dCounts[origSize - ZOPFLI_NUM_D + i]
        }
        litlens[origSize] = length
        dists[origSize] = dist
        pos[origSize] = position
        if (dist == 0) {
            llSymbol[origSize] = length
            dSymbol[origSize] = 0
            llCounts[llStart + length]++
        } else {
            val ls = zopfliLengthSymbol(length)
            val ds = zopfliDistSymbol(dist)
            llSymbol[origSize] = ls
            dSymbol[origSize] = ds
            llCounts[llStart + ls]++
            dCounts[dStart + ds]++
        }
        size = origSize + 1
    }

    /** `ZopfliCopyLZ77Store`: become a copy of [source]. */
    fun copyFrom(source: ZopfliLz77Store) {
        size = 0
        ensure(source.size)
        source.litlens.copyInto(litlens, 0, 0, source.size)
        source.dists.copyInto(dists, 0, 0, source.size)
        source.pos.copyInto(pos, 0, 0, source.size)
        source.llSymbol.copyInto(llSymbol, 0, 0, source.size)
        source.dSymbol.copyInto(dSymbol, 0, 0, source.size)
        val llSize = ZOPFLI_NUM_LL * ((source.size + ZOPFLI_NUM_LL - 1) / ZOPFLI_NUM_LL)
        val dSize = ZOPFLI_NUM_D * ((source.size + ZOPFLI_NUM_D - 1) / ZOPFLI_NUM_D)
        source.llCounts.copyInto(llCounts, 0, 0, llSize)
        source.dCounts.copyInto(dCounts, 0, 0, dSize)
        size = source.size
    }

    /** `ZopfliAppendLZ77Store`: append every entry of [source]. */
    fun appendFrom(source: ZopfliLz77Store) {
        for (i in 0 until source.size) store(source.litlens[i], source.dists[i], source.pos[i])
    }

    /** `ZopfliLZ77GetByteRange`: input bytes covered by entries [lstart, lend). */
    fun byteRange(lstart: Int, lend: Int): Int {
        if (lstart == lend) return 0
        val l = lend - 1
        return pos[l] + (if (dists[l] == 0) 1 else litlens[l]) - pos[lstart]
    }

    /** `ZopfliLZ77GetHistogramAt`: counts of entries 0 to [lpos] from the chunk's cumulative histogram. */
    private fun histogramAt(lpos: Int, ll: IntArray, d: IntArray) {
        val llPos = ZOPFLI_NUM_LL * (lpos / ZOPFLI_NUM_LL)
        val dPos = ZOPFLI_NUM_D * (lpos / ZOPFLI_NUM_D)
        for (i in 0 until ZOPFLI_NUM_LL) ll[i] = llCounts[llPos + i]
        var i = lpos + 1
        while (i < llPos + ZOPFLI_NUM_LL && i < size) {
            ll[llSymbol[i]]--
            i++
        }
        for (k in 0 until ZOPFLI_NUM_D) d[k] = dCounts[dPos + k]
        i = lpos + 1
        while (i < dPos + ZOPFLI_NUM_D && i < size) {
            if (dists[i] != 0) d[dSymbol[i]]--
            i++
        }
    }

    /** `ZopfliLZ77GetHistogram`: symbol counts of entries [lstart, lend), without the end symbol. */
    fun histogram(lstart: Int, lend: Int, ll: IntArray, d: IntArray) {
        if (lstart + ZOPFLI_NUM_LL * 3 > lend) {
            ll.fill(0, 0, ZOPFLI_NUM_LL)
            d.fill(0, 0, ZOPFLI_NUM_D)
            for (i in lstart until lend) {
                ll[llSymbol[i]]++
                if (dists[i] != 0) d[dSymbol[i]]++
            }
        } else {
            histogramAt(lend - 1, ll, d)
            if (lstart > 0) {
                val ll2 = IntArray(ZOPFLI_NUM_LL)
                val d2 = IntArray(ZOPFLI_NUM_D)
                histogramAt(lstart - 1, ll2, d2)
                for (i in 0 until ZOPFLI_NUM_LL) ll[i] -= ll2[i]
                for (i in 0 until ZOPFLI_NUM_D) d[i] -= d2[i]
            }
        }
    }
}

/** Zopfli's `ZopfliBlockState`: the block bounds, the match cache if any, and the window size for matches. */
internal class ZopfliBlockState(val blockStart: Int, val blockEnd: Int, addCache: Boolean, val window: Int) {
    val lmc: ZopfliMatchCache? = if (addCache) ZopfliMatchCache(blockEnd - blockStart) else null

    /** Distance and length found by the last [findLongestMatch]. */
    var foundDistance = 0
    var foundLength = 0
    private var cacheLimit = 0

    /** `TryGetFromLongestMatchCache`: true if the cache answered; otherwise [cacheLimit] is the limit to search with. */
    private fun tryGetFromCache(pos: Int, limitIn: Int, sublen: IntArray?): Boolean {
        cacheLimit = limitIn
        val lmc = lmc ?: return false
        val lmcPos = pos - blockStart
        val cacheAvailable = lmc.length[lmcPos] == 0 || lmc.dist[lmcPos] != 0
        val limitOk = cacheAvailable && (limitIn == ZOPFLI_MAX_MATCH || lmc.length[lmcPos] <= limitIn ||
            (sublen != null && lmc.maxCachedSublen(lmcPos) >= limitIn))
        if (limitOk && cacheAvailable) {
            if (sublen == null || lmc.length[lmcPos] <= lmc.maxCachedSublen(lmcPos)) {
                var length = lmc.length[lmcPos]
                if (length > limitIn) length = limitIn
                if (sublen != null) {
                    lmc.cacheToSublen(lmcPos, length, sublen)
                    foundDistance = sublen[length]
                } else {
                    foundDistance = lmc.dist[lmcPos]
                }
                foundLength = length
                return true
            }
            cacheLimit = lmc.length[lmcPos]
        }
        return false
    }

    /** `StoreInLongestMatchCache`. */
    private fun storeInCache(pos: Int, limit: Int, sublen: IntArray?, distance: Int, length: Int) {
        val lmc = lmc ?: return
        val lmcPos = pos - blockStart
        val cacheAvailable = lmc.length[lmcPos] == 0 || lmc.dist[lmcPos] != 0
        if (limit == ZOPFLI_MAX_MATCH && sublen != null && !cacheAvailable) {
            lmc.dist[lmcPos] = if (length < ZOPFLI_MIN_MATCH) 0 else distance
            lmc.length[lmcPos] = if (length < ZOPFLI_MIN_MATCH) 0 else length
            lmc.sublenToCache(sublen, lmcPos, length)
        }
    }

    /**
     * `ZopfliFindLongestMatch`: the longest match at [pos] of at most [limitIn] bytes, in
     * [foundLength] and [foundDistance]; [sublen], if given, gets the smallest distance per length.
     */
    fun findLongestMatch(h: ZopfliHash, array: ByteArray, pos: Int, size: Int, limitIn: Int, sublen: IntArray?) {
        if (tryGetFromCache(pos, limitIn, sublen)) return
        var limit = cacheLimit
        if (size - pos < ZOPFLI_MIN_MATCH) {
            foundLength = 0
            foundDistance = 0
            return
        }
        if (pos + limit > size) limit = size - pos
        val arrayEnd = pos + limit
        val hpos = pos and ZOPFLI_WINDOW_MASK
        var bestDist = 0
        var bestLength = 1
        var chainCounter = ZOPFLI_MAX_CHAIN_HITS

        var hHead = h.head
        var hPrev = h.prev
        var hHashval = h.hashval
        var hVal = h.value
        var switched = false

        var pp = hHead[hVal]
        var p = hPrev[pp]
        var dist = if (p < pp) pp - p else (ZOPFLI_WINDOW_SIZE - p) + pp
        while (dist < window) {
            var currentLength = 0
            if (dist > 0) {
                if (pos + bestLength >= size || array[pos + bestLength] == array[pos - dist + bestLength]) {
                    var scan = pos
                    var match = pos - dist
                    val same0 = h.same[pos and ZOPFLI_WINDOW_MASK]
                    if (same0 > 2 && array[scan] == array[match]) {
                        val same1 = h.same[(pos - dist) and ZOPFLI_WINDOW_MASK]
                        var same = if (same0 < same1) same0 else same1
                        if (same > limit) same = limit
                        scan += same
                        match += same
                    }
                    while (scan != arrayEnd && array[scan] == array[match]) {
                        scan++
                        match++
                    }
                    currentLength = scan - pos
                }
                if (currentLength > bestLength) {
                    if (sublen != null) for (j in bestLength + 1..currentLength) sublen[j] = dist
                    bestDist = dist
                    bestLength = currentLength
                    if (currentLength >= limit) break
                }
            }
            if (!switched && bestLength >= h.same[hpos] && h.value2 == h.hashval2[p]) {
                hHead = h.head2
                hPrev = h.prev2
                hHashval = h.hashval2
                hVal = h.value2
                switched = true
            }
            pp = p
            p = hPrev[p]
            if (p == pp) break
            dist += if (p < pp) pp - p else (ZOPFLI_WINDOW_SIZE - p) + pp
            chainCounter--
            if (chainCounter <= 0) break
        }
        storeInCache(pos, limit, sublen, bestDist, bestLength)
        foundDistance = bestDist
        foundLength = bestLength
    }
}

/** `GetLengthScore`: a match length, one less when the distance is over 1024. */
private fun lengthScore(length: Int, distance: Int): Int = if (distance > 1024) length - 1 else length

/** `ZopfliLZ77Greedy`: lazy-matching LZ77 of `input[instart, inend)` into [store], earlier bytes as the dictionary. */
internal fun zopfliLz77Greedy(s: ZopfliBlockState, input: ByteArray, instart: Int, inend: Int, store: ZopfliLz77Store, h: ZopfliHash) {
    if (instart == inend) return
    val windowStart = if (instart > ZOPFLI_WINDOW_SIZE) instart - ZOPFLI_WINDOW_SIZE else 0
    val dummySublen = IntArray(259)
    var prevLength = 0
    var prevMatch = 0
    var matchAvailable = false
    h.reset()
    h.warmup(input, windowStart, inend)
    for (i in windowStart until instart) h.update(input, i, inend)
    var i = instart - 1
    while (++i < inend) {
        h.update(input, i, inend)
        s.findLongestMatch(h, input, i, inend, ZOPFLI_MAX_MATCH, dummySublen)
        var leng = s.foundLength
        var dist = s.foundDistance
        var lengthScore = lengthScore(leng, dist)
        val prevLengthScore = lengthScore(prevLength, prevMatch)
        if (matchAvailable) {
            matchAvailable = false
            if (lengthScore > prevLengthScore + 1) {
                store.store(input[i - 1].toInt() and 0xFF, 0, i - 1)
                if (lengthScore >= ZOPFLI_MIN_MATCH && leng < ZOPFLI_MAX_MATCH) {
                    matchAvailable = true
                    prevLength = leng
                    prevMatch = dist
                    continue
                }
            } else {
                leng = prevLength
                dist = prevMatch
                lengthScore = prevLengthScore
                store.store(leng, dist, i - 1)
                for (j in 2 until leng) {
                    i++
                    h.update(input, i, inend)
                }
                continue
            }
        } else if (lengthScore >= ZOPFLI_MIN_MATCH && leng < ZOPFLI_MAX_MATCH) {
            matchAvailable = true
            prevLength = leng
            prevMatch = dist
            continue
        }
        if (lengthScore >= ZOPFLI_MIN_MATCH) {
            store.store(leng, dist, i)
        } else {
            leng = 1
            store.store(input[i].toInt() and 0xFF, 0, i)
        }
        for (j in 1 until leng) {
            i++
            h.update(input, i, inend)
        }
    }
}
