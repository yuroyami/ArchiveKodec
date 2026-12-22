package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.archive.BlockCache
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException

/** One run of sectors of a partition, as a `mish` block lists it. */
internal class UdifChunk(val type: Long, val sector: Long, val sectors: Long, val offset: Long, val length: Long)

/** One `blkx` entry: a partition of the image, its sectors given by [chunks]. */
internal class UdifPartition(
    val index: Int, val name: String, val firstSector: Long, val sectors: Long, val chunks: List<UdifChunk>,
    /** The CRC-32 of the partition's decoded bytes, when the block records one. */
    val crc32: Long?,
) {
    val size: Long get() = sectors * SECTOR
}

internal const val SECTOR = 512L

/**
 * A UDIF image (`.dmg`): the 512-byte `koly` trailer at its end, the XML property list it
 * points to, and that list's `blkx` resources, each a `mish` block of chunks. Chunks are zero
 * fill (types 0 and 2), raw (1), ADC (0x80000004), zlib (0x80000005), bzip2 (0x80000006),
 * LZFSE (0x80000007) and LZMA (0x80000008, an xz stream). Written from Apple's published
 * `koly` layout and the UDIF notes in libdmg-hfsplus (GPL), read as a description only.
 */
internal class UdifImage(private val source: RandomAccessSource, private val limits: ArchiveLimits) {
    val partitions: List<UdifPartition>

    init {
        val size = source.size
        if (size < KOLY) fail("image is shorter than its koly trailer", 0)
        val koly = source.readFully(size - KOLY, KOLY.toInt())
        if (!isKoly(koly)) fail("missing koly trailer", size - KOLY)
        val headerSize = u32(koly, 8)
        if (headerSize != KOLY) fail("koly trailer size is $headerSize, not 512", size - KOLY + 8)
        val dataForkOffset = u64(koly, 24)
        val xmlOffset = u64(koly, 216)
        val xmlLength = u64(koly, 224)
        if (xmlLength == 0L) {
            throw ArchiveUnsupportedException("DMG: images without an XML property list (resource-fork blkx) are not supported", size - KOLY + 216)
        }
        if (dataForkOffset < 0 || dataForkOffset > size) fail("data fork lies outside the image", size - KOLY + 24)
        if (xmlLength > MAX_PLIST || xmlLength > limits.maxDecoderMemory) {
            throw DecompressionBombException("DMG: a $xmlLength B property list exceeds the reader's limits", size - KOLY + 224, null, null)
        }
        source.requireRange(xmlOffset, xmlLength)
        val plist = Plist(source.readFullyChecked(xmlOffset, xmlLength).decodeToString()).parse()
        val blkx = ((plist as? PlistValue.Dict)?.get("resource-fork") as? PlistValue.Dict)?.get("blkx") as? PlistValue.Array
            ?: fail("property list has no resource-fork blkx array", xmlOffset)
        if (blkx.items.size > limits.maxEntries) throw DecompressionBombException("DMG: ${blkx.items.size} partitions exceed the entry limit", xmlOffset, null, null)
        val found = ArrayList<UdifPartition>()
        var chunkCount = 0L
        for ((index, item) in blkx.items.withIndex()) {
            val dict = item as? PlistValue.Dict ?: fail("blkx entry $index is not a dictionary", xmlOffset)
            val data = (dict["Data"] as? PlistValue.Data)?.bytes ?: fail("blkx entry $index has no Data", xmlOffset)
            val name = (dict["Name"] as? PlistValue.Text)?.text ?: (dict["CFName"] as? PlistValue.Text)?.text ?: "partition $index"
            val partition = mish(index, name, data, dataForkOffset, size)
            chunkCount += partition.chunks.size
            if (chunkCount > limits.maxSegments) throw DecompressionBombException("DMG: more than ${limits.maxSegments} chunks", xmlOffset, null, null)
            found += partition
        }
        partitions = found
    }

    private fun mish(index: Int, name: String, data: ByteArray, dataFork: Long, imageSize: Long): UdifPartition {
        if (data.size < MISH || data[0] != 'm'.code.toByte() || data[1] != 'i'.code.toByte() || data[2] != 's'.code.toByte() || data[3] != 'h'.code.toByte()) {
            fail("partition $index ($name) has no mish block")
        }
        val firstSector = u64(data, 8)
        val sectors = u64(data, 16)
        val dataOffset = u64(data, 24)
        if (sectors < 0 || sectors > Long.MAX_VALUE / SECTOR || firstSector < 0) fail("partition $index ($name) has $sectors sectors")
        val checksumType = u32(data, 64)
        val checksumBits = u32(data, 68)
        val crc = if (checksumType == 2L && checksumBits == 32L) u32(data, 72) else null
        val count = u32(data, 200)
        if (count > (data.size - MISH) / CHUNK) fail("partition $index ($name) lists $count chunks in ${data.size} bytes")
        val chunks = ArrayList<UdifChunk>(count.toInt())
        for (i in 0 until count.toInt()) {
            val p = MISH + i * CHUNK
            val type = u32(data, p)
            if (type == TYPE_END) break
            if (type == TYPE_COMMENT) continue
            val sector = u64(data, p + 8)
            val length = u64(data, p + 16)
            val offset = u64(data, p + 24)
            val packed = u64(data, p + 32)
            if (sector < 0 || length < 0 || sector > sectors || length > sectors - sector) {
                fail("partition $index ($name) chunk $i covers sectors outside the partition")
            }
            if (length == 0L) continue
            val at = dataFork + dataOffset + offset
            if (type != TYPE_ZERO && type != TYPE_IGNORE) {
                if (offset < 0 || packed < 0 || dataOffset < 0 || at < 0 || at > imageSize || packed > imageSize - at) {
                    fail("partition $index ($name) chunk $i lies outside the image")
                }
            }
            chunks += UdifChunk(type, sector, length, at, packed)
        }
        chunks.sortBy { it.sector }
        for (i in 1 until chunks.size) {
            if (chunks[i].sector < chunks[i - 1].sector + chunks[i - 1].sectors) fail("partition $index ($name) has overlapping chunks")
        }
        return UdifPartition(index, name, firstSector, sectors, chunks, crc)
    }

    /** A random-access view of [partition]'s decoded bytes, decoding one chunk at a time. */
    fun open(partition: UdifPartition): PartitionSource = PartitionSource(partition)

    inner class PartitionSource(private val partition: UdifPartition) : RandomAccessSource {
        override val size: Long = partition.size
        private val decoded = BlockCache<UdifChunk>(minOf(CACHE, limits.maxDecoderMemory))

        override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
            if (offset < 0) throw ArchiveFormatException("DMG: negative partition offset $offset", offset)
            require(intoOffset >= 0 && length >= 0 && intoOffset <= into.size - length) { "invalid destination slice" }
            if (length == 0) return 0
            if (offset >= size) return -1
            val sector = offset / SECTOR
            val index = lastFrom(sector)
            val chunk = partition.chunks.getOrNull(index)?.takeIf { sector < it.sector + it.sectors }
            val n: Int
            if (chunk == null) {
                // A gap no chunk covers reads as zeros, up to the next chunk.
                val next = partition.chunks.getOrNull(index + 1)?.sector ?: partition.sectors
                n = minOf(length.toLong(), next * SECTOR - offset).toInt()
                into.fill(0, intoOffset, intoOffset + n)
                return n
            }
            val start = chunk.sector * SECTOR
            val within = offset - start
            n = minOf(length.toLong(), chunk.sectors * SECTOR - within).toInt()
            when (chunk.type) {
                TYPE_ZERO, TYPE_IGNORE -> into.fill(0, intoOffset, intoOffset + n)
                TYPE_RAW -> {
                    // A raw chunk may be shorter than its sectors; what it lacks reads as zeros.
                    val stored = maxOf(0L, minOf(n.toLong(), chunk.length - within)).toInt()
                    if (stored > 0) {
                        var got = 0
                        while (got < stored) {
                            val r = source.read(chunk.offset + within + got, into, intoOffset + got, stored - got)
                            if (r <= 0) throw ArchiveFormatException("DMG: raw chunk is truncated", chunk.offset)
                            got += r
                        }
                    }
                    if (stored < n) into.fill(0, intoOffset + stored, intoOffset + n)
                }
                else -> {
                    val block = decoded[chunk] ?: decode(chunk).also { decoded[chunk] = it }
                    block.copyInto(into, intoOffset, within.toInt(), within.toInt() + n)
                }
            }
            return n
        }

        /** The last chunk that starts at or before [sector], or -1. */
        private fun lastFrom(sector: Long): Int {
            val chunks = partition.chunks
            var low = 0
            var high = chunks.size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (chunks[middle].sector <= sector) low = middle + 1 else high = middle
            }
            return low - 1
        }

        private fun decode(chunk: UdifChunk): ByteArray {
            val expected = chunk.sectors * SECTOR
            if (expected > MAX_CHUNK || expected > limits.maxDecoderMemory || chunk.length > MAX_CHUNK || chunk.length > limits.maxDecoderMemory) {
                throw DecompressionBombException("DMG: a chunk of $expected B (${chunk.length} B packed) exceeds the reader's limits", chunk.offset, null, null)
            }
            val packed = source.readFullyChecked(chunk.offset, chunk.length)
            decoded.reserve(expected)
            if (chunk.type == TYPE_ADC) return ByteArray(expected.toInt()).also { Adc.decode(packed, 0, packed.size, it, chunk.offset) }
            val decoder: Decoder = when (chunk.type) {
                TYPE_ZLIB -> FlateCodecs.ZLIB
                TYPE_BZIP2 -> Bzip2Codecs.BZIP2
                TYPE_LZFSE -> LzfseCodecs.LZFSE
                TYPE_LZMA -> if (packed.size >= 6 && packed[0] == 0xFD.toByte() && packed[1] == '7'.code.toByte()) LzmaCodecs.XZ else LzmaCodecs.LZMA
                else -> throw ArchiveUnsupportedException("DMG: chunk type 0x${chunk.type.toString(16)} is not supported", chunk.offset)
            }
            // The chunk's size is declared and its memory checked above, so its ratio is not.
            val block = try {
                decoder.decompress(packed, limits.copy { maxUncompressedBytes = expected; maxCompressionRatio = Int.MAX_VALUE })
            } catch (error: ArchiveException) {
                if (error is DecompressionBombException) throw ArchiveFormatException("DMG: chunk decodes to more than its $expected B", chunk.offset, null, error)
                throw error
            }
            if (block.size.toLong() != expected) fail("chunk decodes to ${block.size} B, not its $expected B", chunk.offset)
            return block
        }

        override fun close() {}
    }

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("DMG: $message", offset)

    companion object {
        const val KOLY = 512L
        private const val MISH = 204
        private const val CHUNK = 40
        private const val MAX_PLIST = 64L shl 20
        internal const val MAX_CHUNK = 64L shl 20
        /** Decoded chunks kept, so that reads that alternate between areas do not decode again. */
        private const val CACHE = 16L shl 20

        const val TYPE_ZERO = 0L
        const val TYPE_RAW = 1L
        const val TYPE_IGNORE = 2L
        const val TYPE_ADC = 0x80000004L
        const val TYPE_ZLIB = 0x80000005L
        const val TYPE_BZIP2 = 0x80000006L
        const val TYPE_LZFSE = 0x80000007L
        const val TYPE_LZMA = 0x80000008L
        const val TYPE_COMMENT = 0x7FFFFFFEL
        const val TYPE_END = 0xFFFFFFFFL

        fun isKoly(b: ByteArray, at: Int = 0): Boolean =
            b.size - at >= 8 && b[at] == 'k'.code.toByte() && b[at + 1] == 'o'.code.toByte() && b[at + 2] == 'l'.code.toByte() &&
                b[at + 3] == 'y'.code.toByte() && u32(b, at + 4) == 4L

        fun u16(b: ByteArray, p: Int): Int = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
        fun u32(b: ByteArray, p: Int): Long = (u16(b, p).toLong() shl 16) or u16(b, p + 2).toLong()
        fun u64(b: ByteArray, p: Int): Long = (u32(b, p) shl 32) or u32(b, p + 4)
    }
}
