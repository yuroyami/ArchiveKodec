/*
 * Ported from brotli 1.1.0 (c/common: platform.h; c/enc: find_match_length.h).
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
package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/** Little-endian loads and match lengths over byte arrays: platform.h's loads and find_match_length.h. */
@InternalArchiveKodecApi
public object BrotliBytes {
    /** `BrotliUnalignedRead32`, as an Int. */
    public fun load32(b: ByteArray, p: Int): Int =
        (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or
            ((b[p + 2].toInt() and 0xFF) shl 16) or ((b[p + 3].toInt() and 0xFF) shl 24)

    /** `BROTLI_UNALIGNED_LOAD64LE`. */
    public fun load64(b: ByteArray, p: Int): Long =
        (load32(b, p).toLong() and 0xFFFFFFFFL) or (load32(b, p + 4).toLong() shl 32)

    /** Length of the common prefix of [s1] and [s2], at most [limit]: `FindMatchLengthWithLimit`. */
    public fun findMatchLengthWithLimit(b: ByteArray, s1: Int, s2: Int, limit: Int): Int {
        var matched = 0
        while (matched + 4 <= limit && load32(b, s2 + matched) == load32(b, s1 + matched)) matched += 4
        while (matched < limit && b[s1 + matched] == b[s2 + matched]) ++matched
        return matched
    }
}
