/*
 * Ported from brotli 1.1.0 (c/enc: encode.c; c/tools: brotli.c).
 *
 * Copyright 2013, 2014 Google Inc. All Rights Reserved.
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

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCompressor
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * Brotli compression at qualities 2 to 11, as the reference tool (brotli 1.1.0) drives
 * [BrotliEncoderStream]: `compress` as on a file (the window shrunk to the input, 512 KiB reads,
 * the file size as the size hint), a [Session] as on a pipe (no size hint).
 */
internal object BrotliStreamCompressor {
    /**
     * Compress [data] at [quality] (2 to 11) with window [lgwin], or the tool's for the size when
     * null (up to 30 with [largeWindow]). [largeWindow] writes brotli's large-window stream from
     * quality 3, as `brotli --large_window`.
     */
    fun compress(data: ByteArray, quality: Int, lgwin: Int?, largeWindow: Boolean = false): ByteArray {
        require(quality in 2..11) { "brotli quality must be 2 to 11 here: $quality" }
        val large = largeWindow && quality > BrotliEncoderParams.MAX_QUALITY_FOR_STATIC_ENTROPY_CODES
        val window = lgwin ?: BrotliCompressor.windowBitsFor(
            data.size.toLong(), if (large) BrotliConstants.LARGE_MAX_WINDOW_BITS else BrotliConstants.MAX_WINDOW_BITS,
        )
        val out = ByteArrayBuilder(1 shl 16)
        val sizeHint = minOf(data.size.toLong(), 1L shl 30)
        val stream = BrotliEncoderStream(BrotliEncoderParams(quality, window, sizeHint, large)) { bytes, offset, length ->
            out.append(bytes, offset, length)
        }
        var pos = 0
        while (true) {
            val chunk = minOf(BrotliCompressor.FILE_BUFFER_SIZE, data.size - pos)
            val eof = chunk < BrotliCompressor.FILE_BUFFER_SIZE
            stream.compressStream(data, pos, chunk, if (eof) BrotliEncoderStream.FINISH else BrotliEncoderStream.PROCESS)
            pos += chunk
            if (eof) break
        }
        return out.takeByteArray()
    }

    /**
     * A streaming encoder at [quality] (2 to 11) with window [lgwin], as the tool compresses a
     * pipe: no size hint, the input through [BrotliEncoderStream] as it arrives. [flush] is
     * `BROTLI_OPERATION_FLUSH`: the pending meta-block is written and the stream padded to a byte.
     */
    class Session(sink: ByteSink, quality: Int, lgwin: Int, largeWindow: Boolean = false) : EncoderSession {
        private val stream = BrotliEncoderStream(BrotliEncoderParams(quality, lgwin, 0L, largeWindow), sink)
        private var finished = false

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            stream.compressStream(bytes, offset, length, BrotliEncoderStream.PROCESS)
        }

        override fun flush() {
            check(!finished) { "the session is finished" }
            stream.compressStream(EMPTY, 0, 0, BrotliEncoderStream.FLUSH)
        }

        override fun finish() {
            if (finished) return
            finished = true
            stream.compressStream(EMPTY, 0, 0, BrotliEncoderStream.FINISH)
        }

        private companion object {
            val EMPTY = ByteArray(0)
        }
    }
}
