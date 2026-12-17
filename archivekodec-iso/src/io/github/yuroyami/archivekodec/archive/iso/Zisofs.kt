package io.github.yuroyami.archivekodec.archive.iso

import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFullyInto
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.deflate.InflateOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.readU32Le
import io.github.yuroyami.archivekodec.wrapper.Zlib

/**
 * The facts a Rock Ridge `ZF` (or xorriso's `Z2`) entry gives about a zisofs file: the format
 * [version], the two-letter [algorithm], the header size in 4-byte words, the log2 of the block
 * size and the uncompressed [size].
 */
internal class ZisofsInfo(val version: Int, val algorithm: String, val headerWords: Int, val log2: Int, val size: Long) {
    /** Why a read is refused, or null: version 1 is zlib ("pz"); version 2 reads zlib ("PZ") only. */
    val unsupported: String?
        get() = when {
            version == 1 && algorithm != "pz" -> "ISO 9660: zisofs algorithm '$algorithm' is not supported"
            version == 2 && algorithm != "PZ" -> "ISO 9660: zisofs2 algorithm '$algorithm' is not supported (zlib only)"
            else -> null
        }
}

/** A file's stored bytes, gathered from its extents: (offset, length) pairs, -1 for zeros. */
internal class Stored(private val source: RandomAccessSource, private val extents: LongArray) {
    val size: Long = (extents.indices step 2).sumOf { extents[it + 1] }

    /** The image offset of stored byte [at], for messages. */
    fun imageOffset(at: Long): Long {
        var base = 0L
        for (i in extents.indices step 2) {
            if (at < base + extents[i + 1]) return if (extents[i] < 0) -1 else extents[i] + (at - base)
            base += extents[i + 1]
        }
        return -1
    }

    /** Fill `into[0, count)` with stored bytes from [at]; the caller keeps the range inside [size]. */
    fun read(at: Long, into: ByteArray, count: Int) {
        var base = 0L
        var done = 0
        for (i in extents.indices step 2) {
            val length = extents[i + 1]
            val from = at + done
            if (from < base + length && done < count) {
                val n = minOf((base + length - from), (count - done).toLong()).toInt()
                if (extents[i] < 0) {
                    into.fill(0, done, done + n)
                } else {
                    source.requireRange(extents[i] + (from - base), n.toLong())
                    source.readFullyInto(extents[i] + (from - base), into, n, done)
                }
                done += n
            }
            base += length
            if (done == count) return
        }
        if (done != count) throw ArchiveFormatException("ISO 9660: zisofs data runs past the file", null)
    }
}

/**
 * zisofs, the paged zlib format of `mkzftree` and xorriso: a header, a table of block
 * pointers and one zlib stream per block, a block whose pointers are equal being zeros.
 *
 * Version 1: 8-byte magic `37 E4 53 96 C9 DB D6 07`, the uncompressed size (32-bit LE), the
 * header size in words (4), log2 of the block size (15 to 17), two reserved bytes, then
 * 32-bit pointers. Version 2 (zisofs2, xorriso 1.5): magic `EF 22 55 A1 BC 1B 95 A0`, a
 * reserved byte, the header size in words (6), the algorithm (1 is zlib), log2 of the block
 * size (15 to 20), the uncompressed size (64-bit LE), four reserved bytes, then 64-bit
 * pointers. Pointers count from the start of the file. Written from the format as libarchive's
 * BSD-2 `archive_read_support_format_iso9660.c` reads version 1, and from the bytes xorriso
 * 1.5.6 writes for version 2.
 */
internal object Zisofs {
    private val MAGIC_1 = byteArrayOf(0x37, 0xE4.toByte(), 0x53, 0x96.toByte(), 0xC9.toByte(), 0xDB.toByte(), 0xD6.toByte(), 0x07)
    private val MAGIC_2 = byteArrayOf(0xEF.toByte(), 0x22, 0x55, 0xA1.toByte(), 0xBC.toByte(), 0x1B, 0x95.toByte(), 0xA0.toByte())

    /** Pointers read at a time. */
    private const val POINTER_WINDOW = 4096

    private fun fail(message: String, offset: Long?): Nothing =
        throw ArchiveFormatException("ISO 9660: zisofs $message", offset?.takeIf { it >= 0 })

    /**
     * The memory a read of blocks of 2^[log2] bytes takes: the block, its compressed form (at
     * most twice the block) and a window of pointers.
     */
    fun memory(log2: Int): Long = 3L * (1L shl log2) + POINTER_WINDOW * 8L

    /** Decode [stored], a zisofs file of [size] bytes described by [info], to [out]. */
    fun decode(info: ZisofsInfo, stored: Stored, size: Long, limits: ArchiveLimits, out: ByteSink) {
        if (size == 0L) return
        val v2 = info.version == 2
        if (info.log2 !in 15..(if (v2) 20 else 17)) fail("block size 2^${info.log2} is out of range", stored.imageOffset(0))
        val memory = memory(info.log2)
        if (memory > limits.maxDecoderMemory) {
            throw DecompressionBombException(
                "ISO 9660: zisofs blocks of ${1L shl info.log2} B need $memory B, above the decoder memory limit ${limits.maxDecoderMemory} B",
                stored.imageOffset(0), null, null,
            )
        }
        val headerSize = if (v2) 24 else 16
        if (stored.size < headerSize) fail("header is truncated", stored.imageOffset(0))
        val header = ByteArray(headerSize)
        stored.read(0, header, headerSize)
        val magic = if (v2) MAGIC_2 else MAGIC_1
        for (i in magic.indices) if (header[i] != magic[i]) fail("header lacks its magic", stored.imageOffset(0))
        val words: Int
        val log2: Int
        val recorded: Long
        if (v2) {
            words = header[9].toInt() and 0xFF
            if (header[10].toInt() != 1) fail("algorithm ${header[10].toInt() and 0xFF} is not zlib", stored.imageOffset(10))
            log2 = header[11].toInt() and 0xFF
            recorded = readU32Le(header, 12) or (readU32Le(header, 16) shl 32)
        } else {
            words = header[12].toInt() and 0xFF
            log2 = header[13].toInt() and 0xFF
            recorded = readU32Le(header, 8)
        }
        if (words * 4 < headerSize || recorded != size || log2 != info.log2) {
            fail("header disagrees with its Rock Ridge entry", stored.imageOffset(0))
        }
        val tableStart = words * 4L
        val block = 1 shl log2
        val blocks = (size + block - 1) ushr log2
        val width = if (v2) 8 else 4
        val tableEnd = tableStart + (blocks + 1) * width
        if (blocks < 0 || tableEnd > stored.size || tableEnd < tableStart) fail("pointer table runs past the file", stored.imageOffset(tableStart))

        val pointers = ByteArray(POINTER_WINDOW * width)
        var windowFirst = -1L
        var windowCount = 0
        fun pointer(index: Long): Long {
            if (index < windowFirst || index >= windowFirst + windowCount) {
                windowFirst = index
                windowCount = minOf(POINTER_WINDOW.toLong(), blocks + 1 - index).toInt()
                stored.read(tableStart + index * width, pointers, windowCount * width)
            }
            val at = ((index - windowFirst) * width).toInt()
            return if (v2) {
                val high = readU32Le(pointers, at + 4)
                if (high ushr 31 != 0L) fail("block pointer ${index} is out of range", stored.imageOffset(tableStart + index * width))
                readU32Le(pointers, at) or (high shl 32)
            } else {
                readU32Le(pointers, at)
            }
        }

        val output = ByteArray(block)
        var compressed = ByteArray(0)
        var start = pointer(0)
        for (i in 0 until blocks) {
            val end = pointer(i + 1)
            val length = minOf(block.toLong(), size - i * block).toInt()
            if (start < tableEnd || end < start || end > stored.size) fail("block $i lies outside the file", stored.imageOffset(tableStart + i * width))
            if (end == start) {
                // An empty block is a block of zeros, as mkzftree writes them.
                output.fill(0, 0, length)
                out.write(output, 0, length)
            } else {
                val packed = end - start
                if (packed > 2L * block) fail("block $i of $packed bytes is larger than twice the block size", stored.imageOffset(start))
                if (compressed.size < packed) compressed = ByteArray(minOf(2 * block, maxOf(packed.toInt(), compressed.size * 2)))
                stored.read(start, compressed, packed.toInt())
                val result = try {
                    Zlib.decompress(compressed, 0, packed.toInt(), InflateOptions { this.limits = limits.copy { maxUncompressedBytes = length.toLong() } })
                } catch (error: ArchiveFormatException) {
                    throw ArchiveFormatException("ISO 9660: zisofs block $i: ${error.message}", stored.imageOffset(start), null, error)
                }
                if (result.output.size != length) fail("block $i holds ${result.output.size} bytes, not $length", stored.imageOffset(start))
                out.write(result.output, 0, length)
            }
            start = end
        }
    }
}
