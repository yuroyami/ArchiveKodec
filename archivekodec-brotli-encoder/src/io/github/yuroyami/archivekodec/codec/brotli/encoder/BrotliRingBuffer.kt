/*
 * Ported from brotli 1.1.0 (c/enc: ringbuffer.h).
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

/**
 * The encoder's input window: ringbuffer.h's `RingBuffer`. [buffer] holds 2^windowBits bytes,
 * then a tail of 2^[tailBits] bytes mirroring the start (so reads near the end need no wrap),
 * then 7 bytes of slack for 8-byte hashing. Brotli's two leading copies of the last bytes are
 * left out: nothing on the compression path reads them.
 *
 * Brotli allocates the whole buffer on the second write. For windows over 2^24 (large-window
 * streams, up to 2 GiB) [buffer] instead grows with the input, the tail kept aside until the data
 * reaches it; every byte read is then the same as brotli's. A 2^31 buffer (window 30) does not
 * fit an array, so window 30 takes a little under 2 GiB of input.
 */
internal class BrotliRingBuffer(windowBits: Int, tailBits: Int) {
    private val size = 1L shl windowBits
    val mask = (size - 1).toInt()
    private val tailSize = 1 shl tailBits
    private val totalSize = size + tailSize
    private val growing = windowBits > BrotliConstants.MAX_WINDOW_BITS + 1
    var buffer = ByteArray(0)
        private set
    /** Bytes written so far (brotli's `pos_`, without its 31-bit wrap). */
    var pos = 0L
        private set
    /** Whether brotli would have allocated the whole buffer by now. */
    private var whole = false
    /** While [growing] and [buffer] stops short of the tail: the tail and the slack after it. */
    private var tail: ByteArray? = null

    /** Whether anything has been written: brotli's non-null `buffer_`. */
    val hasData: Boolean get() = buffer.isNotEmpty()

    /** Append [n] bytes of [bytes] from [offset]: `RingBufferWrite`. */
    fun write(bytes: ByteArray, offset: Int, n: Int) {
        if (pos == 0L && n < tailSize) {
            pos = n.toLong()
            buffer = ByteArray(n + SLACK)
            bytes.copyInto(buffer, 0, offset, offset + n)
            return
        }
        if (!whole) {
            whole = true
            if (growing) {
                tail = ByteArray(tailSize + SLACK).also { it[0] = 241.toByte() }
            } else {
                buffer = buffer.copyOf((totalSize + SLACK).toInt())
                buffer[size.toInt()] = 241.toByte()
            }
        }
        val maskedPos = (pos and mask.toLong()).toInt()
        if (tail != null) grow(maskedPos.toLong() + n + SLACK)
        val shadow = tail
        if (maskedPos < tailSize) {
            val k = minOf(n, tailSize - maskedPos)
            if (shadow != null) {
                bytes.copyInto(shadow, maskedPos, offset, offset + k)
            } else {
                bytes.copyInto(buffer, size.toInt() + maskedPos, offset, offset + k)
            }
        }
        if (maskedPos + n <= size) {
            bytes.copyInto(buffer, maskedPos, offset, offset + n)
        } else {
            bytes.copyInto(buffer, maskedPos, offset, offset + minOf(n.toLong(), totalSize - maskedPos).toInt())
            bytes.copyInto(buffer, 0, offset + (size - maskedPos).toInt(), offset + n)
        }
        pos += n
    }

    /**
     * Make [buffer] reach [end], doubling; once it would reach the tail, make it whole with the
     * tail in place.
     */
    private fun grow(end: Long) {
        if (end <= buffer.size) return
        if (end < size) {
            check(end <= MAX_ARRAY_SIZE) { "a brotli window of 2^30 takes less than 2 GiB of input here; use window 29 or less" }
            buffer = buffer.copyOf(minOf(maxOf(end, 2L * buffer.size), size - 1, MAX_ARRAY_SIZE).toInt())
            return
        }
        check(totalSize + SLACK <= MAX_ARRAY_SIZE) {
            "a brotli window of 2^30 takes less than 2 GiB of input here; use window 29 or less"
        }
        val whole = buffer.copyOf((totalSize + SLACK).toInt())
        tail!!.copyInto(whole, size.toInt())
        buffer = whole
        tail = null
    }

    /** Zero the 7 bytes after the written data while still on the first lap: part of `CopyInputToRingBuffer`. */
    fun clearSlackOnFirstLap() {
        if (pos <= mask) {
            val p = pos.toInt()
            buffer.fill(0, p, p + SLACK)
        }
    }

    /** `kSlackForEightByteHashingEverywhere`. */
    private companion object {
        const val SLACK = 7
    }
}

/** The largest array this encoder allocates: a little under 2^31 elements. */
internal const val MAX_ARRAY_SIZE: Long = Int.MAX_VALUE - 8L
