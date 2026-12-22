package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.ar.ArWriteOptions
import io.github.yuroyami.archivekodec.archive.tar.TarWriteOptions
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.ar.ArReader
import io.github.yuroyami.archivekodec.archive.ar.ArWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The entry model on write: EntrySpec, pax TAR and ar with symbol indexes. */
class EntrySpecWriterTest {
    private val text = "The pax writer keeps what ustar cannot hold.\n".repeat(40).encodeToByteArray()
    private val longName = "deep/" + "d".repeat(120) + "/" + "f".repeat(120) + ".txt"
    private val sparse = ByteArray(300_000).also { it.fill(7, 0, 1000); it.fill(9, 200_000, 200_100) }

    private fun sha256(bytes: ByteArray): String = Sha256().apply { update(bytes) }.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun entries(): List<EntrySpec> = listOf(
        EntrySpec.directory("t") { mode = 0x1C0; lastModified = ArchiveTime(1_700_000_000, 500_000_000) },
        EntrySpec.file("t/a.txt", text) {
            uid = 3_000_000; gid = 4_000_000; ownerName = "o".repeat(40); groupName = "staff"
            lastModified = ArchiveTime(-2, 500_000_000); lastAccessed = ArchiveTime(1_700_000_001); statusChanged = ArchiveTime(1_700_000_002, 7)
            created = ArchiveTime(1_600_000_000)
            xattrs = linkedMapOf("user.comment" to "hi".encodeToByteArray(), "user.bin" to byteArrayOf(0, 10, 61, -1))
            comment = "a note"
        },
        EntrySpec.file("t/$longName", text),
        EntrySpec.symbolicLink("t/link", "a.txt"),
        EntrySpec.symbolicLink("t/longlink", longName),
        EntrySpec.hardLink("t/hard", "t/a.txt"),
        EntrySpec("t/fifo") { type = EntryType.FIFO },
        EntrySpec("t/chr") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3 },
        EntrySpec("t/blk") { type = EntryType.BLOCK_DEVICE; deviceMajor = 3_000_000; deviceMinor = 1 },
        EntrySpec("t/sparse.bin") { data(sparse); holes = listOf(EntrySpec.Hole(1000, 199_000), EntrySpec.Hole(200_100, sparse.size - 200_100L)) },
        EntrySpec("t/streamed.bin") { data(ByteSource.of(text), text.size.toLong()) },
    )

    private fun streamed(entries: List<EntrySpec>): ByteArray {
        val out = ByteArrayBuilder(1 shl 16)
        TarStreamWriter(ByteSink { b, o, l -> out.append(b, o, l) }).apply { entries.forEach { put(it) }; finish() }
        return out.takeByteArray()
    }

    @Test
    @Feature("tar", "write-pax")
    @Feature("tar", "write-links")
    @Feature("tar", "write-devices")
    @Feature("tar", "write-sparse")
    fun paxRoundTripsThroughTheReader() {
        for (tar in listOf(TarWriter.write(entries()), streamed(entries()))) {
            TarReader(ByteArrayRandomAccessSource(tar)).use { reader ->
                val listed = reader.entries().associateBy { it.name }
                assertEquals(listOf("t/", "t/a.txt", "t/$longName", "t/link", "t/longlink", "t/hard", "t/fifo", "t/chr", "t/blk", "t/sparse.bin", "t/streamed.bin"),
                    reader.entries().map { it.name })
                val dir = listed.getValue("t/")
                assertEquals(EntryType.DIRECTORY, dir.type)
                assertEquals(ArchiveTime(1_700_000_000, 500_000_000), dir.lastModified)
                assertEquals(0x41C0, dir.unixMode)
                val a = listed.getValue("t/a.txt")
                assertEquals(3_000_000L, a.uid); assertEquals(4_000_000L, a.gid)
                assertEquals("o".repeat(40), a.ownerName); assertEquals("staff", a.groupName)
                assertEquals(ArchiveTime(-2, 500_000_000), a.lastModified)
                assertEquals(ArchiveTime(1_700_000_001), a.lastAccessed)
                assertEquals(ArchiveTime(1_700_000_002, 7), a.statusChanged)
                assertEquals(listOf("user.comment", "user.bin"), a.xattrs.keys.toList())
                assertContentEquals(byteArrayOf(0, 10, 61, -1), a.xattrs.getValue("user.bin"))
                assertContentEquals(text, reader.read(a))
                assertContentEquals(text, reader.read(listed.getValue("t/$longName")))
                assertEquals("a.txt", listed.getValue("t/link").linkTarget)
                assertEquals(longName, listed.getValue("t/longlink").linkTarget)
                assertEquals(EntryType.HARD_LINK, listed.getValue("t/hard").type)
                assertEquals("t/a.txt", listed.getValue("t/hard").linkTarget)
                assertEquals(EntryType.FIFO, listed.getValue("t/fifo").type)
                assertEquals(EntryType.CHARACTER_DEVICE, listed.getValue("t/chr").type)
                assertEquals(1L to 3L, listed.getValue("t/chr").let { it.deviceMajor to it.deviceMinor })
                // Past seven octal digits: GNU's base-256 form.
                assertEquals(3_000_000L, listed.getValue("t/blk").deviceMajor)
                val holes = listed.getValue("t/sparse.bin")
                assertEquals(sparse.size.toLong(), holes.size)
                assertContentEquals(sparse, reader.read(holes))
                assertContentEquals(text, reader.read(listed.getValue("t/streamed.bin")))
            }
        }
        // The buffered and the streaming writer write the same bytes, pinned (D4).
        assertContentEquals(TarWriter.write(entries()), streamed(entries()))
        assertEquals(TAR_GOLDEN, sha256(TarWriter.write(entries())))
    }

    @Test
    @Feature("tar", "write-sparse")
    fun aSparseFileStoresOnlyItsData() {
        val tar = TarWriter.write(listOf(EntrySpec("s") { data(sparse); holes = listOf(EntrySpec.Hole(1000, 199_000), EntrySpec.Hole(200_100, sparse.size - 200_100L)) }))
        assertTrue(tar.size < 8 * 1024, "${tar.size} bytes")
        // A hole must hold zeros.
        assertFailsWith<ArchiveFormatException> {
            TarWriter.write(listOf(EntrySpec("s") { data(ByteArray(300_000) { 1 }); holes = listOf(EntrySpec.Hole(1024, 2048)) }))
        }
    }

    @Test
    @Feature("tar", "write-pax")
    fun strictRefusesWhatTarDrops() {
        val entry = EntrySpec.file("a", text) { windowsAttributes = 0x20 }
        TarWriter.write(listOf(entry))
        assertFailsWith<ArchiveFormatException> { TarWriter.write(listOf(entry), TarWriteOptions { strict = true }) }
        assertFailsWith<ArchiveFormatException> { TarWriter.write(listOf(EntrySpec("s") { type = EntryType.SOCKET })) }
        assertFailsWith<ArchiveFormatException> { TarWriter.write(listOf(EntrySpec("a") { data(ByteSource.of(text), text.size + 1L) })) }
        assertFailsWith<ArchiveFormatException> { TarWriter.write(listOf(EntrySpec("a") { data(ByteSource.of(text), text.size - 1L) })) }
        // A refused put leaves the stream writer usable, and the archive as it was.
        val out = ByteArrayBuilder(4096)
        val writer = TarStreamWriter(ByteSink { b, o, l -> out.append(b, o, l) }, TarWriteOptions { strict = true })
        assertFailsWith<ArchiveFormatException> { writer.put(entry) }
        writer.put(EntrySpec.file("b", text))
        writer.finish()
        assertEquals(listOf("b"), TarReader(ByteArrayRandomAccessSource(out.takeByteArray())).use { r -> r.entries().map { it.name } })
    }

    @Test
    fun entrySpecChecksItsSettings() {
        assertFailsWith<IllegalArgumentException> { EntrySpec("") {} }
        assertFailsWith<IllegalArgumentException> { EntrySpec("d") { type = EntryType.DIRECTORY; data(text) } }
        assertFailsWith<IllegalArgumentException> { EntrySpec("l") { type = EntryType.SYMBOLIC_LINK } }
        assertFailsWith<IllegalArgumentException> { EntrySpec.file("f", text) { linkTarget = "x" } }
        assertFailsWith<IllegalArgumentException> { EntrySpec.file("f", text) { deviceMajor = 1 } }
        assertFailsWith<IllegalArgumentException> { EntrySpec.file("f", text) { mode = 0x1000 } }
        assertFailsWith<IllegalArgumentException> { EntrySpec.file("f", text) { holes = listOf(EntrySpec.Hole(10, 5), EntrySpec.Hole(12, 1)) } }
        assertFailsWith<IllegalArgumentException> { EntrySpec.file("f", text) { holes = listOf(EntrySpec.Hole(10, text.size.toLong())) } }
        assertFailsWith<IllegalArgumentException> { EntrySpec.file("f", text) { options = io.github.yuroyami.archivekodec.codec.LevelOptions(1) } }
        val bytes = text.copyOf()
        val spec = EntrySpec.file("f", bytes) { method = CodecId.STORE }
        bytes.fill(0)
        assertContentEquals(text, spec.data)
        val once = EntrySpec("s") { data(ByteSource.of(text), text.size.toLong()) }
        once.openData()
        assertFailsWith<IllegalStateException> { once.openData() }
    }

    @Test
    @Feature("ar", "write-symbols")
    fun gnuAndBsdSymbolIndexes() {
        val members = listOf(
            plainFile("one.o", ByteArray(11) { 1 }),
            plainFile("a_member_name_past_sixteen_bytes.o", ByteArray(20) { 2 }),
        )
        val indexed = ArWriteOptions { symbols = mapOf("one.o" to listOf("zeta", "alpha"), "a_member_name_past_sixteen_bytes.o" to listOf("beta")) }
        val gnu = ArWriter.write(members, indexed)
        // "/" first: 3 symbols, each its member header's offset (big-endian), then the names.
        assertEquals("!<arch>\n/ ", gnu.copyOfRange(0, 10).decodeToString())
        val count = (gnu[68].toInt() and 0xFF shl 24) or (gnu[69].toInt() and 0xFF shl 16) or (gnu[70].toInt() and 0xFF shl 8) or (gnu[71].toInt() and 0xFF)
        assertEquals(3, count)
        val offsets = (0 until 3).map { i -> (0 until 4).fold(0) { acc, k -> (acc shl 8) or (gnu[72 + 4 * i + k].toInt() and 0xFF) } }
        assertEquals("one.o/", gnu.copyOfRange(offsets[0], offsets[0] + 6).decodeToString())
        assertEquals(offsets[0], offsets[1])
        assertEquals("/0 ", gnu.copyOfRange(offsets[2], offsets[2] + 3).decodeToString())
        val bsd = ArWriter.write(members, indexed.copy { nameStyle = ArWriter.NameStyle.BSD })
        assertEquals("#1/20 ", bsd.copyOfRange(8, 14).decodeToString())
        assertEquals("__.SYMDEF SORTED", bsd.copyOfRange(68, 84).decodeToString())
        for (archive in listOf(gnu, bsd)) {
            ArReader(ByteArrayRandomAccessSource(archive)).use { reader ->
                assertEquals(members.map { it.name }, reader.entries().map { it.name })
                assertContentEquals(members[1].data!!, reader.read(reader.entries()[1]))
            }
        }
        assertEquals(AR_GOLDEN, sha256(gnu) + " " + sha256(bsd))
        assertTrue(ArWriter.write(members).size < gnu.size)
    }

    @Test
    @Feature("ar", "write-thin")
    fun thinArchivesNameTheirMembers() {
        val objectFile = ByteArray(1232) { it.toByte() }
        val data = "second member data\n".encodeToByteArray()
        val thin = ArWriter.write(
            listOf(plainFile("member.o", objectFile), plainFile("sub/data.txt", data)),
            ArWriteOptions { thin = true; symbols = mapOf("member.o" to listOf("archive_probe")) },
        )
        assertEquals("!<thin>\n", thin.copyOf(8).decodeToString())
        val files = mapOf("member.o" to objectFile, "sub/data.txt" to data)
        ArReader(ByteArrayRandomAccessSource(thin), ArchiveNameDecoder.UTF8, io.github.yuroyami.archivekodec.security.ArchiveLimits.DEFAULT,
            ExternalMemberResolver { files[it] }).use { reader ->
            assertEquals(listOf("member.o", "sub/data.txt"), reader.entries().map { it.name })
            assertEquals(listOf(1232L, 19L), reader.entries().map { it.size })
            assertContentEquals(data, reader.read(reader.entries()[1]))
        }
        assertFailsWith<ArchiveFormatException> { ArWriter.write(listOf(plainFile("../x", data)), ArWriteOptions { this.thin = true }) }
        assertFailsWith<ArchiveFormatException> { ArWriter.write(listOf(plainFile("/x", data)), ArWriteOptions { this.thin = true }) }
    }

    @Test
    @Feature("ar", "write")
    fun arTakesEntrySpecs() {
        val ar = ArWriter.write(listOf(EntrySpec.file("x.o", text) { lastModified = ArchiveTime(1_700_000_000, 9); uid = 1000; mode = 0x1ED }))
        ArReader(ByteArrayRandomAccessSource(ar)).use { reader ->
            val entry = reader.entries().single()
            assertEquals(1_700_000_000L, entry.lastModifiedEpochSeconds)
            assertEquals(0x81ED, entry.unixMode)
            assertContentEquals(text, reader.read(entry))
        }
        assertFailsWith<ArchiveFormatException> { ArWriter.write(listOf(EntrySpec.directory("d"))) }
        assertFailsWith<ArchiveFormatException> {
            ArWriter.write(listOf(EntrySpec.file("x.o", text) { ownerName = "me" }), ArWriteOptions { strict = true })
        }
    }

    @Test
    @Feature("cpio", "write-entries")
    fun cpioTakesEntrySpecs() {
        val cpio = CpioWriter.write(listOf(
            EntrySpec.directory("d/"),
            EntrySpec.file("d/a.txt", text) { mode = 0x1ED; lastModified = ArchiveTime(1_700_000_000) },
            EntrySpec.symbolicLink("d/l", "a.txt"),
            EntrySpec.hardLink("d/h", "d/a.txt"),
            EntrySpec("d/p") { type = EntryType.FIFO },
            EntrySpec("d/c") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 4; deviceMinor = 64 },
        ))
        CpioReader(ByteArrayRandomAccessSource(cpio)).use { reader ->
            val listed = reader.entries()
            assertEquals(listOf("d", "d/a.txt", "d/l", "d/h", "d/p", "d/c"), listed.map { it.name })
            assertEquals(listOf(EntryType.DIRECTORY, EntryType.FILE, EntryType.SYMBOLIC_LINK), listed.take(3).map { it.type })
            assertEquals(0x81ED, listed[1].unixMode)
            assertContentEquals(text, reader.read(listed[1]))
            assertEquals("a.txt", reader.read(listed[2]).decodeToString())
            assertEquals(EntryType.FIFO, listed[4].type)
            assertEquals(4L to 64L, listed[5].deviceMajor to listed[5].deviceMinor)
        }
        assertFailsWith<ArchiveFormatException> { CpioWriter.write(listOf(EntrySpec.hardLink("h", "missing"))) }
    }

    private companion object {
        const val TAR_GOLDEN = "494f4bd95e14083c2b3721ebf1dba55a264a1b507089f179a3490ecdc75ea6e8"
        const val AR_GOLDEN = "1391c45c7eea61cd66914ebf8ad668ece1dced64b0c4c9bb8c85209112ae2a9e f474a04aca4399cb11d8bf22786d3d553c0107dc48c0483865498c9832c29391"
    }
}
