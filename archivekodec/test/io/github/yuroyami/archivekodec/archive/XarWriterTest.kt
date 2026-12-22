package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.xar.XarWriteOptions
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.xar.XarReader
import io.github.yuroyami.archivekodec.archive.xar.XarWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The XAR writer read back by [XarReader]: each
 * encoding and checksum, the tree with its implicit directories, links, devices, owners, modes,
 * times and extended attributes, determinism and what it refuses. XarWriterInteropTest has
 * bsdtar and 7-Zip extract the same archives.
 */
class XarWriterTest {
    private val files = listOf(
        "readme.txt" to LzxCabinet.sample(40_000, 1),
        "bin/tool.dat" to ByteArray(20_000) { (it * 7 / 3 + it / 900).toByte() },
        "docs/ünïcode <&>.txt" to LzxCabinet.sample(30_000, 3),
        "empty" to ByteArray(0),
        "noise.bin" to ByteArray(9_000) { (it * 2654435761L ushr 13).toByte() },
    )

    private fun entries(streamed: Boolean = false): List<EntrySpec> = files.mapIndexed { i, (name, data) ->
        EntrySpec(name) {
            if (streamed) data(ByteSource.of(data), data.size.toLong()) else data(data)
            lastModified = ArchiveTime(1_600_000_000L + 3602L * i)
            lastAccessed = ArchiveTime(1_600_000_100L + i)
            statusChanged = ArchiveTime(1_600_000_200L + i)
            mode = 0x1A4 + i
            uid = 501L + i
            gid = 20
            ownerName = "user$i"
            groupName = "staff"
            if (i == 0) xattrs = mapOf("com.example.note" to "hello".encodeToByteArray(), "user.big" to LzxCabinet.sample(5_000, 9))
        }
    } + listOf(
        EntrySpec("link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "readme.txt"; mode = 0x1ED },
        EntrySpec("bin/hard") { type = EntryType.HARD_LINK; linkTarget = "bin/tool.dat" },
        EntrySpec("dev/null") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3 },
        EntrySpec("dev/disk") { type = EntryType.BLOCK_DEVICE; deviceMajor = 8; deviceMinor = 1 },
        EntrySpec("pipe") { type = EntryType.FIFO },
        EntrySpec("dir/") { type = EntryType.DIRECTORY; mode = 0x1C0 },
    )

    private fun described(read: List<Pair<ArchiveEntry, ByteArray>>): List<String> = read.map { (entry, data) ->
        "${entry.name} ${entry.size} ${entry.type} ${entry.unixMode} ${entry.linkTarget} ${entry.lastModified} ${data.contentHashCode()}"
    }

    private fun read(xar: ByteArray): List<Pair<ArchiveEntry, ByteArray>> =
        XarReader(ByteArrayRandomAccessSource(xar)).use { r -> r.entries().map { it to r.read(it, ArchiveLimits.DEFAULT) } }

    private val variants = mapOf(
        "zlib" to XarWriteOptions.DEFAULT,
        "store" to XarWriteOptions { compression = CodecId.STORE },
        "bzip2" to XarWriteOptions { compression = CodecId.BZIP2 },
        "xz-sha256" to XarWriteOptions { compression = CodecId.XZ; checksum = "sha256" },
        "lzfse-md5" to XarWriteOptions { compression = Lzfse.ID; checksum = "md5" },
        "bzip2-sha512" to XarWriteOptions { compression = CodecId.BZIP2; checksum = "sha512" },
    )

    @Feature("xar", "write")
    @Test
    fun eachEncodingReadsBack() {
        for ((label, options) in variants) {
            for (streamed in listOf(false, true)) {
                val read = read(XarWriter.write(entries(streamed), options))
                val placed = ByteArrayRandomAccessSink()
                val length = XarWriter.write(entries(streamed), placed, options)
                assertEquals(placed.size, length, label)
                assertEquals(described(read), described(read(placed.toByteArray())), "$label written with random access")
                assertEquals(
                    listOf(
                        "readme.txt", "bin/", "bin/tool.dat", "bin/hard", "docs/", "docs/ünïcode <&>.txt", "empty", "noise.bin",
                        "link", "dev/", "dev/null", "dev/disk", "pipe", "dir/",
                    ),
                    read.map { it.first.name }, "$label: depth first, children in the order given",
                )
                val byName = read.associate { it.first.name to it }
                files.forEachIndexed { i, (name, data) ->
                    val (entry, bytes) = byName.getValue(name)
                    assertContentEquals(data, bytes, "$label: $name")
                    assertEquals(ArchiveTime(1_600_000_000L + 3602L * i), entry.lastModified)
                    assertEquals(ArchiveTime(1_600_000_100L + i), entry.lastAccessed)
                    assertEquals(ArchiveTime(1_600_000_200L + i), entry.statusChanged)
                    assertEquals(0x8000 or (0x1A4 + i), entry.unixMode, name)
                    assertEquals(501L + i, entry.uid)
                    assertEquals(20L, entry.gid)
                    assertEquals("user$i", entry.ownerName)
                    assertEquals("staff", entry.groupName)
                }
                val readme = byName.getValue("readme.txt").first
                assertEquals(setOf("com.example.note", "user.big"), readme.xattrs.keys)
                assertContentEquals("hello".encodeToByteArray(), readme.xattrs["com.example.note"])
                assertContentEquals(LzxCabinet.sample(5_000, 9), readme.xattrs["user.big"])
                val link = byName.getValue("link")
                assertTrue(link.first.isSymbolicLink)
                assertEquals("readme.txt", link.first.linkTarget)
                assertEquals(0xA1ED, link.first.unixMode)
                val hard = byName.getValue("bin/hard")
                assertTrue(hard.first.isHardLink)
                assertEquals("bin/tool.dat", hard.first.linkTarget)
                assertContentEquals(files[1].second, hard.second)
                val device = byName.getValue("dev/null").first
                assertEquals(0x2000, device.unixMode)
                assertEquals(1L to 3L, device.deviceMajor to device.deviceMinor)
                assertEquals(0x6000, byName.getValue("dev/disk").first.unixMode)
                assertEquals(0x1000, byName.getValue("pipe").first.unixMode)
                assertEquals(0x41C0, byName.getValue("dir/").first.unixMode)
                assertEquals(0x4000, byName.getValue("dev/").first.unixMode, "an added directory has no mode")
            }
        }
    }

    @Feature("xar", "write")
    @Test
    fun anEntryChoosesItsEncoding() {
        val entries = listOf(
            EntrySpec("a") { data(LzxCabinet.sample(10_000, 4)); method = CodecId.STORE },
            EntrySpec("b") { data(LzxCabinet.sample(10_000, 5)); method = CodecId.BZIP2; options = LevelOptions(1) },
            EntrySpec("c") { data(LzxCabinet.sample(10_000, 6)); method = Lzfse.ID },
        )
        val read = read(XarWriter.write(entries))
        assertEquals(listOf(CodecId.STORE, CodecId.BZIP2, Lzfse.ID), read.map { it.first.codec })
        for ((i, pair) in read.withIndex()) assertContentEquals(LzxCabinet.sample(10_000, 4 + i), pair.second)
    }

    @Feature("xar", "write")
    @Test
    fun outputIsDeterministic() {
        val got = variants.mapValues { (_, options) ->
            val xar = XarWriter.write(entries(), options)
            assertContentEquals(xar, XarWriter.write(entries(streamed = true), options), "streamed")
            "${xar.size}:${Crc32.of(xar).toString(16)}"
        }
        assertEquals(GOLDEN, got, "golden")
    }

    @Test
    fun whatXarCannotHoldIsRefused() {
        val strictly = XarWriteOptions { strict = true }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") { created = ArchiveTime(1) }), options = strictly) }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") { windowsAttributes = 1 }), options = strictly) }
        // Dropped quietly when not strict.
        XarWriter.write(listOf(EntrySpec("a") { created = ArchiveTime(1) }))
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") {}, EntrySpec("a") {})) }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("../a") {})) }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") { type = EntryType.HARD_LINK; linkTarget = "b" })) }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") {}, EntrySpec("a/b") {})) }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") { lastModified = ArchiveTime(-70_000_000_000L) })) }
        assertFailsWith<ArchiveUnsupportedException> { XarWriter.write(listOf(EntrySpec("a") { data(ByteArray(1)); method = CodecId.ZSTD })) }
        assertFailsWith<IllegalArgumentException> { XarWriteOptions { compression = CodecId.ZSTD } }
        assertFailsWith<IllegalArgumentException> { XarWriteOptions { checksum = "crc32" } }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") { data(ByteSource.of(ByteArray(3)), 4) })) }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") { data(ByteSource.of(ByteArray(5)), 4) })) }
    }

    @Test
    fun deepTreesUnwritableTextAndLongPathsAreBounded() {
        val deep = (1..256).joinToString("/") { "d" }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec(deep) { type = EntryType.DIRECTORY })) }
        XarWriter.write(listOf(EntrySpec((1..255).joinToString("/") { "d" }) { type = EntryType.DIRECTORY }))
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec.symbolicLink("s", "a\u0001b"))) }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") { ownerName = "x\uD800" })) }
        assertFailsWith<ArchiveFormatException> { XarWriter.write(listOf(EntrySpec("a") { xattrs = mapOf("k\u0002" to byteArrayOf(1)) })) }
        // A long directory name repeats in every child's path: the listing charges each path.
        val dir = "p".repeat(2000)
        val many = XarWriter.write((0 until 100).map { EntrySpec.file("$dir/f$it", byteArrayOf(1)) })
        XarReader(ByteArrayRandomAccessSource(many)).use { assertEquals(101, it.entries().size) }
        assertFailsWith<DecompressionBombException> {
            XarReader(ByteArrayRandomAccessSource(many), ArchiveLimits { maxDecoderMemory = 300_000 }).use { it.entries() }
        }
    }

    private companion object {
        val GOLDEN = mapOf(
            "zlib" to "14043:4e36387f",
            "store" to "105121:7cece24a",
            "bzip2" to "10491:716f84f4",
            "xz-sha256" to "13961:faa28d3d",
            "lzfse-md5" to "16681:3e0f5634",
            "bzip2-sha512" to "11208:38d5fd88",
        )
    }
}
