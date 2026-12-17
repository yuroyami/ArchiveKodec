package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.archive.wim.WimWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The WIM writer (design/stage-6-symmetry.md, step 8 and D8) read back by [WimReader]: each
 * compression and chunk size, deduplication of given and streamed data, several images,
 * alternate data streams, hard links, times and attributes, determinism and what it refuses.
 * WimWriterInteropTest has wimlib-imagex verify and apply the same WIMs.
 */
class WimWriterTest {
    private val files = listOf(
        "readme.txt" to LzxCabinet.sample(40_000, 1),
        "bin/tool.dat" to ByteArray(20_000) { (it * 7 / 3 + it / 900).toByte() },
        "docs/ünïcode.txt" to LzxCabinet.sample(70_000, 3),
        "empty" to ByteArray(0),
        "noise.bin" to noise(9_000),
        "docs/copy of readme.txt" to LzxCabinet.sample(40_000, 1),
    )

    private fun entries(streamed: Boolean = false) = files.mapIndexed { i, (name, data) ->
        EntrySpec(name) {
            if (streamed) data(ByteSource.of(data), data.size.toLong()) else data(data)
            lastModified = ArchiveTime(1_600_000_000L + 3602L * i, 1_234_500)
            lastAccessed = ArchiveTime(1_600_000_100L + i)
            created = ArchiveTime(1_500_000_000L + i)
        }
    }

    private fun read(wim: ByteArray): List<Pair<ArchiveEntry, ByteArray>> =
        WimReader(ByteArrayRandomAccessSource(wim)).use { r -> r.entries().map { it to r.read(it, ArchiveLimits.DEFAULT) } }

    private fun assertFiles(read: List<Pair<ArchiveEntry, ByteArray>>, label: String, prefix: String = "") {
        val byName = read.associate { it.first.name to it.second }
        for ((name, data) in files) assertContentEquals(data, byName["$prefix$name"], "$label: $name")
    }

    private val variants = mapOf(
        "store" to WimWriter.Options { compression = CodecId.STORE },
        "lzx" to WimWriter.Options.DEFAULT,
        "lzx-21" to WimWriter.Options { chunkSize = 1 shl 21; level = 20 },
        "xpress" to WimWriter.Options { compression = CodecId.XPRESS_HUFFMAN },
        "xpress-12" to WimWriter.Options { compression = CodecId.XPRESS_HUFFMAN; chunkSize = 1 shl 12; level = 70 },
    )

    @Feature("wim", "write")
    @Test
    fun eachCompressionReadsBack() {
        for ((label, options) in variants) {
            val wim = WimWriter.writeEntries(entries(), options)
            val read = read(wim)
            assertFiles(read, label)
            assertEquals(listOf("readme.txt", "bin/", "bin/tool.dat", "docs/", "docs/ünïcode.txt", "docs/copy of readme.txt", "empty", "noise.bin"),
                read.map { it.first.name }, "children in the order given, depth first")
            for ((entry, _) in read) {
                val i = files.indexOfFirst { it.first == entry.name }
                if (i < 0) {
                    assertTrue(entry.isDirectory, entry.name)
                    assertEquals(0x10, entry.windowsAttributes)
                    continue
                }
                assertEquals(ArchiveTime(1_600_000_000L + 3602L * i, 1_234_500), entry.lastModified, "time of ${entry.name}")
                assertEquals(ArchiveTime(1_600_000_100L + i), entry.lastAccessed)
                assertEquals(ArchiveTime(1_500_000_000L + i), entry.created)
                assertEquals(0x80, entry.windowsAttributes, "a file without attributes is NORMAL")
            }
            assertEquals(ArchiveFormat.WIM, ArchiveKodec.sniff(wim))
            ArchiveKodec.open(wim).use { assertEquals(8, it.entries().size) }
        }
    }

    /** Identical data is stored once, given as bytes or streamed, and both give the same bytes. */
    @Feature("wim", "write")
    @Test
    fun duplicatesAreStoredOnce() {
        for ((label, options) in variants) {
            val given = WimWriter.writeEntries(entries(), options)
            val streamed = WimWriter.writeEntries(entries(streamed = true), options)
            assertContentEquals(given, streamed, label)
            val read = read(given).associate { it.first.name to it.first }
            assertEquals(read.getValue("readme.txt").dataOffset, read.getValue("docs/copy of readme.txt").dataOffset, label)
        }
        // A streamed duplicate written last is cut off the end.
        val last = listOf(EntrySpec.file("a", noise(50_000)), EntrySpec("b") { data(ByteSource.of(noise(50_000)), 50_000) })
        val sink = ByteArrayRandomAccessSink()
        val size = WimWriter.writeEntries(last, sink)
        val bytes = sink.toByteArray()
        assertEquals(size, bytes.size.toLong())
        assertContentEquals(WimWriter.writeEntries(last.map { EntrySpec.file(it.name, noise(50_000)) }), bytes)
        assertEquals(2, read(bytes).size)
    }

    @Feature("wim", "write-images")
    @Test
    fun imagesAreListedByIndex() {
        val images = listOf(
            WimWriter.Image(entries(), "one", "first"),
            WimWriter.Image(listOf(EntrySpec.file("readme.txt", files[0].second), EntrySpec.file("other.txt", "x".encodeToByteArray())), "two"),
            WimWriter.Image(emptyList()),
        )
        val wim = WimWriter.writeImages(images)
        val read = read(wim)
        assertFiles(read, "image 1", "1/")
        val names = read.map { it.first.name }
        assertTrue("1/" in names && "2/" in names && "3/" in names, "$names")
        assertEquals(listOf("2/readme.txt", "2/other.txt"), names.filter { it.startsWith("2/") && it != "2/" })
        assertEquals(listOf("3/"), names.filter { it.startsWith("3/") })
        val byName = read.associate { it.first.name to it.first }
        assertEquals(byName.getValue("1/readme.txt").dataOffset, byName.getValue("2/readme.txt").dataOffset, "shared between images")
        // The XML data names each image.
        val xml = xmlOf(wim)
        assertTrue("<IMAGE INDEX=\"2\">" in xml && "<NAME>two</NAME>" in xml && "<DESCRIPTION>first</DESCRIPTION>" in xml, xml)
        assertFailsWith<ArchiveFormatException> { WimWriter.writeImages(listOf(WimWriter.Image(emptyList(), "x"), WimWriter.Image(emptyList(), "x"))) }
        assertFailsWith<ArchiveFormatException> { WimWriter.writeImages(emptyList()) }
    }

    @Feature("wim", "write-streams-links")
    @Test
    fun streamsAndHardLinks() {
        val entries = listOf(
            EntrySpec.file("a.txt", "main".encodeToByteArray()) { windowsAttributes = 0x21 },
            EntrySpec.directory("dir/") { windowsAttributes = 0x12 },
            EntrySpec.file("a.txt:Zone.Identifier", "zone".encodeToByteArray()),
            EntrySpec.file("dir:meta", "on a directory".encodeToByteArray()),
            EntrySpec.file("a.txt:empty", ByteArray(0)),
            EntrySpec.hardLink("dir/link", "a.txt"),
            EntrySpec.file("dir/plain", "main".encodeToByteArray()),
        )
        val read = read(WimWriter.writeEntries(entries))
        val byName = read.associate { it.first.name to it }
        assertEquals(listOf("a.txt", "a.txt:Zone.Identifier", "a.txt:empty", "dir/", "dir:meta", "dir/link", "dir/link:Zone.Identifier", "dir/link:empty", "dir/plain"),
            read.map { it.first.name })
        assertEquals("zone", byName.getValue("a.txt:Zone.Identifier").second.decodeToString())
        assertEquals("a.txt", byName.getValue("a.txt:Zone.Identifier").first.streamOf)
        assertEquals("on a directory", byName.getValue("dir:meta").second.decodeToString())
        assertEquals("dir/", byName.getValue("dir:meta").first.streamOf)
        assertEquals(0, byName.getValue("a.txt:empty").second.size)
        assertEquals("main", byName.getValue("dir/link").second.decodeToString())
        assertEquals(0x21, byName.getValue("dir/link").first.windowsAttributes, "a link shares its target's attributes")
        assertEquals(0x12, byName.getValue("dir/").first.windowsAttributes)
        assertEquals(byName.getValue("a.txt").first.dataOffset, byName.getValue("dir/plain").first.dataOffset)
    }

    /** The same entries and options give the same bytes on every platform (D4); a given GUID is used as is. */
    @Test
    fun outputIsDeterministic() {
        val results = variants.mapValues { (_, options) ->
            val wim = WimWriter.writeEntries(entries(), options)
            assertContentEquals(wim, WimWriter.writeEntries(entries(), options))
            "${wim.size}:${Crc32.of(wim).toString(16)}"
        }
        println("WIM golden: $results")
        assertEquals(GOLDEN, results)
        val guid = ByteArray(16) { (it + 1).toByte() }
        val wim = WimWriter.writeEntries(entries(), WimWriter.Options { this.guid = guid })
        assertContentEquals(guid, wim.copyOfRange(24, 40))
        assertNotEquals(wim.copyOfRange(24, 40).toList(), WimWriter.writeEntries(entries()).copyOfRange(24, 40).toList())
    }

    @Test
    fun whatAWimCannotHoldIsRefused() {
        fun write(vararg entries: EntrySpec, strict: Boolean = false) =
            WimWriter.writeEntries(entries.toList(), options = ArchiveWriteOptions { this.strict = strict })
        assertFailsWith<ArchiveUnsupportedException> { write(EntrySpec.symbolicLink("l", "t")) }
        assertFailsWith<ArchiveFormatException> { write(EntrySpec("f") { type = EntryType.FIFO }) }
        for (name in listOf("/abs", "a//b", "a/../b", "./a", "a\\b", "x\u0000y", "a:b/c", ":s", "f:", "f:a:b")) {
            assertFailsWith<ArchiveFormatException>(name) { write(EntrySpec.file(name, ByteArray(1))) }
        }
        assertFailsWith<ArchiveFormatException>("twice") { write(EntrySpec.file("a", ByteArray(1)), EntrySpec.file("a", ByteArray(2))) }
        assertFailsWith<ArchiveFormatException>("under a file") { write(EntrySpec.file("a", ByteArray(1)), EntrySpec.file("a/b", ByteArray(2))) }
        assertFailsWith<ArchiveFormatException>("stream without file") { write(EntrySpec.file("a:s", ByteArray(1))) }
        assertFailsWith<ArchiveFormatException>("stream twice") { write(EntrySpec.file("a", ByteArray(1)), EntrySpec.file("a:s", ByteArray(1)), EntrySpec.file("a:s", ByteArray(1))) }
        assertFailsWith<ArchiveFormatException>("link without target") { write(EntrySpec.hardLink("l", "nothing")) }
        assertFailsWith<ArchiveFormatException>("link to a directory") { write(EntrySpec.directory("d"), EntrySpec.hardLink("l", "d")) }
        assertFailsWith<ArchiveFormatException>("stream on a link") {
            write(EntrySpec.file("a", ByteArray(1)), EntrySpec.hardLink("l", "a"), EntrySpec.file("l:s", ByteArray(1)))
        }
        // A directory named again after it was implied takes its metadata.
        val implied = read(write(EntrySpec.file("d/f", ByteArray(1)), EntrySpec.directory("d/") { windowsAttributes = 0x02 }))
        assertEquals(0x12, implied.first { it.first.name == "d/" }.first.windowsAttributes)
        // Strict writing refuses what a WIM drops; without it they are dropped.
        val dropped = listOf<EntrySpec.Builder.() -> Unit>(
            { mode = 0x1A4 }, { uid = 1 }, { ownerName = "u" }, { statusChanged = ArchiveTime(5) },
            { xattrs = mapOf("user.a" to byteArrayOf(1)) }, { comment = "c" }, { windowsAttributes = 0x400 },
        )
        for (configure in dropped) {
            val entry = EntrySpec("f") { data(ByteArray(3)); configure() }
            assertFailsWith<ArchiveFormatException> { write(entry, strict = true) }
            assertEquals(0x80, read(write(entry)).single().first.windowsAttributes)
        }
        write(EntrySpec("f") { data(ByteArray(3)); lastAccessed = ArchiveTime(5); created = ArchiveTime(5); windowsAttributes = 0x27 }, strict = true)
        assertFailsWith<ArchiveFormatException> {
            WimWriter.writeEntries(emptyList(), options = ArchiveWriteOptions { strict = true; comment = "c" })
        }
        // Methods: STORE or the WIM's own.
        assertFailsWith<ArchiveUnsupportedException> { write(EntrySpec.file("f", ByteArray(1)) { method = CodecId.BZIP2 }) }
        assertFailsWith<ArchiveUnsupportedException> { write(EntrySpec.file("f", ByteArray(1)) { method = CodecId.XPRESS_HUFFMAN }) }
        assertFailsWith<IllegalArgumentException> { write(EntrySpec.file("f", ByteArray(1)) { method = CodecId.STORE; options = LevelOptions(1) }) }
        val stored = write(EntrySpec.file("f", files[0].second) { method = CodecId.STORE }, EntrySpec.file("g", files[2].second) { method = CodecId.LZX; options = LevelOptions(90) })
        val listed = read(stored)
        assertEquals(CodecId.STORE, listed[0].first.codec)
        assertEquals(files[0].second.size.toLong(), listed[0].first.compressedSize)
        assertContentEquals(files[2].second, listed[1].second)
        // Data that ends early or runs past its size.
        assertFailsWith<ArchiveFormatException> { write(EntrySpec("f") { data(ByteSource.of(ByteArray(10)), 11) }) }
        assertFailsWith<ArchiveFormatException> { write(EntrySpec("f") { data(ByteSource.of(ByteArray(10)), 9) }) }
        // Options out of range.
        assertFailsWith<IllegalArgumentException> { WimWriter.Options { compression = CodecId.LZMA } }
        assertFailsWith<IllegalArgumentException> { WimWriter.Options { chunkSize = 1 shl 14 } }
        assertFailsWith<IllegalArgumentException> { WimWriter.Options { compression = CodecId.XPRESS_HUFFMAN; chunkSize = 1 shl 17 } }
        assertFailsWith<IllegalArgumentException> { WimWriter.Options { level = 0 } }
        assertFailsWith<IllegalArgumentException> { WimWriter.Options { guid = ByteArray(15) } }
        // No entries: an image with only its root.
        assertEquals(0, read(write()).size)
    }

    /** The XML data, the last resource, as text. */
    private fun xmlOf(wim: ByteArray): String {
        fun u64(at: Int): Long = (0 until 8).fold(0L) { v, i -> v or ((wim[at + i].toLong() and 0xFF) shl (8 * i)) }
        val offset = u64(72 + 8).toInt()
        val size = u64(72 + 16).toInt()
        return CharArray((size - 2) / 2) { ((wim[offset + 2 + 2 * it].toInt() and 0xFF) or ((wim[offset + 3 + 2 * it].toInt() and 0xFF) shl 8)).toChar() }.concatToString()
    }

    private companion object {
        fun noise(size: Int): ByteArray {
            var x = 31
            return ByteArray(size) { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); x.toByte() }
        }

        /** Size and CRC-32 of each WIM, the same on every platform (design/stage-6-symmetry.md, D4). */
        val GOLDEN = mapOf(
            "store" to "141336:74b1304",
            "lzx" to "27210:d9aff7e4",
            "lzx-21" to "27708:b595428",
            "xpress" to "30425:2e01d171",
            "xpress-12" to "40992:47fe0814",
        )
    }
}
