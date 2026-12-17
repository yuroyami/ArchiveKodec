/*
 * Ported from brotli 1.1.0 (c/enc: command.h, prefix.h).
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

import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants
import io.github.yuroyami.archivekodec.codec.brotli.BrotliFastLog

/**
 * Distance parameters (NPOSTFIX, NDIRECT and the alphabet they imply): `BrotliDistanceParams`
 * as `BrotliInitDistanceParams` fills it, with the large-window extension when [largeWindow].
 */
internal class BrotliDistanceParams(
    val distancePostfixBits: Int, val numDirectDistanceCodes: Int, val largeWindow: Boolean = false,
) {
    private val limit = if (largeWindow) {
        BrotliConstants.distanceCodeLimit(BrotliConstants.MAX_ALLOWED_DISTANCE, distancePostfixBits, numDirectDistanceCodes)
    } else {
        0L
    }
    val alphabetSizeMax: Int = BrotliConstants.distanceAlphabetSize(
        distancePostfixBits, numDirectDistanceCodes,
        if (largeWindow) BrotliConstants.LARGE_MAX_DISTANCE_BITS else BrotliConstants.MAX_DISTANCE_BITS,
    )
    val alphabetSizeLimit: Int = if (largeWindow) (limit ushr 32).toInt() else alphabetSizeMax
    val maxDistance: Long = if (largeWindow) {
        limit and 0xFFFFFFFFL
    } else {
        numDirectDistanceCodes + (1L shl (BrotliConstants.MAX_DISTANCE_BITS + distancePostfixBits + 2)) -
            (1L shl (distancePostfixBits + 2))
    }
}

/** Insert-and-copy length codes and distance prefixes: command.h, command.c and prefix.h. */
internal object BrotliPrefix {
    val INS_BASE = intArrayOf(
        0, 1, 2, 3, 4, 5, 6, 8, 10, 14, 18, 26, 34, 50, 66, 98, 130, 194, 322, 578, 1090, 2114, 6210, 22594,
    )
    val INS_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24)
    val COPY_BASE = intArrayOf(
        2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 14, 18, 22, 30, 38, 54, 70, 102, 134, 198, 326, 582, 1094, 2118,
    )
    val COPY_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24)

    /** `GetInsertLengthCode`. */
    fun insertLengthCode(insertlen: Int): Int = when {
        insertlen < 6 -> insertlen
        insertlen < 130 -> {
            val nbits = BrotliFastLog.log2FloorNonZero(insertlen - 2) - 1
            (nbits shl 1) + ((insertlen - 2) ushr nbits) + 2
        }
        insertlen < 2114 -> BrotliFastLog.log2FloorNonZero(insertlen - 66) + 10
        insertlen < 6210 -> 21
        insertlen < 22594 -> 22
        else -> 23
    }

    /** `GetCopyLengthCode`. */
    fun copyLengthCode(copylen: Int): Int = when {
        copylen < 10 -> copylen - 2
        copylen < 134 -> {
            val nbits = BrotliFastLog.log2FloorNonZero(copylen - 6) - 1
            (nbits shl 1) + ((copylen - 6) ushr nbits) + 4
        }
        copylen < 2118 -> BrotliFastLog.log2FloorNonZero(copylen - 70) + 12
        else -> 23
    }

    /** The command symbol of an insert code and a copy code: `CombineLengthCodes`. */
    fun combineLengthCodes(inscode: Int, copycode: Int, useLastDistance: Boolean): Int {
        val bits64 = (copycode and 7) or ((inscode and 7) shl 3)
        return if (useLastDistance && inscode < 8 && copycode < 16) {
            if (copycode < 8) bits64 else bits64 or 64
        } else {
            var offset = 2 * ((copycode ushr 3) + 3 * (inscode ushr 3))
            offset = (offset shl 5) + 0x40 + ((0x520D40 ushr offset) and 0xC0)
            offset or bits64
        }
    }

    /** `GetLengthCode`. */
    fun lengthCode(insertlen: Int, copylen: Int, useLastDistance: Boolean): Int =
        combineLengthCodes(insertLengthCode(insertlen), copyLengthCode(copylen), useLastDistance)

    /**
     * Distance prefix code and extra bits of [distanceCode] (a short code, or the distance plus
     * 15): `PrefixEncodeCopyDistance`. Returns the 16-bit prefix (code in the low 10 bits, extra
     * bit count above) in the low 16 bits and the extra bits value above them.
     */
    fun encodeCopyDistance(distanceCode: Int, numDirectCodes: Int, postfixBits: Int): Long {
        if (distanceCode < BrotliConstants.NUM_DISTANCE_SHORT_CODES + numDirectCodes) return distanceCode.toLong()
        val dist = (1L shl (postfixBits + 2)) + (distanceCode - BrotliConstants.NUM_DISTANCE_SHORT_CODES - numDirectCodes)
        val bucket = BrotliFastLog.log2FloorNonZero(dist) - 1
        val postfixMask = (1L shl postfixBits) - 1
        val postfix = dist and postfixMask
        val prefix = (dist ushr bucket) and 1
        val offset = (2 + prefix) shl bucket
        val nbits = bucket - postfixBits
        val code = (nbits shl 10) or (BrotliConstants.NUM_DISTANCE_SHORT_CODES + numDirectCodes +
            (((2 * (nbits - 1) + prefix) shl postfixBits) + postfix).toInt())
        val extra = (dist - offset) ushr postfixBits
        return (code.toLong() and 0xFFFF) or (extra shl 16)
    }
}

/**
 * A growable array of commands, one field per array (`Command` of command.h): insert length,
 * copy length (low 25 bits) with the copy-code delta (high 7 bits), distance extra bits, the
 * command symbol and the distance prefix (code in the low 10 bits, extra bit count above).
 */
internal class BrotliCommands(capacity: Int) {
    var insertLen = IntArray(capacity)
        private set
    var copyLenField = IntArray(capacity)
        private set
    var distExtra = IntArray(capacity)
        private set
    var cmdPrefix = IntArray(capacity)
        private set
    var distPrefix = IntArray(capacity)
        private set
    var size = 0

    /** Make room for [n] commands, keeping the first [size]. */
    fun ensureCapacity(n: Int) {
        if (n <= insertLen.size) return
        val c = maxOf(n, insertLen.size * 2)
        insertLen = insertLen.copyOf(c)
        copyLenField = copyLenField.copyOf(c)
        distExtra = distExtra.copyOf(c)
        cmdPrefix = cmdPrefix.copyOf(c)
        distPrefix = distPrefix.copyOf(c)
    }

    /** Fill command [i]: `InitCommand`. */
    fun init(i: Int, dist: BrotliDistanceParams, insertlen: Int, copylen: Int, copylenCodeDelta: Int, distanceCode: Int) {
        val delta = copylenCodeDelta and 0xFF
        insertLen[i] = insertlen
        copyLenField[i] = copylen or (delta shl 25)
        val prefix = BrotliPrefix.encodeCopyDistance(distanceCode, dist.numDirectDistanceCodes, dist.distancePostfixBits)
        distPrefix[i] = (prefix and 0xFFFF).toInt()
        distExtra[i] = (prefix ushr 16).toInt()
        cmdPrefix[i] = BrotliPrefix.lengthCode(insertlen, copylen + copylenCodeDelta, (distPrefix[i] and 0x3FF) == 0)
    }

    /** Fill command [i] as an insert with no copy: `InitInsertCommand`. */
    fun initInsert(i: Int, insertlen: Int) {
        insertLen[i] = insertlen
        copyLenField[i] = 4 shl 25
        distExtra[i] = 0
        distPrefix[i] = BrotliConstants.NUM_DISTANCE_SHORT_CODES
        cmdPrefix[i] = BrotliPrefix.lengthCode(insertlen, 4, false)
    }

    /** Copy command [from] of [src] to slot [to]. */
    fun set(to: Int, src: BrotliCommands, from: Int) {
        insertLen[to] = src.insertLen[from]
        copyLenField[to] = src.copyLenField[from]
        distExtra[to] = src.distExtra[from]
        cmdPrefix[to] = src.cmdPrefix[from]
        distPrefix[to] = src.distPrefix[from]
    }

    /** `CommandCopyLen`. */
    fun copyLen(i: Int): Int = copyLenField[i] and 0x1FFFFFF

    /** The length the copy code is chosen by: `CommandCopyLenCode`. */
    fun copyLenCode(i: Int): Int {
        val modifier = copyLenField[i] ushr 25
        val delta = ((modifier or ((modifier and 0x40) shl 1)).toByte()).toInt()
        return (copyLenField[i] and 0x1FFFFFF) + delta
    }

    /** `CommandDistanceContext`. */
    fun distanceContext(i: Int): Int {
        val r = cmdPrefix[i] ushr 6
        val c = cmdPrefix[i] and 7
        return if ((r == 0 || r == 2 || r == 4 || r == 7) && c <= 2) c else 3
    }

    /** The distance code before prefix coding: `CommandRestoreDistanceCode`. */
    fun restoreDistanceCode(i: Int, dist: BrotliDistanceParams): Int {
        val dcode = distPrefix[i] and 0x3FF
        if (dcode < BrotliConstants.NUM_DISTANCE_SHORT_CODES + dist.numDirectDistanceCodes) return dcode
        val nbits = distPrefix[i] ushr 10
        val extra = distExtra[i]
        val postfixMask = (1 shl dist.distancePostfixBits) - 1
        val rel = dcode - dist.numDirectDistanceCodes - BrotliConstants.NUM_DISTANCE_SHORT_CODES
        val hcode = rel ushr dist.distancePostfixBits
        val lcode = rel and postfixMask
        val offset = ((2 + (hcode and 1)) shl nbits) - 4
        return ((offset + extra) shl dist.distancePostfixBits) + lcode +
            dist.numDirectDistanceCodes + BrotliConstants.NUM_DISTANCE_SHORT_CODES
    }
}
