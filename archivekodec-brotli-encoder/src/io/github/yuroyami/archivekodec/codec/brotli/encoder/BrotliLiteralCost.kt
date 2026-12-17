/*
 * Ported from brotli 1.1.0 (c/enc: literal_cost.c, utf8_util.c).
 *
 * Copyright 2013 Google Inc. All Rights Reserved.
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

import io.github.yuroyami.archivekodec.codec.brotli.BrotliFastLog

/**
 * Per-position literal costs from sliding-window histograms (literal_cost.c) and the UTF-8
 * share test they and the literal context choice rely on (utf8_util.c).
 */
internal object BrotliLiteralCost {
    /** `kMinUTF8Ratio`. */
    const val MIN_UTF8_RATIO = 0.75

    /** Byte [i] of [d] as unsigned. */
    private fun u(d: ByteArray, i: Int): Int = d[i].toInt() and 0xFF

    /**
     * Decode one UTF-8 sequence of at most [size] bytes at [at]: `BrotliParseAsUTF8`. Returns
     * the bytes read in the low 3 bits and whether it was valid UTF-8 (bit 3).
     */
    private fun parseAsUtf8(input: ByteArray, at: Int, size: Int): Int {
        val b0 = u(input, at)
        if ((b0 and 0x80) == 0) {
            if (b0 > 0) return 1 or 8
        }
        if (size > 1) {
            val b1 = u(input, at + 1)
            if ((b0 and 0xE0) == 0xC0 && (b1 and 0xC0) == 0x80) {
                val symbol = ((b0 and 0x1F) shl 6) or (b1 and 0x3F)
                if (symbol > 0x7F) return 2 or 8
            }
        }
        if (size > 2) {
            val b1 = u(input, at + 1)
            val b2 = u(input, at + 2)
            if ((b0 and 0xF0) == 0xE0 && (b1 and 0xC0) == 0x80 && (b2 and 0xC0) == 0x80) {
                val symbol = ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
                if (symbol > 0x7FF) return 3 or 8
            }
        }
        if (size > 3) {
            val b1 = u(input, at + 1)
            val b2 = u(input, at + 2)
            val b3 = u(input, at + 3)
            if ((b0 and 0xF8) == 0xF0 && (b1 and 0xC0) == 0x80 && (b2 and 0xC0) == 0x80 && (b3 and 0xC0) == 0x80) {
                val symbol = ((b0 and 0x07) shl 18) or ((b1 and 0x3F) shl 12) or ((b2 and 0x3F) shl 6) or (b3 and 0x3F)
                if (symbol > 0xFFFF && symbol <= 0x10FFFF) return 4 or 8
            }
        }
        return 1
    }

    /** Whether more than [minFraction] of the [length] bytes from [pos] are UTF-8: `BrotliIsMostlyUTF8`. */
    fun isMostlyUtf8(data: ByteArray, pos: Long, mask: Int, length: Long, minFraction: Double): Boolean {
        var sizeUtf8 = 0L
        var i = 0L
        while (i < length) {
            val r = parseAsUtf8(data, (pos + i).toInt() and mask, minOf(length - i, 8L).toInt())
            val bytesRead = r and 7
            i += bytesRead
            if ((r and 8) != 0) sizeUtf8 += bytesRead
        }
        return sizeUtf8.toDouble() > minFraction * length.toDouble()
    }

    /** Which byte of a UTF-8 sequence follows [last] and [c], capped at [clamp]: `UTF8Position`. */
    private fun utf8Position(last: Int, c: Int, clamp: Int): Int =
        if (c < 128) {
            0
        } else if (c >= 192) {
            minOf(1, clamp)
        } else if (last < 0xE0) {
            0
        } else {
            minOf(2, clamp)
        }

    /** How many UTF-8 byte positions to model: `DecideMultiByteStatsLevel`. */
    private fun decideMultiByteStatsLevel(pos: Long, len: Int, mask: Int, data: ByteArray): Int {
        val counts = IntArray(3)
        var maxUtf8 = 1
        var lastC = 0
        for (i in 0 until len) {
            val c = u(data, (pos + i).toInt() and mask)
            ++counts[utf8Position(lastC, c, 2)]
            lastC = c
        }
        if (counts[2] < 500) maxUtf8 = 1
        if (counts[1] + counts[2] < 25) maxUtf8 = 0
        return maxUtf8
    }

    /** The literal cost estimate with per-UTF-8-position histograms: `EstimateBitCostsForLiteralsUTF8`. */
    private fun estimateUtf8(pos: Long, len: Int, mask: Int, data: ByteArray, histogram: IntArray, cost: DoubleArray, at: Int) {
        val maxUtf8 = decideMultiByteStatsLevel(pos, len, mask, data)
        val windowHalf = 495
        val inWindow = minOf(windowHalf, len)
        val inWindowUtf8 = IntArray(3)
        histogram.fill(0, 0, 3 * 256)
        run {
            var lastC = 0
            var utf8Pos = 0
            for (i in 0 until inWindow) {
                val c = u(data, (pos + i).toInt() and mask)
                ++histogram[256 * utf8Pos + c]
                ++inWindowUtf8[utf8Pos]
                utf8Pos = utf8Position(lastC, c, maxUtf8)
                lastC = c
            }
        }
        for (i in 0 until len) {
            if (i >= windowHalf) {
                val c = if (i < windowHalf + 1) 0 else u(data, (pos + i - windowHalf - 1).toInt() and mask)
                val lastC = if (i < windowHalf + 2) 0 else u(data, (pos + i - windowHalf - 2).toInt() and mask)
                val utf8Pos2 = utf8Position(lastC, c, maxUtf8)
                --histogram[256 * utf8Pos2 + u(data, (pos + i - windowHalf).toInt() and mask)]
                --inWindowUtf8[utf8Pos2]
            }
            if (i + windowHalf < len) {
                val c = u(data, (pos + i + windowHalf - 1).toInt() and mask)
                val lastC = u(data, (pos + i + windowHalf - 2).toInt() and mask)
                val utf8Pos2 = utf8Position(lastC, c, maxUtf8)
                ++histogram[256 * utf8Pos2 + u(data, (pos + i + windowHalf).toInt() and mask)]
                ++inWindowUtf8[utf8Pos2]
            }
            val c = if (i < 1) 0 else u(data, (pos + i - 1).toInt() and mask)
            val lastC = if (i < 2) 0 else u(data, (pos + i - 2).toInt() and mask)
            val utf8Pos = utf8Position(lastC, c, maxUtf8)
            var histo = histogram[256 * utf8Pos + u(data, (pos + i).toInt() and mask)]
            if (histo == 0) histo = 1
            var litCost = BrotliFastLog.fastLog2(inWindowUtf8[utf8Pos]) - BrotliFastLog.fastLog2(histo)
            litCost += 0.02905
            if (litCost < 1.0) {
                litCost *= 0.5
                litCost += 0.5
            }
            if (i < 2000) litCost += 0.7 - ((2000 - i).toDouble() / 2000.0 * 0.35)
            cost[at + i] = BrotliFloat32.f32(litCost)
        }
    }

    /**
     * Estimated bits of each of the [len] literals from [pos], rounded to float, into [cost]
     * from [at]: `BrotliEstimateBitCostsForLiterals`. [histogram] holds 768 scratch counts.
     */
    fun estimateBitCostsForLiterals(pos: Long, len: Int, mask: Int, data: ByteArray, histogram: IntArray, cost: DoubleArray, at: Int) {
        if (isMostlyUtf8(data, pos, mask, len.toLong(), MIN_UTF8_RATIO)) {
            estimateUtf8(pos, len, mask, data, histogram, cost, at)
            return
        }
        val windowHalf = 2000
        var inWindow = minOf(windowHalf, len)
        histogram.fill(0, 0, 256)
        for (i in 0 until inWindow) ++histogram[u(data, (pos + i).toInt() and mask)]
        for (i in 0 until len) {
            if (i >= windowHalf) {
                --histogram[u(data, (pos + i - windowHalf).toInt() and mask)]
                --inWindow
            }
            if (i + windowHalf < len) {
                ++histogram[u(data, (pos + i + windowHalf).toInt() and mask)]
                ++inWindow
            }
            var histo = histogram[u(data, (pos + i).toInt() and mask)]
            if (histo == 0) histo = 1
            var litCost = BrotliFastLog.fastLog2(inWindow) - BrotliFastLog.fastLog2(histo)
            litCost += 0.029
            if (litCost < 1.0) {
                litCost *= 0.5
                litCost += 0.5
            }
            cost[at + i] = BrotliFloat32.f32(litCost)
        }
    }
}
