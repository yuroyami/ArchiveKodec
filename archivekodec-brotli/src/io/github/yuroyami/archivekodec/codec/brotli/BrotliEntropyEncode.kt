/*
 * Ported from brotli 1.1.0 (c/enc: entropy_encode.c).
 *
 * Copyright 2010 Google Inc. All Rights Reserved.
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
package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * A pool of Huffman tree nodes (`HuffmanTree` of entropy_encode.h): a 32-bit unsigned count, the
 * left child (or -1 for a leaf) and the right child or, for a leaf, the symbol.
 */
@InternalArchiveKodecApi
public class HuffmanTreePool(size: Int) {
    public val count: LongArray = LongArray(size)
    public val left: IntArray = IntArray(size)
    public val rightOrValue: IntArray = IntArray(size)

    /** `InitHuffmanTree`. */
    public fun init(i: Int, c: Long, l: Int, r: Int) {
        count[i] = c
        left[i] = l
        rightOrValue[i] = r
    }

    /** Copy node [from] over node [to]. */
    public fun copy(to: Int, from: Int) {
        count[to] = count[from]
        left[to] = left[from]
        rightOrValue[to] = rightOrValue[from]
    }
}

/**
 * Huffman code construction and serialization helpers of brotli's entropy_encode.c: the
 * length-limited tree builder, run-length tuning of counts, the code-length run coder and the
 * canonical code assignment.
 */
@InternalArchiveKodecApi
public object BrotliEntropyEncode {
    private const val UINT32_MAX = 0xFFFFFFFFL
    private val SHELL_GAPS = intArrayOf(132, 57, 23, 10, 4, 1)

    /** Assign depths from the tree rooted at [p0]; false when one exceeds [maxDepth]: `BrotliSetDepth`. */
    public fun setDepth(p0: Int, pool: HuffmanTreePool, depth: ByteArray, depthOffset: Int, maxDepth: Int): Boolean {
        val stack = IntArray(16)
        var level = 0
        var p = p0
        stack[0] = -1
        while (true) {
            if (pool.left[p] >= 0) {
                level++
                if (level > maxDepth) return false
                stack[level] = pool.rightOrValue[p]
                p = pool.left[p]
                continue
            } else {
                depth[depthOffset + pool.rightOrValue[p]] = level.toByte()
            }
            while (level >= 0 && stack[level] == -1) level--
            if (level < 0) return true
            p = stack[level]
            stack[level] = -1
        }
    }

    /** Count ascending, then symbol descending: the comparator of `BrotliCreateHuffmanTree`. */
    private fun lessByCountThenValue(pool: HuffmanTreePool, aCount: Long, aValue: Int, j: Int): Boolean =
        if (aCount != pool.count[j]) aCount < pool.count[j] else aValue > pool.rightOrValue[j]

    /** Count ascending only: the comparator of `BrotliBuildAndStoreHuffmanTreeFast`. */
    private fun lessByCount(pool: HuffmanTreePool, aCount: Long, j: Int): Boolean =
        aCount < pool.count[j]

    /** Sort the first [n] nodes: `SortHuffmanTreeItems` (insertion sort below 13, else Shell sort). */
    public fun sortItems(pool: HuffmanTreePool, n: Int, byValueToo: Boolean) {
        val c = pool.count
        val l = pool.left
        val r = pool.rightOrValue
        if (n < 13) {
            for (i in 1 until n) {
                val tc = c[i]; val tl = l[i]; val tr = r[i]
                var k = i
                var j = i - 1
                while (if (byValueToo) lessByCountThenValue(pool, tc, tr, j) else lessByCount(pool, tc, j)) {
                    c[k] = c[j]; l[k] = l[j]; r[k] = r[j]
                    k = j
                    if (j-- == 0) break
                }
                c[k] = tc; l[k] = tl; r[k] = tr
            }
        } else {
            var g = if (n < 57) 2 else 0
            while (g < 6) {
                val gap = SHELL_GAPS[g]
                for (i in gap until n) {
                    var j = i
                    val tc = c[i]; val tl = l[i]; val tr = r[i]
                    while (j >= gap && (if (byValueToo) lessByCountThenValue(pool, tc, tr, j - gap) else lessByCount(pool, tc, j - gap))) {
                        c[j] = c[j - gap]; l[j] = l[j - gap]; r[j] = r[j - gap]
                        j -= gap
                    }
                    c[j] = tc; l[j] = tl; r[j] = tr
                }
                g++
            }
        }
    }

    /**
     * Huffman code depths of [data] (counts of [length] symbols from [dataOffset]) limited to
     * [treeLimit] bits, raising the smallest counts until it fits: `BrotliCreateHuffmanTree`.
     */
    public fun createHuffmanTree(
        data: IntArray, dataOffset: Int, length: Int, treeLimit: Int,
        tree: HuffmanTreePool, depth: ByteArray, depthOffset: Int,
    ) {
        var countLimit = 1L
        while (true) {
            var n = 0
            var i = length
            while (i != 0) {
                --i
                val d = data[dataOffset + i].toLong() and UINT32_MAX
                if (d != 0L) {
                    tree.init(n++, maxOf(d, countLimit), -1, i)
                }
            }
            if (n == 1) {
                depth[depthOffset + tree.rightOrValue[0]] = 1
                break
            }
            sortItems(tree, n, byValueToo = true)
            tree.init(n, UINT32_MAX, -1, -1)
            tree.init(n + 1, UINT32_MAX, -1, -1)
            i = 0
            var j = n + 1
            var k = n - 1
            while (k != 0) {
                val left: Int
                val right: Int
                if (tree.count[i] <= tree.count[j]) { left = i; ++i } else { left = j; ++j }
                if (tree.count[i] <= tree.count[j]) { right = i; ++i } else { right = j; ++j }
                val jEnd = 2 * n - k
                tree.count[jEnd] = (tree.count[left] + tree.count[right]) and UINT32_MAX
                tree.left[jEnd] = left
                tree.rightOrValue[jEnd] = right
                tree.init(jEnd + 1, UINT32_MAX, -1, -1)
                --k
            }
            if (setDepth(2 * n - 1, tree, depth, depthOffset, treeLimit)) break
            countLimit = (countLimit * 2) and UINT32_MAX
        }
    }

    /** The fast tree builder's loop (depth 14), shared with [BrotliBitStream]: one try at [countLimit]. */
    public fun createHuffmanTreeFast(
        histogram: IntArray, length: Int, countLimit: Long, tree: HuffmanTreePool, depth: ByteArray,
    ): Boolean {
        var node = 0
        var l = length
        while (l != 0) {
            --l
            val h = histogram[l].toLong() and UINT32_MAX
            if (h != 0L) {
                tree.init(node, if (h >= countLimit) h else countLimit, -1, l)
                ++node
            }
        }
        val n = node
        var i = 0
        var j = n + 1
        sortItems(tree, n, byValueToo = false)
        tree.init(node++, UINT32_MAX, -1, -1)
        tree.init(node++, UINT32_MAX, -1, -1)
        var k = n - 1
        while (k > 0) {
            val left: Int
            val right: Int
            if (tree.count[i] <= tree.count[j]) { left = i; ++i } else { left = j; ++j }
            if (tree.count[i] <= tree.count[j]) { right = i; ++i } else { right = j; ++j }
            tree.count[node - 1] = (tree.count[left] + tree.count[right]) and UINT32_MAX
            tree.left[node - 1] = left
            tree.rightOrValue[node - 1] = right
            tree.init(node++, UINT32_MAX, -1, -1)
            --k
        }
        return setDepth(2 * n - 1, tree, depth, 0, 14)
    }

    /** Reverse v[start, endExclusive): entropy_encode.c's `Reverse`. */
    private fun reverse(v: ByteArray, start: Int, endExclusive: Int) {
        var s = start
        var e = endExclusive - 1
        while (s < e) {
            val t = v[s]; v[s] = v[e]; v[e] = t
            ++s; --e
        }
    }

    /** `BrotliWriteHuffmanTreeRepetitions`; [size] holds the running tree size. */
    private fun writeRepetitions(
        previousValue: Int, value: Int, repetitionsIn: Int, size: IntArray, tree: ByteArray, extra: ByteArray,
    ) {
        var repetitions = repetitionsIn
        if (previousValue != value) {
            tree[size[0]] = value.toByte(); extra[size[0]] = 0; ++size[0]
            --repetitions
        }
        if (repetitions == 7) {
            tree[size[0]] = value.toByte(); extra[size[0]] = 0; ++size[0]
            --repetitions
        }
        if (repetitions < 3) {
            for (i in 0 until repetitions) {
                tree[size[0]] = value.toByte(); extra[size[0]] = 0; ++size[0]
            }
        } else {
            val start = size[0]
            repetitions -= 3
            while (true) {
                tree[size[0]] = BrotliConstants.REPEAT_PREVIOUS_CODE_LENGTH.toByte()
                extra[size[0]] = (repetitions and 3).toByte()
                ++size[0]
                repetitions = repetitions ushr 2
                if (repetitions == 0) break
                --repetitions
            }
            reverse(tree, start, size[0])
            reverse(extra, start, size[0])
        }
    }

    /** `BrotliWriteHuffmanTreeRepetitionsZeros`. */
    private fun writeRepetitionsZeros(repetitionsIn: Int, size: IntArray, tree: ByteArray, extra: ByteArray) {
        var repetitions = repetitionsIn
        if (repetitions == 11) {
            tree[size[0]] = 0; extra[size[0]] = 0; ++size[0]
            --repetitions
        }
        if (repetitions < 3) {
            for (i in 0 until repetitions) {
                tree[size[0]] = 0; extra[size[0]] = 0; ++size[0]
            }
        } else {
            val start = size[0]
            repetitions -= 3
            while (true) {
                tree[size[0]] = BrotliConstants.REPEAT_ZERO_CODE_LENGTH.toByte()
                extra[size[0]] = (repetitions and 7).toByte()
                ++size[0]
                repetitions = repetitions ushr 3
                if (repetitions == 0) break
                --repetitions
            }
            reverse(tree, start, size[0])
            reverse(extra, start, size[0])
        }
    }

    /**
     * Smooth [counts] (the first [lengthIn]) so the code lengths form longer runs:
     * `BrotliOptimizeHuffmanCountsForRle`. Counts are unsigned 32-bit values in Ints.
     */
    public fun optimizeHuffmanCountsForRle(lengthIn: Int, counts: IntArray, countsOffset: Int, goodForRle: ByteArray) {
        var length = lengthIn
        val streakLimit = 1240L
        var nonzeroCount = 0
        for (i in 0 until length) if (counts[countsOffset + i] != 0) ++nonzeroCount
        if (nonzeroCount < 16) return
        while (length != 0 && counts[countsOffset + length - 1] == 0) --length
        if (length == 0) return
        /** Count [i] as the unsigned value C reads. */
        fun c(i: Int): Long = counts[countsOffset + i].toLong() and UINT32_MAX
        run {
            var nonzeros = 0
            var smallestNonzero = 1L shl 30
            for (i in 0 until length) {
                if (c(i) != 0L) {
                    ++nonzeros
                    if (smallestNonzero > c(i)) smallestNonzero = c(i)
                }
            }
            if (nonzeros < 5) return
            if (smallestNonzero < 4) {
                val zeros = length - nonzeros
                if (zeros < 6) {
                    for (i in 1 until length - 1) {
                        if (c(i - 1) != 0L && c(i) == 0L && c(i + 1) != 0L) counts[countsOffset + i] = 1
                    }
                }
            }
            if (nonzeros < 28) return
        }
        goodForRle.fill(0, 0, length)
        run {
            var symbol = c(0)
            var step = 0
            for (i in 0..length) {
                if (i == length || c(i) != symbol) {
                    if ((symbol == 0L && step >= 5) || (symbol != 0L && step >= 7)) {
                        for (k in 0 until step) goodForRle[i - k - 1] = 1
                    }
                    step = 1
                    if (i != length) symbol = c(i)
                } else {
                    ++step
                }
            }
        }
        var stride = 0L
        var limit = (((256 * (c(0) + c(1) + c(2))) and UINT32_MAX) / 3 + 420) and UINT32_MAX
        var sum = 0L
        for (i in 0..length) {
            val test = i == length || goodForRle[i].toInt() != 0 || (i != 0 && goodForRle[i - 1].toInt() != 0) ||
                outsideStreak(((256 * c(i)) and UINT32_MAX) - limit + streakLimit, 2 * streakLimit)
            if (test) {
                if (stride >= 4 || (stride >= 3 && sum == 0L)) {
                    var count = (sum + stride / 2) / stride
                    if (count == 0L) count = 1
                    if (sum == 0L) count = 0
                    for (k in 0 until stride.toInt()) counts[countsOffset + i - k - 1] = count.toInt()
                }
                stride = 0
                sum = 0
                limit = if (i < length - 2) {
                    (((256 * (c(i) + c(i + 1) + c(i + 2))) and UINT32_MAX) / 3 + 420) and UINT32_MAX
                } else if (i < length) {
                    (256 * c(i)) and UINT32_MAX
                } else {
                    0
                }
            }
            ++stride
            if (i != length) {
                sum += c(i)
                if (stride >= 4) limit = (256 * sum + stride / 2) / stride
                if (stride == 4L) limit += 120
            }
        }
    }

    /** `v >= bound` with v read as an unsigned 64-bit value, as C's size_t arithmetic compares. */
    private fun outsideStreak(v: Long, bound: Long): Boolean = v < 0 || v >= bound

    /** Whether runs of zero and non-zero depths are worth run-length coding: `DecideOverRleUse`. */
    private fun decideOverRleUse(depth: ByteArray, depthOffset: Int, length: Int, out: BooleanArray) {
        var totalRepsZero = 0
        var totalRepsNonZero = 0
        var countRepsZero = 1
        var countRepsNonZero = 1
        var i = 0
        while (i < length) {
            val value = depth[depthOffset + i]
            var reps = 1
            var k = i + 1
            while (k < length && depth[depthOffset + k] == value) { ++reps; ++k }
            if (reps >= 3 && value.toInt() == 0) { totalRepsZero += reps; ++countRepsZero }
            if (reps >= 4 && value.toInt() != 0) { totalRepsNonZero += reps; ++countRepsNonZero }
            i += reps
        }
        out[0] = totalRepsNonZero > countRepsNonZero * 2
        out[1] = totalRepsZero > countRepsZero * 2
    }

    /**
     * The code-length sequence of [depth] (the first [length]) with repeat codes 16 and 17, into
     * [tree] and [extraBitsData]; returns its size: `BrotliWriteHuffmanTree`.
     */
    public fun writeHuffmanTree(depth: ByteArray, depthOffset: Int, length: Int, tree: ByteArray, extraBitsData: ByteArray): Int {
        var previousValue = BrotliConstants.INITIAL_REPEATED_CODE_LENGTH
        val size = IntArray(1)
        var newLength = length
        for (i in 0 until length) {
            if (depth[depthOffset + length - i - 1].toInt() == 0) --newLength else break
        }
        val rle = BooleanArray(2)
        if (length > 50) decideOverRleUse(depth, depthOffset, newLength, rle)
        val useRleForNonZero = rle[0]
        val useRleForZero = rle[1]
        var i = 0
        while (i < newLength) {
            val value = depth[depthOffset + i].toInt()
            var reps = 1
            if ((value != 0 && useRleForNonZero) || (value == 0 && useRleForZero)) {
                var k = i + 1
                while (k < newLength && depth[depthOffset + k].toInt() == value) { ++reps; ++k }
            }
            if (value == 0) {
                writeRepetitionsZeros(reps, size, tree, extraBitsData)
            } else {
                writeRepetitions(previousValue, value, reps, size, tree, extraBitsData)
                previousValue = value
            }
            i += reps
        }
        return size[0]
    }

    private val REVERSE_LUT = intArrayOf(0x0, 0x8, 0x4, 0xC, 0x2, 0xA, 0x6, 0xE, 0x1, 0x9, 0x5, 0xD, 0x3, 0xB, 0x7, 0xF)

    /** The low [numBits] of [bitsIn] reversed: `BrotliReverseBits`. */
    private fun reverseBits(numBits: Int, bitsIn: Int): Int {
        var bits = bitsIn
        var retval = REVERSE_LUT[bits and 0xF]
        var i = 4
        while (i < numBits) {
            retval = retval shl 4
            bits = (bits and 0xFFFF) ushr 4
            retval = retval or REVERSE_LUT[bits and 0xF]
            i += 4
        }
        retval = retval ushr ((0 - numBits) and 3)
        return retval and 0xFFFF
    }

    /** Canonical codes, bit-reversed for LSB-first writing, of the depths: `BrotliConvertBitDepthsToSymbols`. */
    public fun convertBitDepthsToSymbols(depth: ByteArray, depthOffset: Int, len: Int, bits: IntArray, bitsOffset: Int) {
        val blCount = IntArray(16)
        val nextCode = IntArray(16)
        for (i in 0 until len) ++blCount[depth[depthOffset + i].toInt()]
        blCount[0] = 0
        var code = 0
        for (i in 1 until 16) {
            code = (code + blCount[i - 1]) shl 1
            nextCode[i] = code and 0xFFFF
        }
        for (i in 0 until len) {
            val d = depth[depthOffset + i].toInt()
            if (d != 0) {
                bits[bitsOffset + i] = reverseBits(d, nextCode[d])
                nextCode[d] = (nextCode[d] + 1) and 0xFFFF
            }
        }
    }
}
