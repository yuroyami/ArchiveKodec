package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamSink
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamVisitor
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriteOptions
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.StreamParity
import io.github.yuroyami.archivekodec.security.ArchivePathException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** CpioStreamWriter and CpioStreamReader against CpioWriter, CpioReader and GNU cpio. */
class CpioStreamTest {
    // GNU cpio 2.15: `find . | sort | cpio -o -H bin` over a directory, a file of odd size, a
    // symbolic link and a 300-byte file in a subdirectory; padded to a 512-byte block.
    private val gnuBinary = Base64.decode(
        "x3EAAAAA7UEAAAAAAgAAAFNlAPECAAAAAAAuAMdxAAABAKSBAAAAAAEAAABTZQDxBgAAAAUAYS50eHQAb2RkLgoAx3EAAAIA/6EA" +
        "AAAAAQAAAP9qwC8FAAAABQBsaW5rAABhLnR4dADHcQAAAwDtQQAAAAACAAAAU2UA8QQAAAAAAHN1YgDHcQAABACkgQAAAAABAAAA" +
        "U2UA8QoAAAAsAXN1Yi9iLmJpbgB4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4" +
        "eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4" +
        "eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4" +
        "eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4" +
        "eHh4eHh4eHh4eHh4eHh4eHh4eHjHcQAAAAAAAAAAAAABAAAAAAAAAAsAAAAAAFRSQUlMRVIhISEAAAAAAAA="
    )

    private fun listRandom(archive: ByteArray): String = try {
        CpioReader(ByteArrayRandomAccessSource(archive)).use { reader ->
            reader.entries().joinToString("|") { e -> "${e.name} ${e.unixMode} ${e.lastModifiedEpochSeconds} ${e.isDirectory} " + reader.read(e).decodeToString() }
        }
    } catch (e: ArchiveException) { e::class.simpleName!! }

    private fun listStreamed(archive: ByteArray, step: Int, readEvery: Boolean = true): String = try {
        val reader = CpioStreamReader(StreamParity.trickle(archive, step))
        val out = ArrayList<String>()
        while (true) {
            val e = reader.next() ?: break
            val data = ByteArrayBuilder(64)
            if (readEvery) reader.read({ b, o, n -> data.append(b, o, n) })
            out += "${e.name} ${e.unixMode} ${e.lastModifiedEpochSeconds} ${e.isDirectory} " + data.takeByteArray().decodeToString()
        }
        assertNull(reader.next())
        out.joinToString("|")
    } catch (e: ArchiveException) { e::class.simpleName!! }

    /** What a [CpioStreamSink] hears when [archive] is pushed into it in pieces of [step] bytes. */
    private fun listPushed(archive: ByteArray, step: Int): String = try {
        val out = ArrayList<String>()
        var data = ByteArrayBuilder(64)
        var current: ArchiveEntry? = null
        fun close() { current?.let { e -> out += "${e.name} ${e.unixMode} ${e.lastModifiedEpochSeconds} ${e.isDirectory} " + data.takeByteArray().decodeToString() } }
        val sink = CpioStreamSink(object : CpioStreamVisitor {
            override fun onEntry(entry: ArchiveEntry) { close(); current = entry; data = ByteArrayBuilder(64) }
            override fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int) {
                assertEquals(current, entry)
                data.append(bytes, offset, length)
            }
        })
        var at = 0
        while (at < archive.size) {
            val n = minOf(step, archive.size - at)
            sink.write(archive, at, n)
            at += n
        }
        sink.finish()
        close()
        out.joinToString("|")
    } catch (e: ArchiveException) { e::class.simpleName!! }

    private fun assertSame(archive: ByteArray, what: String) {
        val expected = listRandom(archive)
        for (step in listOf(1, 77, 4096)) assertEquals(expected, listStreamed(archive, step), "$what, step $step")
        for (step in listOf(1, 77, 4096, 1 shl 20)) assertEquals(expected, listPushed(archive, step), "$what, pushed $step")
    }

    private fun assertBothFailOrSame(archive: ByteArray, what: String) {
        val expected = listRandom(archive)
        for (step in listOf(1, 4096)) {
            for (actual in listOf(listStreamed(archive, step), listPushed(archive, step))) {
                if (expected.endsWith("Exception")) assertEquals(true, actual.endsWith("Exception"), "$what, step $step: $actual")
                else assertEquals(expected, actual, "$what, step $step")
            }
        }
    }

    private val specs = listOf(
        plainFile("dir", ByteArray(0)) { mode = 0x41ED; modificationTime = 1_700_000_000 },
        plainFile("dir/odd.txt", "odd".encodeToByteArray()),
        plainFile("dir/link", "odd.txt".encodeToByteArray()) { mode = 0xA1FF },
        plainFile("dir/big.bin", StreamParity.text(5001, 4)) { uid = 1000; gid = 1000 },
        plainFile("empty", ByteArray(0)),
    )

    /** An opened member is read from the archive as the caller asks, not whole (#302). */
    @Test
    fun anOpenedMemberReadsOnlyWhatIsAsked() {
        val data = ByteArray(3_000_000) { (it * 31).toByte() }
        var read = 0L
        val archive = CpioWriter.write(listOf(EntrySpec.file("big.bin", data), EntrySpec.file("empty", ByteArray(0))))
        val counting = object : RandomAccessSource {
            override val size: Long get() = archive.size.toLong()
            override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
                if (offset >= archive.size) return -1
                val n = minOf(length, archive.size - offset.toInt())
                archive.copyInto(into, intoOffset, offset.toInt(), offset.toInt() + n)
                read += n
                return n
            }
            override fun close() = Unit
        }
        CpioReader(counting).use { reader ->
            val (big, empty) = reader.entries()
            read = 0
            reader.open(big).use { source ->
                val head = ByteArray(1000)
                assertEquals(1000, source.read(head, 0, 1000))
                assertContentEquals(data.copyOf(1000), head)
                assertTrue(read < 100_000, "read $read bytes")
            }
            val whole = ByteArrayBuilder()
            val chunk = ByteArray(70_000)
            reader.open(big).use { source -> while (true) { val n = source.read(chunk, 0, chunk.size); if (n < 0) break; whole.append(chunk, 0, n) } }
            assertContentEquals(data, whole.takeByteArray())
            assertEquals(-1, reader.open(empty).use { it.read(chunk, 0, 10) })
        }
        // A crc record's sum is checked before any byte is handed out.
        val crc = CpioWriter.write(listOf(EntrySpec.file("c", "data".encodeToByteArray())), CpioWriteOptions { dialect = CpioWriter.Dialect.CRC })
        val at = crc.decodeToString().indexOf("data")
        crc[at] = 'x'.code.toByte()
        CpioReader(ByteArrayRandomAccessSource(crc)).use { reader ->
            assertFailsWith<ArchiveFormatException> { reader.open(reader.entries().single()) }
        }
    }

    @Test
    fun theStreamReaderListsWhatCpioReaderLists() {
        assertEquals(". a.txt link sub sub/b.bin", CpioReader(ByteArrayRandomAccessSource(gnuBinary)).use { r -> r.entries().joinToString(" ") { it.name } })
        assertSame(gnuBinary, "GNU binary")
        for (dialect in CpioWriter.Dialect.entries) {
            val archive = CpioWriter.write(specs, CpioWriteOptions { this.dialect = dialect })
            assertSame(archive, "$dialect")
            // Records skipped unread still pass their crc sums.
            assertEquals(specs.joinToString("|") { "${it.name} " }, listStreamed(archive, 4096, readEvery = false)
                .split("|").joinToString("|") { it.substringBefore(' ') + " " }, "$dialect skipped")
        }
    }

    @Test
    fun theStreamWriterWritesWhatCpioWriterWrites() {
        for (dialect in listOf(CpioWriter.Dialect.NEWC, CpioWriter.Dialect.ODC)) {
            val out = ByteArrayBuilder(1024)
            val writer = CpioStreamWriter({ b, o, n -> out.append(b, o, n) }, CpioWriteOptions { this.dialect = dialect })
            writer.putDirectory("dir", modificationTime = 1_700_000_000)
            writer.putFile("dir/odd.txt", 3, ByteSource.of("odd".encodeToByteArray()))
            writer.putSymbolicLink("dir/link", "odd.txt")
            val big = StreamParity.text(5001, 4)
            writer.putFile("dir/big.bin", big.size.toLong(), StreamParity.trickle(big, 100), uid = 1000, gid = 1000)
            writer.putFile("empty", 0, ByteSource.of(ByteArray(0)))
            writer.finish()
            writer.finish()
            assertContentEquals(CpioWriter.write(specs, CpioWriteOptions { this.dialect = dialect }), out.takeByteArray(), "$dialect")
        }
        val empty = ByteArrayBuilder(128)
        CpioStreamWriter({ b, o, n -> empty.append(b, o, n) }).finish()
        assertContentEquals(CpioWriter.write(emptyList()), empty.takeByteArray())
        assertFailsWith<IllegalArgumentException> { CpioStreamWriter({ _, _, _ -> }, CpioWriteOptions { dialect = CpioWriter.Dialect.CRC }) }
        assertFailsWith<ArchiveFormatException> { CpioStreamWriter({ _, _, _ -> }).putFile("x", 3, ByteSource.of(ByteArray(2))) }
        assertFailsWith<ArchiveFormatException> { CpioStreamWriter({ _, _, _ -> }).putFile("TRAILER!!!", 0, ByteSource.of(ByteArray(0))) }
    }

    @Test
    fun truncationsCorruptionsAndUnsafeNamesFail() {
        for (dialect in CpioWriter.Dialect.entries) {
            val archive = CpioWriter.write(specs.take(3), CpioWriteOptions { this.dialect = dialect })
            for (cut in archive.indices) assertBothFailOrSame(archive.copyOf(cut), "$dialect cut at $cut")
            for (at in archive.indices) assertBothFailOrSame(archive.copyOf().also { it[at] = (it[at].toInt() xor 0x01).toByte() }, "$dialect byte $at")
        }
        // A crc body's sum is checked even when the body is skipped unread.
        val crc = CpioWriter.write(specs, CpioWriteOptions { dialect = CpioWriter.Dialect.CRC })
        // The first "odd" is in the name dir/odd.txt; the second is that file's body.
        val text = crc.decodeToString()
        val at = text.indexOf("odd", text.indexOf("odd") + 1)
        val bad = crc.copyOf().also { it[at] = 'O'.code.toByte() }
        assertEquals("ArchiveFormatException", listStreamed(bad, 4096, readEvery = false))
        val unsafe = CpioWriter.write(listOf(plainFile("../x", ByteArray(0))))
        assertFailsWith<ArchivePathException> { CpioStreamReader(ByteSource.of(unsafe), ArchiveOpenOptions { rejectUnsafeNames = true }).next() }
        assertEquals("../x", CpioStreamReader(ByteSource.of(unsafe)).next()!!.name)
        assertFailsWith<ArchiveFormatException> { CpioStreamReader(ByteSource.of(ByteArray(0))).next() }
    }

    @Test
    fun theSinkReadsLargeArchivesAndHardLinksAsTheReaderDoes() {
        // More than the sink's lookahead in data, a long name, and a newc hard-link group whose
        // data is stored with the last link.
        val big = StreamParity.text(300_000, 7)
        val longName = "d/" + "n".repeat(60_000)
        val archive = CpioWriter.write(listOf(
            plainFile("a.bin", big),
            plainFile(longName, "x".encodeToByteArray()),
            plainFile("b.bin", big.copyOf(1000)),
        ), CpioWriteOptions { dialect = CpioWriter.Dialect.CRC })
        val expected = listRandom(archive)
        for (step in listOf(1000, 65_536, 1 shl 20)) assertEquals(expected, listPushed(archive, step), "pushed $step")

        val keys = ArrayList<String?>()
        lateinit var sink: CpioStreamSink
        sink = CpioStreamSink(object : CpioStreamVisitor {
            override fun onEntry(entry: ArchiveEntry) { keys += sink.currentLinkKey }
            override fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int) {}
        })
        val linked = linkedNewc()
        sink.write(linked, 0, linked.size)
        sink.finish()
        assertEquals(3, keys.size)
        assertEquals(keys[0], keys[1])
        assertNull(keys[2])
        // The sink stays failed after a failure.
        val failing = CpioStreamSink(object : CpioStreamVisitor {
            override fun onEntry(entry: ArchiveEntry) { throw ArchiveFormatException("stop", null) }
            override fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int) {}
        })
        val small = CpioWriter.write(specs)
        assertFailsWith<ArchiveFormatException> { failing.write(small, 0, small.size); failing.finish() }
        assertFailsWith<ArchiveFormatException> { failing.finish() }
        // A directory that claims a body larger than the lookahead is refused, not misread.
        val dirWithBody = newc(Record("dir", 9, 1, ByteArray(200_000), 0x41ED), Record("TRAILER!!!", 0, 1, ByteArray(0)))
        for (step in listOf(1000, 1 shl 20)) assertEquals("ArchiveUnsupportedException", listPushed(dirWithBody, step))
        val smallBody = newc(Record("dir", 9, 1, ByteArray(30_000), 0x41ED), Record("TRAILER!!!", 0, 1, ByteArray(0)))
        for (step in listOf(1, 1000, 1 shl 20)) assertEquals(listRandom(smallBody), listPushed(smallBody, step))
    }

    private class Record(val name: String, val inode: Int, val nlink: Int, val body: ByteArray, val mode: Int = 0x81A4)

    /** newc records written by hand, for what CpioWriter does not write: hard-link groups, directory bodies. */
    private fun newc(vararg records: Record): ByteArray {
        val out = ByteArrayBuilder(512)
        for (r in records) {
            val name = r.name
            val body = r.body
            val nameBytes = name.encodeToByteArray()
            fun hex(v: Int) = v.toString(16).padStart(8, '0')
            val header = "070701" + hex(r.inode) + hex(r.mode) + hex(0) + hex(0) + hex(r.nlink) + hex(0) + hex(body.size) +
                hex(0) + hex(0) + hex(0) + hex(0) + hex(nameBytes.size + 1) + hex(0)
            out.append(header.encodeToByteArray(), 0, 110)
            out.append(nameBytes, 0, nameBytes.size)
            val nameEnd = 110 + nameBytes.size + 1
            val pad = ByteArray(1 + ((4 - nameEnd % 4) % 4))
            out.append(pad, 0, pad.size)
            out.append(body, 0, body.size)
            val bodyPad = ByteArray((4 - body.size % 4) % 4)
            out.append(bodyPad, 0, bodyPad.size)
        }
        return out.takeByteArray()
    }

    /** A two-link group (inode 7, data with the last link) and a single file. */
    private fun linkedNewc(): ByteArray = newc(
        Record("first", 7, 2, ByteArray(0)),
        Record("second", 7, 2, "shared".encodeToByteArray()),
        Record("single", 8, 1, "alone".encodeToByteArray()),
        Record("TRAILER!!!", 0, 1, ByteArray(0)),
    )
}
