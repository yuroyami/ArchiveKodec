package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriteOptions
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.ArchivePathException
import io.github.yuroyami.archivekodec.Feature

/** Lists names as stored, so tests can check raw-name preservation for PathGuard. */
private val RAW_NAMES = ArchiveLimits.DEFAULT

class CpioWriterTest {
    private val dialects = listOf(CpioWriter.Dialect.NEWC, CpioWriter.Dialect.CRC)

    private fun read(bytes: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): Pair<List<ArchiveEntry>, List<ByteArray>> {
        val reader = CpioReader(ByteArrayRandomAccessSource(bytes), limits)
        try {
            val entries = reader.entries()
            return entries to entries.map { reader.read(it) }
        } finally {
            reader.close()
        }
    }

    private fun field(bytes: ByteArray, header: Int, index: Int): Long =
        bytes.decodeToString(header + 6 + index * 8, header + 14 + index * 8).toLong(16)

    @Test
    fun emptyArchivesContainOnlyThePaddedTrailer() {
        for (dialect in dialects) {
            val bytes = CpioWriter.write(emptyList(), CpioWriteOptions { this.dialect = dialect })
            assertEquals(124, bytes.size)
            assertEquals(if (dialect == CpioWriter.Dialect.NEWC) "070701" else "070702", bytes.decodeToString(0, 6))
            assertEquals(0L, field(bytes, 0, 6))
            assertEquals(11L, field(bytes, 0, 11))
            assertEquals(0L, field(bytes, 0, 12))
            assertEquals("TRAILER!!!", bytes.decodeToString(110, 120))
            assertContentEquals(ByteArray(4), bytes.copyOfRange(120, 124))
            assertTrue(read(bytes).first.isEmpty())
        }
        assertContentEquals(CpioWriter.write(emptyList(), CpioWriteOptions { dialect = CpioWriter.Dialect.NEWC }), CpioWriter.write(emptyList()))
    }

    @Feature("cpio", "write")
    @Test
    fun headersKeepAllThirteenFieldsInOrderWithoutSignedTruncation() {
        val file = plainFile("x", byteArrayOf(0, -1, -128, 1)) {
            mode = 0xfff
            uid = 0xffffffffL
            gid = 0x89abcdefL
            modificationTime = 0xffffffffL
        }
        val device = EntrySpec("d") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 0xffffffffL; deviceMinor = 0xfedcba98L }
        for (dialect in dialects) {
            val bytes = CpioWriter.write(listOf(file, device), CpioWriteOptions { this.dialect = dialect })
            val sum = if (dialect == CpioWriter.Dialect.CRC) 384L else 0L
            assertEquals(listOf(1, 0x8fffL, 0xffffffffL, 0x89abcdefL, 1, 0xffffffffL, 4, 0, 0, 0, 0, 2, sum), (0..12).map { field(bytes, 0, it) })
            assertEquals("0000000100008fff", bytes.decodeToString(6, 22))
            assertEquals(listOf(2, 0x21a4L, 0, 0, 1, 0, 0, 0, 0, 0xffffffffL, 0xfedcba98L, 2, 0), (0..12).map { field(bytes, 116, it) })
            assertContentEquals(file.data!!, read(bytes).second.first())
        }
    }

    @Feature("cpio", "write")
    @Test
    fun everyNameAndBodyRemainderUsesZeroPaddingAtFourByteBoundaries() {
        val files = (1..8).flatMap { nameLength -> (0..7).map { bodyLength ->
            plainFile("雪" + "n".repeat(nameLength), ByteArray(bodyLength) { (it + 1).toByte() })
        } }
        for (dialect in dialects) {
            val bytes = CpioWriter.write(files, CpioWriteOptions { this.dialect = dialect })
            var at = 0
            for (file in files) {
                assertEquals(0, at % 4)
                val name = file.name.encodeToByteArray()
                assertEquals(name.size + 1L, field(bytes, at, 11))
                assertContentEquals(name, bytes.copyOfRange(at + 110, at + 110 + name.size))
                var dataAt = at + 110 + name.size
                assertEquals(0, bytes[dataAt++].toInt())
                while (dataAt % 4 != 0) assertEquals(0, bytes[dataAt++].toInt())
                assertContentEquals(file.data!!, bytes.copyOfRange(dataAt, dataAt + file.data!!.size))
                at = dataAt + file.data!!.size
                while (at % 4 != 0) assertEquals(0, bytes[at++].toInt())
            }
            assertEquals("TRAILER!!!", bytes.decodeToString(at + 110, at + 120))
            assertEquals(at + 124, bytes.size)
            val (entries, bodies) = read(bytes)
            assertEquals(files.map { it.name }, entries.map { it.name })
            files.forEachIndexed { index, file -> assertContentEquals(file.data!!, bodies[index]) }
        }
    }

    @Feature("cpio", "crc")
    @Test
    fun crcChecksumsCoverUnsignedDataAndDetectCorruption() {
        val bytes = CpioWriter.write(listOf(plainFile("data", byteArrayOf(-1, -128, 0, 1))), CpioWriteOptions { dialect = CpioWriter.Dialect.CRC })
        val dataAt = read(bytes).first.single().dataOffset.toInt()
        assertEquals(384L, field(bytes, 0, 12))
        bytes[dataAt] = 0
        val failure = assertFailsWith<ArchiveFormatException> { read(bytes) }
        assertEquals("data", failure.entryName)
        assertTrue(failure.message!!.contains("checksum"))
    }

    @Test
    fun directoriesSymlinksAndHardLinksKeepTheirTypesAndBodies() {
        val payload = "linked data".encodeToByteArray()
        val files = listOf(
            EntrySpec.directory("dir"),
            EntrySpec.file("dir/file", payload),
            EntrySpec.hardLink("dir/alias", "dir/file"),
            EntrySpec.symbolicLink("dir/symlink", "file"),
            EntrySpec.hardLink("dir/symlink2", "dir/symlink"),
        )
        for (dialect in dialects) {
            val bytes = CpioWriter.write(files, CpioWriteOptions { this.dialect = dialect })
            val (entries, bodies) = read(bytes)
            assertEquals(listOf(true, false, false, false, false), entries.map { it.isDirectory })
            assertContentEquals(byteArrayOf(), bodies[0])
            assertContentEquals(payload, bodies[1])
            assertContentEquals(payload, bodies[2])
            // Every name of a symbolic link holds its target, as GNU cpio writes it.
            assertEquals(listOf("file", "file"), bodies.drop(3).map { it.decodeToString() })
            val out = ByteArrayBuilder(256)
            assertEquals(bytes.size.toLong(), CpioWriter.write(files, { b, o, n -> out.append(b, o, n) }, CpioWriteOptions { this.dialect = dialect }))
            assertContentEquals(bytes, out.takeByteArray())
        }
        assertFailsWith<ArchiveFormatException> { CpioStreamWriter { _, _, _ -> error("nothing may be written") }.put(files[2]) }
    }

    @Test
    fun metadataThatFitsNoFieldIsRefused() {
        val refused = listOf<EntryFields.() -> Unit>({ uid = 0x100000000L }, { gid = 0x100000000L }, { modificationTime = -1 }, { modificationTime = 0x100000000L })
        for (fields in refused) assertFailsWith<ArchiveFormatException> { CpioWriter.write(listOf(plainFile("x", byteArrayOf(), fields))) }
    }

    @Test
    fun namesAreValidatedWithoutRewritingTheirSpellingOrRemovingDuplicates() {
        for (name in listOf("TRAILER!!!", "a\u0000b", "\uD800", "\uDC00")) {
            val failure = assertFailsWith<ArchiveFormatException> {
                CpioWriter.write(listOf(plainFile(name, byteArrayOf())))
            }
            assertEquals(name, failure.entryName)
        }
        val names = listOf(".", "./a", "a/b", "雪", "same", "same")
        val files = names.map { plainFile(it, byteArrayOf()) }
        assertEquals(names, read(CpioWriter.write(files), RAW_NAMES).first.map { it.name })
        // A regular file named "." names no path, so a strict listing refuses it.
        val strict = CpioReader(ByteArrayRandomAccessSource(CpioWriter.write(files)), ArchiveOpenOptions { rejectUnsafeNames = true })
        assertEquals(".", assertFailsWith<ArchivePathException> { strict.entries() }.entryName)
    }

    @Test
    fun anImpossibleHeaderCountFailsBeforeTraversingTheList() {
        val files = object : AbstractList<EntrySpec>() {
            override val size: Int = 50_000_000
            override fun get(index: Int): EntrySpec = error("must reject before reading members")
        }
        assertFailsWith<ArchiveSizeException> { CpioWriter.write(files) }
    }

    @Feature("cpio", "write")
    @Test
    fun odcRoundTripsAndRefusesValuesItsFieldsCannotHold() {
        val files = listOf(
            plainFile("dir", ByteArray(0)) { mode = 0x41ed },
            plainFile("dir/odd.txt", "odd".encodeToByteArray()) { modificationTime = 1714979289; mode = 0x81a0 },
            plainFile("link", "dir/odd.txt".encodeToByteArray()) { mode = 0xa1ff },
        )
        val odc = CpioWriter.write(files, CpioWriteOptions { dialect = CpioWriter.Dialect.ODC })
        assertEquals("070707", odc.copyOf(6).decodeToString())
        // 76-byte headers, names with their NUL, data, no padding; then the trailer.
        assertEquals(3 * 76L + 4 + 12 + 5 + 3 + 11 + 76 + 11, odc.size.toLong())
        CpioReader(ByteArrayRandomAccessSource(odc)).use { reader ->
            val entries = reader.entries()
            assertEquals(listOf("dir", "dir/odd.txt", "link"), entries.map { it.name })
            assertTrue(entries[0].isDirectory)
            assertEquals(1714979289L, entries[1].lastModifiedEpochSeconds)
            assertEquals(0x81a0, entries[1].unixMode)
            assertContentEquals("odd".encodeToByteArray(), reader.read(entries[1]))
            assertContentEquals("dir/odd.txt".encodeToByteArray(), reader.read(entries[2]))
        }
        val options = CpioWriteOptions { dialect = CpioWriter.Dialect.ODC }
        assertFailsWith<ArchiveFormatException> { CpioWriter.write(listOf(plainFile("big-uid", ByteArray(0)) { uid = 1L shl 18 }), options) }
        assertFailsWith<ArchiveFormatException> { CpioWriter.write(listOf(EntrySpec("dev") { type = EntryType.BLOCK_DEVICE; deviceMajor = 256 }), options) }
    }

    @Test
    fun aLinkToItsOwnNameEnds() {
        // The link names the file listed before it, not itself, though the map ends on the link.
        val bytes = CpioWriter.write(listOf(EntrySpec.file("x", "data".encodeToByteArray()), EntrySpec.hardLink("x", "x")))
        CpioReader(ByteArrayRandomAccessSource(bytes)).use { reader -> assertEquals(2, reader.entries().size) }
    }
}
