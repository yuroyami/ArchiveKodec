/*
 * Ported from brotli 1.1.0 (c/common: constants.h).
 *
 * Copyright 2016 Google Inc. All Rights Reserved.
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

/** Constants of brotli's format the encoder uses: constants.h. */
@InternalArchiveKodecApi
public object BrotliConstants {
    public const val NUM_LITERAL_SYMBOLS: Int = 256
    public const val NUM_COMMAND_SYMBOLS: Int = 704
    public const val NUM_BLOCK_LEN_SYMBOLS: Int = 26
    public const val MAX_NUMBER_OF_BLOCK_TYPES: Int = 256
    public const val MAX_BLOCK_TYPE_SYMBOLS: Int = MAX_NUMBER_OF_BLOCK_TYPES + 2
    public const val MAX_CONTEXT_MAP_SYMBOLS: Int = MAX_NUMBER_OF_BLOCK_TYPES + 16
    public const val REPEAT_PREVIOUS_CODE_LENGTH: Int = 16
    public const val REPEAT_ZERO_CODE_LENGTH: Int = 17
    public const val CODE_LENGTH_CODES: Int = 18
    public const val INITIAL_REPEATED_CODE_LENGTH: Int = 8
    public const val NUM_DISTANCE_SHORT_CODES: Int = 16
    public const val MAX_NPOSTFIX: Int = 3
    public const val MAX_NDIRECT: Int = 120
    public const val MAX_DISTANCE_BITS: Int = 24
    public const val LARGE_MAX_DISTANCE_BITS: Int = 62
    public const val MAX_DISTANCE: Int = 0x3FFFFFC
    public const val LITERAL_CONTEXT_BITS: Int = 6
    public const val DISTANCE_CONTEXT_BITS: Int = 2
    public const val WINDOW_GAP: Int = 16
    public const val MIN_WINDOW_BITS: Int = 10
    public const val MAX_WINDOW_BITS: Int = 24

    /** Context modes, as `ContextType`. */
    public const val CONTEXT_LSB6: Int = 0
    public const val CONTEXT_MSB6: Int = 1
    public const val CONTEXT_UTF8: Int = 2
    public const val CONTEXT_SIGNED: Int = 3

    /** Size of the distance alphabet: `BROTLI_DISTANCE_ALPHABET_SIZE`. */
    public fun distanceAlphabetSize(npostfix: Int, ndirect: Int, maxNBits: Int): Int =
        NUM_DISTANCE_SHORT_CODES + ndirect + (maxNBits shl (npostfix + 1))

    /** Largest backward distance of window [lgwin]: `BROTLI_MAX_BACKWARD_LIMIT`. */
    public fun maxBackwardLimit(lgwin: Int): Long = (1L shl lgwin) - WINDOW_GAP

    /** Offsets of the block-length prefix codes: `_kBrotliPrefixCodeRanges`. */
    public val BLOCK_LENGTH_OFFSET: IntArray = intArrayOf(
        1, 5, 9, 13, 17, 25, 33, 41, 49, 65, 81, 97, 113, 145, 177, 209, 241, 305, 369, 497,
        753, 1265, 2289, 4337, 8433, 16625,
    )

    /** Extra bits of the block-length prefix codes. */
    public val BLOCK_LENGTH_NBITS: IntArray = intArrayOf(
        2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24,
    )
}
