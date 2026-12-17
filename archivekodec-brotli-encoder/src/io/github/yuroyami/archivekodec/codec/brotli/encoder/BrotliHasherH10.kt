/*
 * Ported from brotli 1.1.0 (c/enc: hash.h, hash_to_binary_tree_inc.h).
 *
 * Copyright 2010, 2016 Google Inc. All Rights Reserved.
 * Copyright (c) 2009, 2010, 2013-2016 by the Brotli Authors.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software
 * and associated documentation files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use, copy, modify, merge, publish,
 * distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or
 * substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING
 * BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package io.github.yuroyami.archivekodec.codec.brotli.encoder

import io.github.yuroyami.archivekodec.codec.brotli.BrotliBytes
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants

/**
 * A growable list of hash.h's `BackwardMatch`: a distance and the length shifted left by 5 with
 * the dictionary length code (0 when equal to the length) in the low 5 bits.
 */
internal class BackwardMatches(capacity: Int) {
    var distance = IntArray(capacity)
        private set
    var lengthAndCode = IntArray(capacity)
        private set

    /** Make room for [n] entries, keeping the existing ones. */
    fun ensureCapacity(n: Int) {
        if (n <= distance.size) return
        val c = maxOf(n, distance.size * 2)
        distance = distance.copyOf(c)
        lengthAndCode = lengthAndCode.copyOf(c)
    }

    /** `InitBackwardMatch`. */
    fun set(i: Int, dist: Long, len: Int) {
        distance[i] = dist.toInt()
        lengthAndCode[i] = len shl 5
    }

    /** `InitDictionaryBackwardMatch`. */
    fun setDictionary(i: Int, dist: Long, len: Int, lenCode: Int) {
        distance[i] = dist.toInt()
        lengthAndCode[i] = (len shl 5) or (if (len == lenCode) 0 else lenCode)
    }

    /** Copy entry [from] to [to]. */
    fun copy(to: Int, from: Int) {
        distance[to] = distance[from]
        lengthAndCode[to] = lengthAndCode[from]
    }

    /** `BackwardMatchLength`. */
    fun length(i: Int): Int = lengthAndCode[i] ushr 5

    /** `BackwardMatchLengthCode`. */
    fun lengthCode(i: Int): Int {
        val code = lengthAndCode[i] and 31
        return if (code != 0) code else length(i)
    }

    /** The distance as the unsigned value brotli stores. */
    fun distanceOf(i: Int): Long = distance[i].toLong() and 0xFFFFFFFFL
}

/**
 * Binary-tree hasher of qualities 10 and 11: hash_to_binary_tree_inc.h (H10). Each of the 2^17
 * buckets roots a tree of earlier positions sharing a 4-byte hash, ordered by the 128 bytes
 * that follow and heap-ordered by position; a search re-roots the tree at the new position.
 */
internal class HasherH10(lgwin: Int) {
    private val windowMask = (1 shl lgwin) - 1
    private val invalidPos = (0L - windowMask) and 0xFFFFFFFFL
    private val buckets = IntArray(BUCKET_SIZE)
    // Two nodes per window position. Brotli allocates them all; for windows over 24 bits the
    // array grows with the input instead ([reserve]), as only written nodes are ever read.
    private val growing = lgwin > BrotliConstants.MAX_WINDOW_BITS
    private var forest = IntArray(if (growing) 0 else 2 shl lgwin)

    /**
     * Make room for the nodes of positions before [end] (a wrapped position). With a 2^30
     * window the nodes of 1 GiB of input would pass the largest array, so such input is refused.
     */
    fun reserve(end: Long) {
        if (!growing) return
        val need = 2 * minOf(end, windowMask + 1L)
        if (need <= forest.size) return
        check(need <= MAX_ARRAY_SIZE) {
            "brotli qualities 10 and 11 with window 30 take less than 1 GiB of input here; use window 29 or less"
        }
        forest = forest.copyOf(minOf(maxOf(need, forest.size * 2L), 2L * (windowMask + 1L), MAX_ARRAY_SIZE).toInt())
    }

    /** `HashBytes`. */
    private fun hashBytes(data: ByteArray, p: Int): Int =
        (BrotliBytes.load32(data, p) * BrotliHasher.HASH_MUL_32) ushr (32 - BUCKET_BITS)

    /** `Prepare`: every tree empty. */
    fun prepare() = buckets.fill(invalidPos.toInt())

    /**
     * Search the bucket of [curIx] for matches longer than [bestLen] (recorded into [matches]
     * from [matchesAt] when not null) and re-root its tree at [curIx] if [maxLength] covers the
     * compared length: `StoreAndFindMatches`. Returns the next free match index.
     */
    private fun storeAndFindMatches(
        data: ByteArray, curIx: Long, mask: Int, maxLength: Int, maxBackward: Long,
        bestLen: IntArray?, matches: BackwardMatches?, matchesAt: Int,
    ): Int {
        var m = matchesAt
        val curIxMasked = curIx.toInt() and mask
        val maxCompLen = minOf(maxLength, MAX_TREE_COMP_LENGTH)
        val shouldReroot = maxLength >= MAX_TREE_COMP_LENGTH
        val key = hashBytes(data, curIxMasked)
        var prevIx = buckets[key].toLong() and 0xFFFFFFFFL
        var nodeLeft = 2 * (curIx.toInt() and windowMask)
        var nodeRight = nodeLeft + 1
        var bestLenLeft = 0
        var bestLenRight = 0
        if (shouldReroot) buckets[key] = curIx.toInt()
        var depthRemaining = MAX_TREE_SEARCH_DEPTH
        while (true) {
            val backward = curIx - prevIx
            val prevIxMasked = prevIx.toInt() and mask
            if (backward <= 0 || backward > maxBackward || depthRemaining == 0) {
                if (shouldReroot) {
                    forest[nodeLeft] = invalidPos.toInt()
                    forest[nodeRight] = invalidPos.toInt()
                }
                break
            }
            val curLen = minOf(bestLenLeft, bestLenRight)
            val len = curLen + BrotliBytes.findMatchLengthWithLimit(
                data, curIxMasked + curLen, prevIxMasked + curLen, maxLength - curLen,
            )
            if (matches != null && len > bestLen!![0]) {
                bestLen[0] = len
                matches.set(m++, backward, len)
            }
            if (len >= maxCompLen) {
                if (shouldReroot) {
                    val prevNode = 2 * (prevIx.toInt() and windowMask)
                    forest[nodeLeft] = forest[prevNode]
                    forest[nodeRight] = forest[prevNode + 1]
                }
                break
            }
            if ((data[curIxMasked + len].toInt() and 0xFF) > (data[prevIxMasked + len].toInt() and 0xFF)) {
                bestLenLeft = len
                if (shouldReroot) forest[nodeLeft] = prevIx.toInt()
                nodeLeft = 2 * (prevIx.toInt() and windowMask) + 1
                prevIx = forest[nodeLeft].toLong() and 0xFFFFFFFFL
            } else {
                bestLenRight = len
                if (shouldReroot) forest[nodeRight] = prevIx.toInt()
                nodeRight = 2 * (prevIx.toInt() and windowMask)
                prevIx = forest[nodeRight].toLong() and 0xFFFFFFFFL
            }
            --depthRemaining
        }
        return m
    }

    /**
     * All matches at [curIx], by strictly increasing length: short distances first, then the
     * tree, then the static dictionary; stores [curIx]: `FindAllMatches`. Writes them to
     * [matches] from [at] and returns their count.
     */
    fun findAllMatches(
        data: ByteArray, mask: Int, curIx: Long, maxLength: Int, maxBackward: Long,
        dictionaryDistance: Long, params: BrotliEncoderParams, matches: BackwardMatches, at: Int,
        dictMatches: IntArray,
    ): Int {
        var m = at
        val curIxMasked = curIx.toInt() and mask
        val bestLen = intArrayOf(1)
        val shortMatchMaxBackward = if (params.quality != BrotliEncoderParams.HQ_ZOPFLIFICATION_QUALITY) 16L else 64L
        var stop = curIx - shortMatchMaxBackward
        if (curIx < shortMatchMaxBackward) stop = 0
        var i = curIx - 1
        while (i > stop && bestLen[0] <= 2) {
            val backward = curIx - i
            if (backward > maxBackward) break
            val prevIx = i.toInt() and mask
            if (data[curIxMasked] == data[prevIx] && data[curIxMasked + 1] == data[prevIx + 1]) {
                val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
                if (len > bestLen[0]) {
                    bestLen[0] = len
                    matches.set(m++, backward, len)
                }
            }
            --i
        }
        if (bestLen[0] < maxLength) {
            m = storeAndFindMatches(data, curIx, mask, maxLength, maxBackward, bestLen, matches, m)
        }
        dictMatches.fill(BrotliStaticDictMatches.INVALID_MATCH)
        val minlen = maxOf(4, bestLen[0] + 1)
        if (BrotliStaticDictMatches.findAll(data, curIxMasked, minlen, maxLength, dictMatches)) {
            val maxlen = minOf(BrotliStaticDictMatches.MAX_MATCH_LEN, maxLength)
            for (l in minlen..maxlen) {
                val dictId = dictMatches[l]
                if (dictId < BrotliStaticDictMatches.INVALID_MATCH) {
                    val distance = dictionaryDistance + (dictId ushr 5) + 1
                    if (distance <= params.dist.maxDistance) matches.setDictionary(m++, distance, l, dictId and 31)
                }
            }
        }
        return m - at
    }

    /** Re-root the tree at [ix] without collecting matches: `Store`. */
    fun store(data: ByteArray, mask: Int, ix: Long) {
        val maxBackward = (windowMask - BrotliConstants.WINDOW_GAP + 1).toLong()
        storeAndFindMatches(data, ix, mask, MAX_TREE_COMP_LENGTH, maxBackward, null, null, 0)
    }

    /** Store [ixStart] until [ixEnd], only every 8th position of a long range's head: `StoreRange`. */
    fun storeRange(data: ByteArray, mask: Int, ixStart: Long, ixEnd: Long) {
        var i = ixStart
        var j = ixStart
        if (ixStart + 63 <= ixEnd) i = ixEnd - 63
        if (ixStart + 512 <= i) {
            while (j < i) {
                store(data, mask, j)
                j += 8
            }
        }
        while (i < ixEnd) {
            store(data, mask, i)
            ++i
        }
    }

    /** Store the 127 positions before [position], which needed the new block: `StitchToPreviousBlock`. */
    fun stitchToPreviousBlock(numBytes: Int, position: Long, data: ByteArray, mask: Int) {
        if (numBytes >= HASH_TYPE_LENGTH - 1 && position >= MAX_TREE_COMP_LENGTH) {
            val iStart = position - MAX_TREE_COMP_LENGTH + 1
            val iEnd = minOf(position, iStart + numBytes)
            var i = iStart
            while (i < iEnd) {
                val maxBackward = windowMask - maxOf((BrotliConstants.WINDOW_GAP - 1).toLong(), position - i)
                storeAndFindMatches(data, i, mask, MAX_TREE_COMP_LENGTH, maxBackward, null, null, 0)
                ++i
            }
        }
    }

    /** H10's template parameters. */
    companion object {
        const val BUCKET_BITS = 17
        const val BUCKET_SIZE = 1 shl BUCKET_BITS
        const val MAX_TREE_SEARCH_DEPTH = 64
        const val MAX_TREE_COMP_LENGTH = 128
        const val HASH_TYPE_LENGTH = 4
        const val STORE_LOOKAHEAD = MAX_TREE_COMP_LENGTH
        /** `MAX_NUM_MATCHES_H10`. */
        const val MAX_NUM_MATCHES = 128
    }
}
