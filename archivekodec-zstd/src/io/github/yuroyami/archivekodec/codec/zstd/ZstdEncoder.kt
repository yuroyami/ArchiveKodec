/*
 * Ported from zstd 1.5.5 (lib/compress: zstd_compress.c).
 *
 * Copyright (c) Meta Platforms, Inc. and affiliates. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification, are
 * permitted provided that the following conditions are met:
 *  - Redistributions of source code must retain the above copyright notice, this list of
 *    conditions and the following disclaimer.
 *  - Redistributions in binary form must reproduce the above copyright notice, this list of
 *    conditions and the following disclaimer in the documentation and/or other materials
 *    provided with the distribution.
 *  - Neither the name Facebook, nor Meta, nor the names of its contributors may be used to
 *    endorse or promote products derived from this software without specific prior written
 *    permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS
 * OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF
 * MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE
 * COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
 * EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE
 * GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
 * NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
 * OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.checksum.XxHash64
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * The largest Window_Size a frame of this encoder requires without long-distance matching:
 * 8 MiB, the most RFC 8878 (section 3.1.1.1.2) asks every decoder to support. With
 * `ZstdOptions.longDistance` the window is up to 128 MiB, as `zstd --long`'s.
 */
@InternalArchiveKodecApi public const val ZSTD_WRITER_MAX_WINDOW: Int = 1 shl MAX_WINDOW_LOG

/**
 * Zstandard encoder: one frame with a content size and checksum, parsed by zstd's strategy for
 * the level and the input's size (`zstd -N` picks its parameters the same way), its blocks
 * Huffman- and FSE-coded with tables chosen per block. A frame whose input fits the level's
 * window is single-segment; a larger one declares the window, at most [ZSTD_WRITER_MAX_WINDOW]
 * (2^27 with long-distance matching, which [LongDistanceMatcher] adds as `zstd --long` does).
 */
internal object ZstdEncoder {
    fun compress(data: ByteArray, level: Int = ZstdOptions.DEFAULT_LEVEL, longDistance: Boolean = false): ByteArray {
        val params = ZstdParams.of(level, data.size.toLong(), longDistance)
        val out = ByteArrayBuilder(maxOf(64, data.size / 3))
        fun le(value: Long, n: Int) { for (i in 0 until n) out.append((value ushr (8 * i)).toByte()) }
        le(ZSTD_MAGIC.toLong(), 4)
        val size = data.size.toLong()
        val (flag, fieldSize) = when {
            size < 256 -> 0 to 1
            size < 65_536 + 256 -> 1 to 2
            else -> 2 to 4
        }
        val singleSegment = size <= 1L shl params.windowLog
        if (singleSegment) {
            out.append(((flag shl 6) or 0x20 or 0x04).toByte()) // single segment, content checksum
            le(if (flag == 1) size - 256 else size, fieldSize)
        } else {
            val wide = size >= 65_536 + 256
            out.append((((if (wide) 2 else 1) shl 6) or 0x04).toByte()) // content size, content checksum
            out.append(((params.windowLog - 10) shl 3).toByte())
            if (wide) le(size, 4) else le(size - 256, 2)
        }

        val parser = parser(data, params)
        val ldm = if (longDistance) LongDistanceMatcher(data, LdmParams(params.windowLog)) else null
        val optimal = parser as? OptimalParser
        val capacity = maxOf(1, minOf(data.size, MAX_BLOCK_SIZE))
        val writer = BlockWriter(!(params.strategy == Strategy.FAST && params.targetLength > 0), params.strategy, capacity)
        val store = SequenceStore(capacity)
        val entropy = EntropyState()
        val next = EntropyState()
        val savedReps = IntArray(3)
        var pos = 0
        do {
            val end = minOf(data.size, pos + MAX_BLOCK_SIZE)
            val last = if (end == data.size) 1 else 0
            val length = end - pos
            // zstd hashes every block of 7 bytes or more for long-distance matches, RLE ones too.
            if (ldm != null) {
                if (length >= 7) ldm.generateSequences(pos, end) else ldm.sequences.reset()
            }
            var rle = length > 1
            for (i in pos + 1 until end) if (data[i] != data[pos]) { rle = false; break }
            if (rle) {
                le(((length shl 3) or (1 shl 1) or last).toLong(), 3)
                out.append(data[pos])
                pos = end
                continue
            }
            store.reset()
            store.reps.copyInto(savedReps)
            if (ldm == null) {
                parser.parse(store, pos, end)
            } else {
                parser.limitBlockUpdate(pos)
                if (optimal != null) {
                    optimal.ldm = ldm.sequences
                    parser.parse(store, pos, end)
                } else {
                    ldmBlockCompress(ldm.sequences, parser, store, data, pos, end, params.minMatch)
                }
            }
            val block = writer.write(store, entropy, next)
            if (block.size < length - writer.minGain(length)) {
                le(((block.size shl 3) or (2 shl 1) or last).toLong(), 3)
                out.append(block)
                entropy.copyFrom(next)
            } else {
                // A raw block leaves the decoder's repeat offsets and tables as they were.
                savedReps.copyInto(store.reps)
                le(((length shl 3) or last).toLong(), 3)
                out.append(data, pos, length)
            }
            pos = end
        } while (pos < data.size)
        le(XxHash64.hash(data) and 0xFFFFFFFFL, 4)
        return out.takeByteArray()
    }

    private fun parser(data: ByteArray, params: ZstdParams): ZstdParser = when (params.strategy) {
        Strategy.FAST -> FastParser(data, params)
        Strategy.DFAST -> DoubleFastParser(data, params)
        Strategy.GREEDY -> LazyParser(data, params, HashChain(data, params), 0)
        Strategy.LAZY -> LazyParser(data, params, HashChain(data, params), 1)
        Strategy.LAZY2 -> LazyParser(data, params, HashChain(data, params), 2)
        Strategy.BTLAZY2 -> LazyParser(data, params, BinaryTree(data, params), 2)
        Strategy.BTOPT -> OptimalParser(data, params, ultra = false, ultra2 = false)
        Strategy.BTULTRA -> OptimalParser(data, params, ultra = true, ultra2 = false)
        else -> OptimalParser(data, params, ultra = true, ultra2 = true)
    }
}
