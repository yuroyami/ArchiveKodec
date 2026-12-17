/*
 * Ported from brotli 1.1.0 (c/enc: quality.h, params.h, encode.c).
 *
 * Copyright 2013, 2016, 2017 Google Inc. All Rights Reserved.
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

/** Hasher choice for a quality: `BrotliHasherParams`. Fields unused by a hasher type stay 0. */
internal class BrotliHasherParams(
    val type: Int,
    val bucketBits: Int = 0,
    val blockBits: Int = 0,
    val numLastDistancesToCheck: Int = 0,
)

/**
 * The encoder settings the compression path reads: `BrotliEncoderParams` after `SanitizeParams`,
 * `ComputeLgBlock` and `ChooseDistanceParams`, for the generic (non-font, no custom dictionary,
 * no large window) mode. [sizeHint] is the expected input size, 0 when unknown.
 */
internal class BrotliEncoderParams(quality: Int, lgwin: Int, val sizeHint: Long) {
    val quality: Int = quality.coerceIn(0, 11)
    val lgwin: Int = lgwin.coerceIn(BrotliConstants.MIN_WINDOW_BITS, BrotliConstants.MAX_WINDOW_BITS)
    val lgblock: Int = computeLgBlock()
    val dist = BrotliDistanceParams(0, 0)

    /** `ComputeLgBlock` with no requested block size. */
    private fun computeLgBlock(): Int = when {
        quality == FAST_ONE_PASS_QUALITY || quality == FAST_TWO_PASS_QUALITY -> lgwin
        quality < MIN_QUALITY_FOR_BLOCK_SPLIT -> 14
        quality >= 9 && lgwin > 16 -> minOf(18, lgwin)
        else -> 16
    }

    /** log2 of the ring buffer's main area: `ComputeRbBits`. */
    fun ringBufferBits(): Int = 1 + maxOf(lgwin, lgblock)

    /** Largest meta-block the stream builds: `MaxMetablockSize`. */
    fun maxMetablockSize(): Int = 1 shl minOf(ringBufferBits(), MAX_INPUT_BLOCK_BITS)

    /** Literals without a match before the search thins out: `LiteralSpreeLengthForSparseSearch`. */
    fun literalSpreeLengthForSparseSearch(): Int = if (quality < 9) 64 else 512

    /** The hasher for these settings: `ChooseHasher` (windows of at most 24 bits). */
    fun chooseHasher(): BrotliHasherParams = when {
        quality > 9 -> BrotliHasherParams(10)
        quality == 4 && sizeHint >= (1 shl 20) -> BrotliHasherParams(54)
        quality < 5 -> BrotliHasherParams(quality)
        lgwin <= 16 -> BrotliHasherParams(if (quality < 7) 40 else if (quality < 9) 41 else 42)
        sizeHint >= (1 shl 20) && lgwin >= 19 ->
            BrotliHasherParams(6, bucketBits = 15, blockBits = quality - 1, numLastDistancesToCheck = lastDistances())
        else -> BrotliHasherParams(
            5, bucketBits = if (quality < 7) 14 else 15, blockBits = quality - 1, numLastDistancesToCheck = lastDistances(),
        )
    }

    /** Distance-cache candidates the longest-match hashers try at this quality. */
    private fun lastDistances(): Int = if (quality < 7) 4 else if (quality < 9) 10 else 16

    /** quality.h's thresholds. */
    companion object {
        const val FAST_ONE_PASS_QUALITY = 0
        const val FAST_TWO_PASS_QUALITY = 1
        const val ZOPFLIFICATION_QUALITY = 10
        const val HQ_ZOPFLIFICATION_QUALITY = 11
        const val MAX_QUALITY_FOR_STATIC_ENTROPY_CODES = 2
        const val MIN_QUALITY_FOR_BLOCK_SPLIT = 4
        const val MIN_QUALITY_FOR_OPTIMIZE_HISTOGRAMS = 4
        const val MIN_QUALITY_FOR_EXTENSIVE_REFERENCE_SEARCH = 5
        const val MIN_QUALITY_FOR_CONTEXT_MODELING = 5
        const val MIN_QUALITY_FOR_HQ_CONTEXT_MODELING = 7
        const val MIN_QUALITY_FOR_HQ_BLOCK_SPLITTING = 10
        const val MAX_NUM_DELAYED_SYMBOLS = 0x2FFF
        const val MAX_INPUT_BLOCK_BITS = 24
    }
}
