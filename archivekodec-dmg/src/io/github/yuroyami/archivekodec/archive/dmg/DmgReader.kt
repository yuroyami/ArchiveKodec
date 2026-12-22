package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmField

/**
 * Apple disk image reader (`.dmg`, UDIF). The `koly` trailer at the end of the image points to
 * an XML property list whose `blkx` resources describe each partition as runs of sectors:
 * zero fill, raw, ADC, zlib, bzip2, LZFSE or LZMA (xz) chunks, decoded one chunk at a time.
 *
 * When the image holds an HFS+ or HFSX partition, this reader lists the files of the largest
 * one, as [HfsReader] lists a volume, and reads them through the partition's chunks; the other
 * partitions are not listed. Otherwise (APFS, FAT, ISO or unknown file systems, which this
 * reader does not list) it lists each partition as a raw image named
 * `index.name.ext` after its `blkx` name, such as `3.disk image (Apple_APFS : 3).apfs`,
 * and a whole read checks a partition's CRC-32 when its block records one. Encrypted images,
 * sparse bundles and images without an XML property list are refused.
 *
 * Memory stays near one decoded chunk (1 MiB as `hdiutil` writes them), declared against
 * [ArchiveLimits.maxDecoderMemory] with the property list. A chunk's ratio is not checked: its
 * size is declared and bounded by the memory limit, and reads stay bounded by
 * [ArchiveLimits.maxUncompressedBytes].
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class DmgReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits

    private class Listing(
        val entries: List<ArchiveEntry>,
        val volume: HfsVolume?,
        val partitions: List<UdifPartition>,
        val image: UdifImage,
    )

    private val ownedSource = ReaderSource<Listing>(source)

    override val format: ArchiveFormat = ArchiveFormat.DMG

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "DmgReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = listing().entries

    private fun listing(): Listing = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    private fun parse(): Listing {
        val image = UdifImage(ownedSource.source, limits)
        // Probing a partition decodes the whole chunk holding its volume header, and partitions
        // may share one packed stream: what the probes expand counts against maxUnaskedBytes,
        // past the one chunk any listing may need.
        var probed = 0L
        val main = image.partitions
            .filter { partition ->
                if (partition.size < 1536) return@filter false
                val chunk = partition.chunks.firstOrNull { 2 >= it.sector && 2 < it.sector + it.sectors }
                if (chunk != null && chunk.type != UdifImage.TYPE_ZERO && chunk.type != UdifImage.TYPE_IGNORE) {
                    probed += chunk.sectors * 512
                    if (probed > limits.maxUnaskedBytes + UdifImage.MAX_CHUNK) {
                        throw DecompressionBombException("DMG: probing the partitions expands more than ${limits.maxUnaskedBytes} B", chunk.offset, null, null)
                    }
                }
                HfsVolume.detect(image.open(partition))
            }
            .maxByOrNull { it.size }
        if (main != null) {
            val volume = HfsVolume(image.open(main), limits)
            return Listing(volume.entries.issuedBy(this, options), volume, emptyList(), image)
        }
        val entries = image.partitions.map { partition ->
            ArchiveEntry(partitionName(partition), partition.size, false) {
                compressedSize = partition.chunks.sumOf { if (it.type == UdifImage.TYPE_ZERO || it.type == UdifImage.TYPE_IGNORE) 0L else it.length }
                codec = codecOf(partition)
                crc32 = partition.crc32
            }.locatedAt(partition.chunks.firstOrNull { it.type != UdifImage.TYPE_ZERO && it.type != UdifImage.TYPE_IGNORE }?.offset ?: 0L)
        }
        return Listing(entries.issuedBy(this, options), null, image.partitions, image)
    }

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listed = listing().entries.resolveIssued(this, entry, "DMG")
        requireByteArraySize(listed.size, listed.dataOffset)
        val out = ByteArrayBuilder(minOf(listed.size, 1L shl 20).toInt().coerceAtLeast(16), listed.size.toInt().coerceAtLeast(16))
        read(listed, { b, o, n -> out.append(b, o, n) }, limits)
        return out.takeByteArray()
    }

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, "DMG")
        val slot = listed.slotIn(this)
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            val volume = listing.volume
            if (volume != null) {
                volume.read(volume.items[slot], listed.size, sink, limits)
            } else {
                val partition = listing.partitions[slot]
                val view = listing.image.open(partition)
                val crc = Crc32()
                val piece = ByteArray(minOf(partition.size, 1L shl 20).toInt().coerceAtLeast(1))
                var offset = 0L
                while (offset < partition.size) {
                    val n = minOf(piece.size.toLong(), partition.size - offset).toInt()
                    val part = if (n == piece.size) piece else ByteArray(n)
                    val got = view.read(offset, part, 0, n)
                    if (got <= 0) throw ArchiveFormatException("DMG: partition ends early", offset)
                    crc.update(part, 0, got)
                    sink.write(part, 0, got)
                    offset += got
                }
                val expected = partition.crc32
                if (expected != null && expected != crc.value()) throw ArchiveFormatException("DMG: partition CRC-32 does not match", listed.dataOffset)
                partition.size
            }
        }
    }

    private fun codecOf(partition: UdifPartition): CodecId {
        val types = partition.chunks.map { it.type }.filter { it != UdifImage.TYPE_ZERO && it != UdifImage.TYPE_IGNORE && it != UdifImage.TYPE_RAW }.toSet()
        return when (types.singleOrNull()) {
            null -> CodecId.STORE
            UdifImage.TYPE_ZLIB -> CodecId.ZLIB
            UdifImage.TYPE_BZIP2 -> CodecId.BZIP2
            UdifImage.TYPE_LZFSE -> CodecId("lzfse")
            UdifImage.TYPE_LZMA -> CodecId.XZ
            UdifImage.TYPE_ADC -> CodecId("adc")
            else -> CodecId("udif")
        }
    }

    private fun partitionName(partition: UdifPartition): String {
        val name = partition.name.replace('/', '_').replace('\\', '_').replace('\u0000', '_').trim().ifEmpty { "partition" }
        val ext = EXTENSIONS.firstOrNull { name.contains(it.first) }?.second ?: "img"
        return "${partition.index}.$name.$ext"
    }

    public companion object {
        /**
         * DMG's descriptor: a version 4 `koly` trailer in the last 512 bytes. Detection reads
         * the trailer only when the first bytes can start an image's first chunk: zeros, a
         * master boot record or driver descriptor map, a zlib, bzip2, xz, LZMA or LZFSE
         * stream, or a first byte of 0x80 or more (an ADC literal run, or x86 boot code). An
         * image that starts otherwise opens when `dmg` is chosen by name.
         */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.DMG, { header, source ->
            val size = source.size
            size >= 2L * UdifImage.KOLY && mayStartAnImage(header) && UdifImage.isKoly(source.readFully(size - UdifImage.KOLY, 8))
        }) { source, options -> DmgReader(source, options) }

        private fun mayStartAnImage(header: ByteArray): Boolean {
            if (header.size < 6) return false
            val b = IntArray(6) { header[it].toInt() and 0xFF }
            return b[0] >= 0x80 ||
                header.size >= 512 && header[510] == 0x55.toByte() && header[511] == 0xAA.toByte() ||
                b[0] == 0x78 && ((b[0] shl 8) or b[1]) % 31 == 0 ||
                b[0] == 'B'.code && b[1] == 'Z'.code && b[2] == 'h'.code ||
                b[0] == 'b'.code && b[1] == 'v'.code && b[2] == 'x'.code ||
                b[0] == 0x5D && b[1] == 0 ||
                b[0] == 'E'.code && b[1] == 'R'.code ||
                header.all { it.toInt() == 0 }
        }

        private val EXTENSIONS = listOf(
            "Apple_HFSX" to "hfsx", "Apple_HFS" to "hfs", "Apple_APFS" to "apfs", "Apple_UFS" to "ufs", "Apple_ISO" to "iso",
            "Apple_Free" to "free", "Apple_partition_map" to "map", "MBR" to "mbr", "GPT" to "gpt", "DOS_FAT" to "fat",
            "C12A7328-F81F-11D2-BA4B-00A0C93EC93B" to "fat",
        )
    }
}
