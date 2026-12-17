/*
 * Ported from zstd 1.5.5 (lib/decompress: zstd_decompress.c; lib/compress: zstd_compress.c).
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

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.util.readI32Le
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

internal const val ZSTD_DICTIONARY_MAGIC = 0xEC30A437.toInt()

/**
 * A zstd dictionary (RFC 8878 section 5): either a formatted one, as `zstd --train` writes and
 * [train] makes, with its magic number, ID, entropy tables, three repeat offsets and content, or
 * raw content that frames may refer back to.
 *
 * Encode with it through `ZstdOptions { dictionary = it }`, at any level; decode with
 * `ZstdCodecs.decoder(it)`. Frames written with a formatted dictionary carry its [id], as
 * `zstd -D` writes them, and `zstd -D` reads ours.
 *
 * Instances are immutable.
 */
public class ZstdDictionary private constructor(
    private val bytes: ByteArray,
    /** The dictionary ID a frame names it by, 0 for raw content. */
    public val id: Long,
    contentStart: Int,
    internal val tables: DictionaryTables?,
) {
    /** The bytes frames may refer back to: all of a raw dictionary, the tail of a formatted one. */
    internal val content: ByteArray = if (contentStart == 0) bytes else bytes.copyOfRange(contentStart, bytes.size)

    /** The size of the whole dictionary, in bytes. */
    public val size: Int get() = bytes.size

    /** The size of the content frames may refer back to, in bytes. */
    public val contentSize: Int get() = content.size

    /** True for raw content, without the magic number, ID and entropy tables of a formatted dictionary. */
    public val isRawContent: Boolean get() = tables == null

    /** The dictionary as `zstd -D` reads it: a copy. */
    public fun toByteArray(): ByteArray = bytes.copyOf()

    /** Compare the bytes and how they are read. */
    override fun equals(other: Any?): Boolean =
        other is ZstdDictionary && isRawContent == other.isRawContent && bytes.contentEquals(other.bytes)

    /** Hash the bytes. */
    override fun hashCode(): Int = bytes.contentHashCode() * 31 + if (isRawContent) 1 else 0

    /** Describe the dictionary. */
    override fun toString(): String =
        if (isRawContent) "ZstdDictionary(raw, ${bytes.size} B)" else "ZstdDictionary(id=$id, ${bytes.size} B, content ${content.size} B)"

    /** Reading, wrapping and training dictionaries. */
    public companion object {
        /** `zstd --train`'s default capacity: 112,640 bytes (110 KiB). */
        public const val DEFAULT_CAPACITY: Int = 112_640

        /**
         * Read a dictionary as zstd does: a formatted dictionary when [bytes] start with its magic
         * number (0xEC30A437, little-endian), raw content otherwise. [bytes] are copied.
         *
         * @throws ArchiveFormatException for a formatted dictionary whose tables or repeat offsets are invalid.
         */
        @Throws(ArchiveException::class)
        @JvmStatic
        public fun of(bytes: ByteArray): ZstdDictionary {
            val copy = bytes.copyOf()
            if (copy.size < 8 || readI32Le(copy, 0) != ZSTD_DICTIONARY_MAGIC) return ZstdDictionary(copy, 0, 0, null)
            val id = readI32Le(copy, 4).toLong() and 0xFFFFFFFFL
            val (tables, contentStart) = DictionaryTables.read(copy)
            return ZstdDictionary(copy, id, contentStart, tables)
        }

        /** Raw [content], with no ID and no tables, even when it starts with the magic number. [content] is copied. */
        @JvmStatic
        public fun raw(content: ByteArray): ZstdDictionary = ZstdDictionary(content.copyOf(), 0, 0, null)

        /**
         * Train a dictionary of at most [capacity] bytes on [samples], as `zstd --train
         * --maxdict=capacity` does: zstd's FastCover (d = 8, f = 20, accel 1), trying 5 segment
         * sizes from 50 to 2000 on the first 75% of the samples and keeping the dictionary that
         * compresses the rest smallest at level 3, with entropy tables from the samples and an ID
         * derived from the content. Each sample should be one small record of the kind the
         * dictionary is for; zstd loads at most the first 128 KiB of each.
         *
         * @throws IllegalArgumentException with fewer than 7 samples (training needs 5, and 1 to
         *   test with), fewer than 8 bytes in the training samples, or a [capacity] below 256 or
         *   too small for the entropy tables the samples need.
         */
        @JvmStatic
        @JvmOverloads
        public fun train(samples: List<ByteArray>, capacity: Int = DEFAULT_CAPACITY): ZstdDictionary =
            of(ZstdTrainer.train(samples, capacity))
    }
}

/**
 * The entropy tables and repeat offsets of a formatted dictionary, for the decoder and, built on
 * first use, for the encoder (ZSTD_loadDEntropy, ZSTD_loadCEntropy).
 */
internal class DictionaryTables(
    val huffman: HuffmanTable,
    val of: FseCounts, val ml: FseCounts, val ll: FseCounts,
    val reps: IntArray,
) {
    val ofTable: FseTable = FseTable.build(of.counts, of.accuracyLog)
    val mlTable: FseTable = FseTable.build(ml.counts, ml.accuracyLog)
    val llTable: FseTable = FseTable.build(ll.counts, ll.accuracyLog)

    /** The encoder's view: the Huffman code and the three FSE tables as reusable "last" tables. */
    val entropy: EntropyState by lazy {
        EntropyState().also {
            it.huffman = HuffmanCode.fromLengths(huffman.codeLengths, huffman.maxBits)
            it.of = FseChoice(of.counts, of.accuracyLog, FseEncoder(of.counts, of.accuracyLog))
            it.ml = FseChoice(ml.counts, ml.accuracyLog, FseEncoder(ml.counts, ml.accuracyLog))
            it.ll = FseChoice(ll.counts, ll.accuracyLog, FseEncoder(ll.counts, ll.accuracyLog))
        }
    }

    companion object {
        /** Read the tables after the magic number and ID of [bytes]; returns them and where the content starts. */
        fun read(bytes: ByteArray): Pair<DictionaryTables, Int> {
            var p = 8
            val end = bytes.size
            try {
                val (huffman, huffmanBytes) = HuffmanTable.read(bytes, p, end)
                p += huffmanBytes
                val of = FseTable.readCounts(bytes, p, end, 31, 8).also { p += it.used }
                val ml = FseTable.readCounts(bytes, p, end, 52, 9).also { p += it.used }
                val ll = FseTable.readCounts(bytes, p, end, 35, 9).also { p += it.used }
                if (end - p < 12) throw ArchiveFormatException("zstd: dictionary is truncated before its repeat offsets", p.toLong())
                val reps = IntArray(3) { readI32Le(bytes, p + 4 * it) }
                p += 12
                val contentSize = end - p
                for (rep in reps) {
                    if (rep == 0 || (rep.toLong() and 0xFFFFFFFFL) > contentSize) {
                        throw ArchiveFormatException("zstd: dictionary repeat offset ${rep.toLong() and 0xFFFFFFFFL} is outside its $contentSize B of content", p.toLong())
                    }
                }
                // FseTable.build checks that each distribution fills its table.
                return DictionaryTables(huffman, of, ml, ll, reps) to p
            } catch (e: ArchiveFormatException) {
                val message = e.message ?: "zstd: invalid dictionary"
                throw ArchiveFormatException(if (message.startsWith("zstd: dictionary")) message else "zstd: dictionary: ${message.removePrefix("zstd: ")}", e.offset)
            }
        }
    }
}
