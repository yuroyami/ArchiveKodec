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

/**
 * The encoder's input window: ringbuffer.h's `RingBuffer`. [buffer] holds 2^[windowBits] bytes,
 * then a tail of 2^[tailBits] bytes mirroring the start (so reads near the end need no wrap),
 * then 7 bytes of slack for 8-byte hashing. Brotli's two leading copies of the last bytes are
 * left out: nothing on the compression path reads them.
 */
internal class BrotliRingBuffer(windowBits: Int, tailBits: Int) {
    val size = 1 shl windowBits
    val mask = size - 1
    private val tailSize = 1 shl tailBits
    private val totalSize = size + tailSize
    var buffer = ByteArray(0)
        private set
    /** Bytes written so far (brotli's `pos_`, without its 31-bit wrap). */
    var pos = 0L
        private set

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
        if (buffer.size < totalSize + SLACK) {
            buffer = buffer.copyOf(totalSize + SLACK)
            buffer[size] = 241.toByte()
        }
        val maskedPos = (pos and mask.toLong()).toInt()
        if (maskedPos < tailSize) {
            val p = size + maskedPos
            bytes.copyInto(buffer, p, offset, offset + minOf(n, tailSize - maskedPos))
        }
        if (maskedPos + n <= size) {
            bytes.copyInto(buffer, maskedPos, offset, offset + n)
        } else {
            bytes.copyInto(buffer, maskedPos, offset, offset + minOf(n, totalSize - maskedPos))
            bytes.copyInto(buffer, 0, offset + (size - maskedPos), offset + n)
        }
        pos += n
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
