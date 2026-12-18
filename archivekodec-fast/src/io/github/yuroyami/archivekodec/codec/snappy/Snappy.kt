package io.github.yuroyami.archivekodec.codec.snappy

import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.byteArrayCapacity
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.readUIntLe

/**
 * Snappy raw block format (Google): a byte-oriented LZ77 with no entropy stage.
 * [decompress] and [compress] handle raw blocks. [frameDecompress] and
 * [frameCompress] handle the optional Snappy framed format with chunk checksums.
 * [compress] finds repeated four-byte sequences with a bounded hash table, extends
 * matches greedily and emits the smallest applicable copy-tag form. Incompressible
 * input is stored in literal runs with a small framing overhead.
 */
public object Snappy {

    /**
     * Decompress a Snappy block, validating its complete structure before output allocation.
     *
     * @throws ArchiveFormatException for a malformed preamble, invalid tags or inconsistent output size.
     * @throws DecompressionBombException if declared output exceeds [limits] or the maximum ByteArray size.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun decompress(src: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray =
        decompressBlock(src, 0, src.size) { length ->
            limits.checkOutputSize(length)
            limits.checkRatio(src.size.toLong(), length)
        }

    /** Decode one bounded raw block, checking its declared output before allocation. */
    internal fun decompressBlock(src: ByteArray, start: Int, end: Int, checkSize: (Long) -> Unit): ByteArray {
        var p = start
        var length = 0L
        var terminated = false
        for (i in 0 until 5) {
            if (p == end) throw ArchiveFormatException("snappy: truncated length preamble", p.toLong())
            val b = src[p++].toInt() and 0xFF
            if (i == 4 && b > 0x0F) throw ArchiveFormatException("snappy: length preamble exceeds u32", (p - 1).toLong())
            length = length or ((b and 0x7F).toLong() shl (7 * i))
            if (b < 0x80) { terminated = true; break }
        }
        if (!terminated) throw ArchiveFormatException("snappy: unterminated length preamble", p.toLong())
        checkSize(length)
        if (length > Int.MAX_VALUE) {
            throw DecompressionBombException("snappy: declared output $length exceeds ByteArray maximum ${Int.MAX_VALUE}")
        }
        val size = length.toInt()
        // No tag expands its bytes more than 64 / 3 times (a 3-byte copy of 64), so a larger
        // declaration cannot be met: scan without writing, which reports where it falls
        // short, before allocating anything for it.
        if (size.toLong() * 3 > (end - p).toLong() * 64) decode(src, p, end, size, null)
        val out = ByteArray(size)
        decode(src, p, end, size, out)
        return out
    }

    /**
     * Decode into [out], or with [out] null only scan, by the same validated tag rules.
     * The loop keeps to Int arithmetic and no captured locals, which Kotlin/JS runs far faster.
     */
    private fun decode(src: ByteArray, start: Int, end: Int, size: Int, out: ByteArray?) {
        var p = start
        var o = 0
        while (p < end) {
            val tagOffset = p
            val tag = src[p++].toInt() and 0xFF
            if (tag and 3 == 0) {
                val encoded = tag ushr 2
                var length: Int
                if (encoded < 60) {
                    length = encoded + 1
                } else {
                    val n = encoded - 59
                    if (n > end - p) throw ArchiveFormatException("snappy: truncated tag data", p.toLong())
                    val value = readUIntLe(src, p, n)
                    p += n
                    if (value + 1 > end - p) throw ArchiveFormatException("snappy: truncated literal", p.toLong())
                    length = value.toInt() + 1
                }
                if (length > end - p) throw ArchiveFormatException("snappy: truncated literal", p.toLong())
                if (length > size - o) throw ArchiveFormatException("snappy: tag exceeds declared output size $size", p.toLong())
                if (out != null) src.copyInto(out, o, p, p + length)
                p += length
                o += length
            } else {
                val count: Int
                val offset: Int
                when (tag and 3) {
                    1 -> {
                        count = ((tag ushr 2) and 7) + 4
                        if (p >= end) throw ArchiveFormatException("snappy: truncated tag data", p.toLong())
                        offset = ((tag ushr 5) shl 8) or (src[p++].toInt() and 0xFF)
                    }
                    2 -> {
                        count = (tag ushr 2) + 1
                        if (2 > end - p) throw ArchiveFormatException("snappy: truncated tag data", p.toLong())
                        offset = (src[p].toInt() and 0xFF) or ((src[p + 1].toInt() and 0xFF) shl 8)
                        p += 2
                    }
                    else -> {
                        count = (tag ushr 2) + 1
                        if (4 > end - p) throw ArchiveFormatException("snappy: truncated tag data", p.toLong())
                        val value = readUIntLe(src, p, 4)
                        p += 4
                        if (value == 0L || value > o) {
                            throw ArchiveFormatException("snappy: invalid copy offset $value at output $o", tagOffset.toLong())
                        }
                        offset = value.toInt()
                    }
                }
                if (offset == 0 || offset > o) {
                    throw ArchiveFormatException("snappy: invalid copy offset $offset at output $o", tagOffset.toLong())
                }
                if (count > size - o) throw ArchiveFormatException("snappy: tag exceeds declared output size $size", p.toLong())
                if (out != null) {
                    var from = o - offset
                    val outputEnd = o + count
                    if (offset >= count) {
                        out.copyInto(out, o, from, from + count)
                    } else {
                        var destination = o
                        while (destination < outputEnd) out[destination++] = out[from++]
                    }
                    o = outputEnd
                } else {
                    o += count
                }
            }
        }
        if (o != size) throw ArchiveFormatException("snappy: decoded $o bytes, expected $size", p.toLong())
    }

    /**
     * Compress [data] into a raw Snappy block using literal runs and back-references.
     * One candidate is kept per hash slot; the table uses at most 64 KiB regardless
     * of input size. No external dictionary or stream framing is produced.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun compress(data: ByteArray): ByteArray {
        val out = Output(minOf(data.size, 64 * 1024) + 8)
        var v = data.size
        while (true) {
            val b = v and 0x7F
            v = v ushr 7
            out.room(1)
            if (v != 0) out.put(b or 0x80) else { out.put(b); break }
        }
        var anchor = 0
        if (data.size >= 4) {
            var tableSize = 256
            var hashBits = 8
            while (tableSize < minOf(data.size, 1 shl 14)) {
                tableSize *= 2
                hashBits++
            }
            val shift = 32 - hashBits
            val table = IntArray(tableSize) { -1 }
            fun hash(position: Int): Int = (readI32Le(data, position) * -1640531535) ushr shift

            val lastStart = data.size - 4
            var position = 0
            var word = readI32Le(data, 0)
            while (position <= lastStart) {
                val slot = (word * -1640531535) ushr shift
                val candidate = table[slot]
                table[slot] = position
                if (candidate < 0 || readI32Le(data, candidate) != word) {
                    // A miss moves one byte on: shift the next byte into the word.
                    position++
                    if (position <= lastStart) word = (word ushr 8) or ((data[position + 3].toInt() and 0xFF) shl 24)
                    continue
                }

                var length = 4
                val remaining = data.size - position
                // Four bytes a compare while four remain; the first differing byte ends the match.
                while (length <= remaining - 4) {
                    val difference = readI32Le(data, candidate + length) xor readI32Le(data, position + length)
                    if (difference != 0) {
                        length += difference.countTrailingZeroBits() ushr 3
                        break
                    }
                    length += 4
                }
                if (length > remaining - 4) {
                    while (length < remaining && data[candidate + length] == data[position + length]) length++
                }
                literal(out, data, anchor, position - anchor)
                copy(out, position - candidate, length)
                position += length
                anchor = position

                // Keep nearby history available after skipping the matched input.
                // Overlapping copies are legal, including offsets one and two.
                for (previous in position - 2 until position) {
                    if (previous <= lastStart) table[hash(previous)] = previous
                }
                if (position <= lastStart) word = readI32Le(data, position)
            }
        }
        literal(out, data, anchor, data.size - anchor)
        return out.bytes.copyOf(out.size)
    }

    /**
     * Decode a standard Snappy framed stream, including concatenated streams.
     * Validates each chunk's masked CRC-32C and 64 KiB output ceiling, accepts
     * repeat stream identifiers, and skips reserved skippable chunks and padding.
     * [limits] apply to the combined output and the complete input/output ratio.
     *
     * @throws ArchiveFormatException for malformed framing, invalid raw blocks, oversized chunks or bad checksums.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException for reserved unskippable chunk types.
     * @throws DecompressionBombException if combined output exceeds [limits] or the maximum ByteArray size.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun frameDecompress(src: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray =
        SnappyFraming.decompress(src, limits)

    /**
     * Encode standard Snappy framing with a stream identifier and independent
     * chunks of at most 64 KiB, each protected by a masked CRC-32C. Chunks that
     * do not shrink are stored uncompressed. Empty input produces an identifier.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun frameCompress(data: ByteArray): ByteArray = SnappyFraming.compress(data)

    private fun literal(out: Output, data: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        out.room(5 + length)
        val encodedLength = length - 1
        if (encodedLength < 60) {
            out.put(encodedLength shl 2)
        } else {
            var byteCount = 1
            var remaining = encodedLength
            while (remaining >= 256) { byteCount++; remaining = remaining ushr 8 }
            out.put((59 + byteCount) shl 2)
            for (k in 0 until byteCount) out.put(encodedLength ushr (8 * k))
        }
        data.copyInto(out.bytes, out.size, offset, offset + length)
        out.size += length
    }

    private fun copy(out: Output, offset: Int, length: Int) {
        var remaining = length
        while (remaining >= 68) {
            copyTag(out, offset, 64)
            remaining -= 64
        }
        // Leave at least four bytes so a short tail can use the compact copy tag.
        if (remaining > 64) {
            copyTag(out, offset, 60)
            remaining -= 60
        }
        copyTag(out, offset, remaining)
    }

    private fun copyTag(out: Output, offset: Int, length: Int) {
        out.room(5)
        when {
            offset < 2048 && length <= 11 -> {
                out.put(1 or ((length - 4) shl 2) or ((offset ushr 8) shl 5))
                out.put(offset)
            }
            offset <= 0xffff -> {
                out.put(2 or ((length - 1) shl 2))
                out.put(offset)
                out.put(offset ushr 8)
            }
            else -> {
                out.put(3 or ((length - 1) shl 2))
                out.put(offset)
                out.put(offset ushr 8)
                out.put(offset ushr 16)
                out.put(offset ushr 24)
            }
        }
    }

    /** The compressor's output: [room] makes space for a tag and its bytes, [put] writes one. */
    private class Output(capacity: Int) {
        var bytes = ByteArray(capacity)
        var size = 0

        fun room(extra: Int) {
            if (extra > bytes.size - size) bytes = bytes.copyOf(byteArrayCapacity(bytes.size, size, extra))
        }

        fun put(value: Int) {
            bytes[size++] = value.toByte()
        }
    }
}
