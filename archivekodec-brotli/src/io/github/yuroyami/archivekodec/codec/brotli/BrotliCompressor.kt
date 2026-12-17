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
package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * Brotli compression at qualities 0 and 1, following the reference encoder (brotli 1.1.0) as its
 * command-line tool drives it: `compress` as on a file (the window shrunk to the input, the input
 * fed in 512 KiB reads), a [Session] as on a pipe. Qualities 2 to 11 are in
 * `archivekodec-brotli-encoder`, which uses the window rule and read size here.
 */
@InternalArchiveKodecApi
public object BrotliCompressor {
    /** The tool's read size (`kFileBufferSize`). */
    public const val FILE_BUFFER_SIZE: Int = 1 shl 19

    /** The window of a session without a window option: `BROTLI_DEFAULT_WINDOW`. */
    public const val SESSION_WINDOW: Int = 22

    /** `BROTLI_OPERATION_PROCESS`. */
    public const val PROCESS: Int = 0

    /** `BROTLI_OPERATION_FLUSH`. */
    public const val FLUSH: Int = 1

    /** `BROTLI_OPERATION_FINISH`. */
    public const val FINISH: Int = 2

    /** Compress [data] at [quality] (0 or 1) with window [lgwin], or the tool's for the size when null. */
    public fun compress(data: ByteArray, quality: Int, lgwin: Int? = null): ByteArray {
        require(quality in 0..1) { "brotli quality must be 0 or 1 here: $quality" }
        val out = ByteArrayBuilder(1 shl 16)
        val stream = FastStream(quality, lgwin ?: windowBitsFor(data.size.toLong())) { bytes, offset, length ->
            out.append(bytes, offset, length)
        }
        var pos = 0
        while (true) {
            val chunk = minOf(FILE_BUFFER_SIZE, data.size - pos)
            val eof = chunk < FILE_BUFFER_SIZE
            stream.process(data, pos, chunk, if (eof) FINISH else PROCESS)
            pos += chunk
            if (eof) break
        }
        return out.takeByteArray()
    }

    /**
     * The window the tool picks for an input of [size] bytes: the smallest from 10 whose largest
     * distance covers it, at most 24.
     */
    public fun windowBitsFor(size: Long): Int = windowBitsFor(size, BrotliConstants.MAX_WINDOW_BITS)

    /** As [windowBitsFor], at most [maximum]: 30 for a large-window stream. */
    public fun windowBitsFor(size: Long, maximum: Int): Int {
        var lgwin = BrotliConstants.MIN_WINDOW_BITS
        while (BrotliConstants.maxBackwardLimit(lgwin) < size) {
            lgwin++
            if (lgwin == maximum) break
        }
        return lgwin
    }

    /**
     * A streaming encoder at [quality] (0 or 1) with window [lgwin], as the tool compresses a pipe:
     * the input in the tool's 512 KiB reads, each compressed as it fills. [flush] is
     * `BROTLI_OPERATION_FLUSH`: the buffered piece is compressed and the stream padded to a byte.
     */
    public class Session(sink: ByteSink, quality: Int, lgwin: Int) : EncoderSession {
        private val fast = FastStream(quality, lgwin, sink)
        private val pending = ByteArray(FILE_BUFFER_SIZE)
        private var pendingSize = 0
        private var finished = false

        init {
            require(quality in 0..1) { "brotli quality must be 0 or 1 here: $quality" }
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            while (at < end) {
                val n = minOf(end - at, FILE_BUFFER_SIZE - pendingSize)
                bytes.copyInto(pending, pendingSize, at, at + n)
                pendingSize += n
                at += n
                if (pendingSize == FILE_BUFFER_SIZE) {
                    fast.process(pending, 0, pendingSize, PROCESS)
                    pendingSize = 0
                }
            }
        }

        override fun flush() {
            check(!finished) { "the session is finished" }
            fast.process(pending, 0, pendingSize, FLUSH)
            pendingSize = 0
        }

        override fun finish() {
            if (finished) return
            finished = true
            fast.process(pending, 0, pendingSize, FINISH)
            pendingSize = 0
        }
    }

    /**
     * Qualities 0 and 1 as `BrotliEncoderCompressStreamFast` runs them: each call compresses its
     * input in blocks of up to 2^lgwin bytes, each block an independent fragment with a fresh
     * hash table, continuing the bit stream from the last partial byte.
     */
    private class FastStream(private val quality: Int, private val lgwin: Int, private val sink: ByteSink) {
        private var lastBytes: Int
        private var lastBytesBits: Int
        private val onePass = if (quality == 0) BrotliOnePassArena() else null
        private val twoPass = if (quality == 1) BrotliTwoPassArena() else null
        private var commandBuf = IntArray(0)
        private var literalBuf = ByteArray(0)
        private var table = IntArray(0)
        private var finished = false

        init {
            val header = BrotliTreeWriter.encodeWindowBits(maxOf(lgwin, 18))
            lastBytes = header ushr 8
            lastBytesBits = header and 0xFF
        }

        /** One `BrotliEncoderCompressStream` call with [availableIn] bytes at [offset] and operation [op]. */
        fun process(data: ByteArray, offset: Int, availableIn: Int, op: Int) {
            val blockSizeLimit = 1 shl lgwin
            var nextIn = offset
            var avail = availableIn
            if (quality == 1) {
                val bufSize = minOf(BrotliFragmentTwoPass.BLOCK_SIZE, minOf(avail, blockSizeLimit))
                if (commandBuf.size < bufSize) {
                    commandBuf = IntArray(bufSize)
                    literalBuf = ByteArray(bufSize)
                }
            }
            while (!finished && (avail != 0 || op != PROCESS)) {
                val blockSize = minOf(blockSizeLimit, avail)
                val isLast = avail == blockSize && op == FINISH
                val forceFlush = avail == blockSize && op == FLUSH
                if (forceFlush && blockSize == 0) {
                    injectBytePaddingBlock()
                    return
                }
                val w = BrotliBitWriter(2 * blockSize + 503)
                w.storage[0] = lastBytes.toByte()
                w.storage[1] = (lastBytes ushr 8).toByte()
                w.pos = lastBytesBits
                val tableSize = hashTableSize(blockSize)
                if (table.size < tableSize) table = IntArray(tableSize) else table.fill(0, 0, tableSize)
                if (quality == 0) {
                    BrotliFragmentOnePass.compress(onePass!!, data, nextIn, blockSize, isLast, table, tableSize, w)
                } else {
                    BrotliFragmentTwoPass.compress(twoPass!!, data, nextIn, blockSize, isLast, commandBuf, literalBuf, table, tableSize, w)
                }
                nextIn += blockSize
                avail -= blockSize
                sink.write(w.storage, 0, w.pos ushr 3)
                lastBytes = w.byteAt(w.pos ushr 3)
                lastBytesBits = w.pos and 7
                if (isLast) finished = true
                if (forceFlush) {
                    injectBytePaddingBlock()
                    return
                }
            }
        }

        /** Write the pending bits, then an empty metadata block that ends on a byte boundary: `InjectBytePaddingBlock`. */
        private fun injectBytePaddingBlock() {
            if (lastBytesBits == 0) return
            val seal = lastBytes or (0x6 shl lastBytesBits)
            val sealBits = lastBytesBits + 6
            sink.write(byteArrayOf(seal.toByte(), (seal ushr 8).toByte(), (seal ushr 16).toByte()), 0, (sealBits + 7) ushr 3)
            lastBytes = 0
            lastBytesBits = 0
        }

        /** `GetHashTable`'s size: a power of two from 256 up to 2^15 (quality 0, odd powers) or 2^17. */
        private fun hashTableSize(inputSize: Int): Int {
            val maxTableSize = if (quality == 0) 1 shl 15 else 1 shl 17
            var htsize = 256
            while (htsize < maxTableSize && htsize < inputSize) htsize = htsize shl 1
            if (quality == 0 && (htsize and 0xAAAAA) == 0) htsize = htsize shl 1
            return htsize
        }
    }
}
