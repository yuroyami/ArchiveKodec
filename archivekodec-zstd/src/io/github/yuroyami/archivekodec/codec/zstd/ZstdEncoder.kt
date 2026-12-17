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
    private val NO_CONTENT = ByteArray(0)

    /**
     * One frame of [data]. With a [dictionary], its content goes before the input, indexed as zstd
     * loads it, its tables and repeat offsets start the frame, and the frame names its ID.
     */
    fun compress(data: ByteArray, level: Int = ZstdOptions.DEFAULT_LEVEL, longDistance: Boolean = false, dictionary: ZstdDictionary? = null): ByteArray {
        val content = dictionary?.content ?: NO_CONTENT
        val base = content.size
        val size = data.size.toLong()
        val params = when {
            dictionary == null || longDistance -> ZstdParams.of(level, size, longDistance)
            else -> ZstdParams.ofDictionary(level, size, base, dictionary.size)
        }
        val out = ByteArrayBuilder(maxOf(64, data.size / 3))
        fun le(value: Long, n: Int) { for (i in 0 until n) out.append((value ushr (8 * i)).toByte()) }
        le(ZSTD_MAGIC.toLong(), 4)
        val (flag, fieldSize) = when {
            size < 256 -> 0 to 1
            size < 65_536 + 256 -> 1 to 2
            else -> 2 to 4
        }
        // The dictionary ID field: 1, 2 or 4 bytes, as small as the ID allows.
        val id = dictionary?.id ?: 0L
        val idFlag = if (id == 0L) 0 else if (id < 256) 1 else if (id < 65_536) 2 else 3
        val singleSegment = size <= 1L shl params.windowLog
        if (singleSegment) {
            out.append(((flag shl 6) or 0x20 or 0x04 or idFlag).toByte()) // single segment, content checksum
            le(id, intArrayOf(0, 1, 2, 4)[idFlag])
            le(if (flag == 1) size - 256 else size, fieldSize)
        } else {
            val wide = size >= 65_536 + 256
            out.append((((if (wide) 2 else 1) shl 6) or 0x04 or idFlag).toByte()) // content size, content checksum
            out.append(((params.windowLog - 10) shl 3).toByte())
            le(id, intArrayOf(0, 1, 2, 4)[idFlag])
            if (wide) le(size, 4) else le(size - 256, 2)
        }

        val input = if (base == 0) data else content + data
        val window = 1 shl params.windowLog
        val bounds = MatchBounds(window)
        val parser = parser(input, params, bounds)
        val ldm = if (longDistance) LongDistanceMatcher(input, LdmParams(params.windowLog)) else null
        val optimal = parser as? OptimalParser
        val capacity = maxOf(1, minOf(data.size, MAX_BLOCK_SIZE))
        val writer = BlockWriter(!(params.strategy == Strategy.FAST && params.targetLength > 0), params.strategy, capacity)
        val store = SequenceStore(capacity)
        val entropy = EntropyState()
        val next = EntropyState()
        if (base > 0) {
            // ZSTD_loadDictionaryContent: below btultra, at most 8 << max(hashLog, chainLog) bytes
            // of a large dictionary are indexed, its end.
            bounds.window = Int.MAX_VALUE // the dictionary indexes all of itself
            val indexed = if (params.strategy < Strategy.BTULTRA) 8L shl minOf(maxOf(params.hashLog, params.chainLog), 28) else Long.MAX_VALUE
            parser.loadDictionary(if (base > indexed) base - indexed.toInt() else 0, base)
            ldm?.fillHashTable(0, base)
            dictionary?.tables?.let { tables ->
                entropy.copyFrom(tables.entropy)
                tables.reps.copyInto(store.reps)
                optimal?.dictionaryTables = tables
            }
        }
        val savedReps = IntArray(3)
        var pos = base
        do {
            val end = minOf(input.size, pos + MAX_BLOCK_SIZE)
            val last = if (end == input.size) 1 else 0
            val length = end - pos
            if (base > 0) {
                // ZSTD_window_enforceMaxDist: the whole dictionary stays in reach until the frame
                // outgrows its window, and none of it after.
                if (end - base > window) {
                    bounds.window = window
                    bounds.floor = maxOf(bounds.floor, end - window)
                } else {
                    bounds.window = Int.MAX_VALUE
                }
            }
            // zstd hashes every block of 7 bytes or more for long-distance matches, RLE ones too.
            if (ldm != null) {
                if (length >= 7) ldm.generateSequences(pos, end) else ldm.sequences.reset()
            }
            var rle = length > 1
            for (i in pos + 1 until end) if (input[i] != input[pos]) { rle = false; break }
            if (rle) {
                le(((length shl 3) or (1 shl 1) or last).toLong(), 3)
                out.append(input[pos])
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
                    ldmBlockCompress(ldm.sequences, parser, store, input, pos, end, params.minMatch)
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
                out.append(input, pos, length)
            }
            pos = end
        } while (pos < input.size)
        le(XxHash64.hash(data) and 0xFFFFFFFFL, 4)
        return out.takeByteArray()
    }

    /**
     * ZDICT_countEStats: compress the first block of [sample] after the raw dictionary [content]
     * with [params], as one block with no frame, and when it compresses, add its literals and
     * sequence codes to the counts.
     */
    fun countStatistics(
        content: ByteArray, sample: ByteArray, params: ZstdParams,
        literals: IntArray, offsetCodes: IntArray, matchLengthCodes: IntArray, literalLengthCodes: IntArray,
    ) {
        val length = minOf(sample.size, MAX_BLOCK_SIZE, 1 shl params.windowLog)
        // ZSTD_buildSeqStore leaves blocks under 7 bytes uncompressed.
        if (length < 7) return
        val base = content.size
        val input = ByteArray(base + length)
        content.copyInto(input)
        sample.copyInto(input, base, 0, length)
        val bounds = MatchBounds(Int.MAX_VALUE)
        val parser = parser(input, params, bounds)
        if (base > 0) {
            val indexed = if (params.strategy < Strategy.BTULTRA) 8L shl minOf(maxOf(params.hashLog, params.chainLog), 28) else Long.MAX_VALUE
            parser.loadDictionary(if (base > indexed) base - indexed.toInt() else 0, base)
        }
        val store = SequenceStore(maxOf(1, length))
        parser.parse(store, base, input.size)
        val writer = BlockWriter(!(params.strategy == Strategy.FAST && params.targetLength > 0), params.strategy, maxOf(1, length))
        val block = writer.write(store, EntropyState(), EntropyState())
        if (block.size >= length - writer.minGain(length)) return
        for (i in 0 until store.literalCount) literals[store.literals[i].toInt() and 0xFF]++
        for (i in 0 until store.count) {
            offsetCodes[highBit(store.offsetValues[i])]++
            matchLengthCodes[mlCode(store.matchLengths[i])]++
            literalLengthCodes[llCode(store.literalLengths[i])]++
        }
    }

    private fun parser(data: ByteArray, params: ZstdParams, bounds: MatchBounds): ZstdParser = when (params.strategy) {
        Strategy.FAST -> FastParser(data, params, bounds)
        Strategy.DFAST -> DoubleFastParser(data, params, bounds)
        Strategy.GREEDY -> LazyParser(data, params, HashChain(data, params, bounds), 0, bounds)
        Strategy.LAZY -> LazyParser(data, params, HashChain(data, params, bounds), 1, bounds)
        Strategy.LAZY2 -> LazyParser(data, params, HashChain(data, params, bounds), 2, bounds)
        Strategy.BTLAZY2 -> LazyParser(data, params, BinaryTree(data, params, bounds), 2, bounds)
        Strategy.BTOPT -> OptimalParser(data, params, ultra = false, ultra2 = false, bounds)
        Strategy.BTULTRA -> OptimalParser(data, params, ultra = true, ultra2 = false, bounds)
        else -> OptimalParser(data, params, ultra = true, ultra2 = true, bounds)
    }
}
