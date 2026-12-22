package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.dmg.HfsWriteOptions
import io.github.yuroyami.archivekodec.archive.dmg.DmgWriteOptions
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.dmg.DmgReader
import io.github.yuroyami.archivekodec.archive.dmg.DmgWriter
import io.github.yuroyami.archivekodec.archive.dmg.HfsReader
import io.github.yuroyami.archivekodec.archive.dmg.HfsWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The DMG writer read back by [DmgReader]: HFS+
 * volumes in each chunk compression and layout, raw images as one partition, determinism and
 * what it refuses. DmgWriterInteropTest has `dmg2img`, 7-Zip and `fsck.hfsplus` read the images.
 */
class DmgWriterTest {
    private val files = listOf(
        "readme.txt" to LzxCabinet.sample(40_000, 1),
        "Docs/noise.bin" to Random(5).nextBytes(1_500_000),
        "Docs/zeros" to ByteArray(3_000_000),
        "Docs/runs" to ByteArray(700_000) { (it / 4096).toByte() },
        "empty" to ByteArray(0),
    )

    private fun entries(): List<EntrySpec> = files.mapIndexed { i, (name, data) ->
        EntrySpec(name) { data(data); lastModified = ArchiveTime(1_600_000_000L + i); mode = 0x1A4 }
    } + EntrySpec("link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "readme.txt" }

    private val variants = mapOf(
        "zlib" to DmgWriteOptions.DEFAULT,
        "bzip2" to DmgWriteOptions { compression = CodecId.BZIP2 },
        "lzfse" to DmgWriteOptions { compression = Lzfse.ID },
        "raw" to DmgWriteOptions { compression = CodecId.STORE },
        "bare" to DmgWriteOptions { layout = DmgWriter.Layout.NONE; chunkSize = 64 * 1024; level = 1 },
    )

    private fun read(image: ByteArray): Map<String, Pair<ArchiveEntry, ByteArray>> =
        DmgReader(ByteArrayRandomAccessSource(image)).use { r ->
            r.entries().associate { it.name to (it to if (it.isDirectory) ByteArray(0) else r.read(it, ArchiveLimits.DEFAULT)) }
        }

    @Feature("dmg", "write")
    @Test
    fun eachCompressionAndLayoutReadsBack() {
        for ((label, options) in variants) {
            val image = DmgWriter.writeVolume(entries(), options = options)
            val read = read(image)
            for ((i, pair) in files.withIndex()) {
                val (entry, bytes) = read[pair.first] ?: error("$label: no ${pair.first} in ${read.keys}")
                assertContentEquals(pair.second, bytes, "$label: ${pair.first}")
                assertEquals(ArchiveTime(1_600_000_000L + i), entry.lastModified)
            }
            assertEquals("readme.txt", read.getValue("link").first.linkTarget)
            // The zeros and the noise are not stored compressed: zero fill and raw chunks.
            assertTrue(image.size < 1_500_000 + 400_000 || options.compression == CodecId.STORE, "$label: ${image.size}")
        }
    }

    @Feature("dmg", "write")
    @Test
    fun theDiskHasAGuidPartitionTable() {
        val image = DmgWriter.writeVolume(entries(), HfsWriteOptions { caseSensitive = true })
        // Read the partitions as raw images: the plain reader of the partition list.
        val names = DmgReader(ByteArrayRandomAccessSource(DmgWriter.writeImage(ByteArray(1000) { 1 }))).use { r -> r.entries().map { it.name } }
        assertEquals(listOf("0.disk image.img"), names)
        val volume = HfsWriter.write(entries(), HfsWriteOptions { caseSensitive = true })
        // The volume partition decodes to the volume HfsWriter writes alone.
        val wrapped = DmgWriter.writeImage(volume, partitionName = "disk image (Apple_HFSX : 0)")
        HfsReader(ByteArrayRandomAccessSource(volume)).use { plain ->
            assertEquals(plain.entries().map { it.name }, read(wrapped).keys.toList())
            assertEquals(plain.entries().map { it.name }, read(image).keys.toList())
        }
        val disk = DmgReader(ByteArrayRandomAccessSource(DmgWriter.writeImage(image))).use { r -> r.read(r.entries().single()) }
        // A raw DMG is not HFS; its one partition reads back padded to whole sectors.
        assertEquals((image.size + 511) / 512 * 512, disk.size)
        assertContentEquals(image, disk.copyOf(image.size))
    }

    @Feature("dmg", "write")
    @Test
    fun rawImagesKeepTheirBytesAndCrc() {
        val data = Random(9).nextBytes(100_000) + ByteArray(200_000) + LzxCabinet.sample(50_208, 2) // whole sectors
        for ((label, options) in variants) {
            val image = DmgWriter.writeImage(data, options, "test (Apple_Free : 0)")
            DmgReader(ByteArrayRandomAccessSource(image)).use { r ->
                val entry = r.entries().single()
                assertEquals("0.test (Apple_Free : 0).free", entry.name, label)
                assertEquals(Crc32.of(data), entry.crc32, label)
                assertContentEquals(data, r.read(entry), label)
            }
            val streamed = ByteArrayBuilder(image.size)
            DmgWriter.writeImage(ByteSource.of(data), data.size.toLong(), ByteSink { b, o, n -> streamed.append(b, o, n) }, options, "test (Apple_Free : 0)")
            assertContentEquals(image, streamed.takeByteArray(), label)
        }
        assertFailsWith<ArchiveFormatException> { DmgWriter.writeImage(ByteSource.of(data), data.size + 1L, ByteSink { _, _, _ -> }) }
        assertFailsWith<ArchiveFormatException> { DmgWriter.writeImage(ByteSource.of(data), data.size - 1L, ByteSink { _, _, _ -> }) }
    }

    @Feature("dmg", "write")
    @Test
    fun outputIsDeterministic() {
        val got = variants.mapValues { (_, options) ->
            val image = DmgWriter.writeVolume(entries(), options = options)
            val out = ByteArrayBuilder(image.size)
            val size = DmgWriter.writeVolume(entries(), ByteSink { b, o, n -> out.append(b, o, n) }, options = options)
            assertEquals(image.size.toLong(), size)
            assertContentEquals(image, out.takeByteArray(), "sink")
            "${image.size}:${Crc32.of(image).toString(16)}"
        }
        assertEquals(GOLDEN, got, "golden")
    }

    @Test
    fun optionsAreChecked() {
        assertFailsWith<IllegalArgumentException> { DmgWriteOptions { compression = CodecId.ZSTD } }
        assertFailsWith<IllegalArgumentException> { DmgWriteOptions { compression = CodecId.XZ } }
        assertFailsWith<IllegalArgumentException> { DmgWriteOptions { chunkSize = 1000 } }
        assertFailsWith<IllegalArgumentException> { DmgWriteOptions { chunkSize = 32 shl 20 } }
        assertFailsWith<IllegalArgumentException> { DmgWriteOptions { compression = Lzfse.ID; level = 3 } }
        assertFailsWith<ArchiveFormatException> { DmgWriter.writeVolume(listOf(EntrySpec("../x") {})) }
        assertEquals(DmgWriteOptions { chunkSize = 4096 }.chunkSize, DmgWriteOptions.DEFAULT.copy { chunkSize = 4096 }.chunkSize)
    }

    private companion object {
        val GOLDEN = mapOf(
            "zlib" to "1516945:4f536d13", "bzip2" to "1521460:727c620d", "lzfse" to "1531575:bee67215",
            "raw" to "3223093:56ea041b", "bare" to "1518673:4b60c1da",
        )
    }
}
