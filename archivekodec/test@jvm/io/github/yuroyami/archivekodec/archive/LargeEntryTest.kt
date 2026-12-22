package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.cpio.CpioWriteOptions
import io.github.yuroyami.archivekodec.archive.ar.ArReader
import io.github.yuroyami.archivekodec.archive.ar.ArStreamWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.tar.TarStreamReader
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Stage 2 step 10: entries above 2 GiB and 4 GiB are written by the streaming writers and read
 * into a sink, with sizes and offsets kept in 64 bits. The data is zeros, so [HoleSink] keeps
 * only the headers in memory and the archive is many gigabytes without touching the disk.
 */
class LargeEntryTest {
    private val limits = ArchiveLimits { maxUncompressedBytes = 64L shl 30 }

    @Test
    fun tarWritesAPaxSizeAndReadsANineGibibyteMember() {
        val size = 9L shl 30
        val archive = HoleSink().apply {
            TarStreamWriter(this).apply { putFile("big", size, Zeros(size)); putFile("after", 5, ByteSource.of(byteArrayOf(1, 2, 3, 4, 5))); finish() }
        }
        TarReader(archive.source(), limits).use { reader ->
            val (big, after) = reader.entries()
            assertEquals(size, big.size)
            assertEquals(size, reader.read(big, ZeroCheck(), limits))
            assertEquals(listOf<Byte>(1, 2, 3, 4, 5), reader.read(after).toList())
        }
        val stream = TarStreamReader(archive.source().sequential(), limits)
        assertEquals(size, stream.next()!!.size)
        assertEquals("after", stream.next()!!.name)
    }

    @Test
    fun zipStreamWritesZip64AndReadsAFiveGibibyteStoredMember() {
        val size = 5L shl 30
        for (sizes in listOf(size, 0xFFFFFFFFL)) {
            val archive = HoleSink().apply {
                ZipStreamWriter(this).apply {
                    putFile("big", Zeros(sizes), ZipMethod.STORED)
                    putFile("after", ByteSource.of(byteArrayOf(7)), ZipMethod.STORED)
                    finish()
                }
            }
            ZipReader(archive.source(), limits).use { reader ->
                val (big, after) = reader.entries()
                assertEquals(sizes, big.size)
                assertEquals(sizes, reader.read(big, ZeroCheck(), limits))
                assertEquals(listOf<Byte>(7), reader.read(after).toList())
            }
            // Forward, the stored entry ends at its signed ZIP64 descriptor.
            val stream = ZipStreamReader(archive.source().sequential(), limits)
            assertEquals("big", stream.next()!!.name)
            assertEquals(sizes, stream.read(ZeroCheck()))
            assertEquals("after", stream.next()!!.name)
        }
    }

    @Test
    fun cpioOdcReadsAFiveGibibyteMemberAndNewcAThreeGibibyteOne() {
        for ((dialect, size) in listOf(CpioWriter.Dialect.ODC to (5L shl 30), CpioWriter.Dialect.NEWC to (3L shl 30))) {
            val archive = HoleSink().apply {
                CpioStreamWriter(this, CpioWriteOptions { this.dialect = dialect }).apply { putFile("big", size, Zeros(size)); putFile("after", 1, ByteSource.of(byteArrayOf(9))); finish() }
            }
            CpioReader(archive.source(), limits).use { reader ->
                val (big, after) = reader.entries()
                assertEquals(size, big.size, dialect.name)
                assertEquals(size, reader.read(big, ZeroCheck(), limits), dialect.name)
                assertEquals(listOf<Byte>(9), reader.read(after).toList())
            }
            val stream = CpioStreamReader(archive.source().sequential(), limits)
            assertEquals(size, stream.next()!!.size)
            assertEquals("after", stream.next()!!.name)
        }
    }

    @Test
    fun arReadsAFiveGibibyteMember() {
        val size = 5L shl 30
        val archive = HoleSink().apply {
            ArStreamWriter(this).apply { putFile("big", size, Zeros(size)); putFile("after", 1, ByteSource.of(byteArrayOf(4))); finish() }
        }
        ArReader(archive.source(), limits).use { reader ->
            val (big, after) = reader.entries()
            assertEquals(size, big.size)
            assertEquals(size, reader.read(big, ZeroCheck(), limits))
            assertEquals(listOf<Byte>(4), reader.read(after).toList())
        }
    }

    /** Two files of 1.5 GiB in one stored 7z folder: the second ends 3 GiB into the folder. */
    @Test
    fun sevenZipListsAndReadsFilesPastTwoGibibytesOfAFolder() {
        val each = 3L shl 29
        val folder = 2 * each
        val header = ByteArrayOutputStreamBuilder().apply {
            byte(0x01) // Header
            byte(0x04) // MainStreamsInfo
            byte(0x06); number(0); number(1); byte(0x09); number(folder); byte(0x00) // PackInfo
            byte(0x07); byte(0x0B); number(1); byte(0) // UnpackInfo, one folder, not external
            number(1); byte(0x01); byte(0x00) // one coder: Copy (id 00), simple
            byte(0x0C); number(folder); byte(0x00)
            byte(0x08); byte(0x0D); number(2); byte(0x09); number(each); byte(0x00) // SubStreamsInfo
            byte(0x00)
            byte(0x05); number(2) // FilesInfo
            val names = "first\u0000second\u0000".toByteArray(Charsets.UTF_16LE)
            byte(0x11); number(names.size + 1L); byte(0); bytes(names)
            byte(0x00)
            byte(0x00)
        }.toByteArray()
        val start = ByteArray(20)
        le(start, 0, folder, 8); le(start, 8, header.size.toLong(), 8); le(start, 16, Crc32.of(header), 4)
        val signature = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 4) +
            ByteArray(4).also { le(it, 0, Crc32.of(start), 4) } + start
        val archive = HoleSink().apply {
            write(signature, 0, signature.size)
            val zeros = ByteArray(1 shl 20)
            var left = folder
            while (left > 0) { val n = minOf(left, zeros.size.toLong()).toInt(); write(zeros, 0, n); left -= n }
            write(header, 0, header.size)
        }
        SevenZipReader(archive.source(), limits).use { reader ->
            val entries = reader.entries()
            assertEquals(listOf("first", "second"), entries.map { it.name })
            for (entry in entries) {
                assertEquals(each, entry.size)
                assertEquals(each, reader.read(entry, ZeroCheck(), limits), entry.name)
            }
            var seen = 0L
            reader.readEach(entries, limits) { ZeroCheck().also { seen++ } }
            assertEquals(2L, seen)
        }
    }

    private fun le(into: ByteArray, at: Int, value: Long, width: Int) {
        for (i in 0 until width) into[at + i] = (value ushr (8 * i)).toByte()
    }

    private class ByteArrayOutputStreamBuilder : java.io.ByteArrayOutputStream() {
        fun byte(value: Int) = write(value)
        fun bytes(value: ByteArray) = write(value)
        /** 7z's variable-length number: one byte below 0x80, else 0xFF and eight little-endian bytes. */
        fun number(value: Long) {
            if (value in 0..0x7F) { write(value.toInt()); return }
            write(0xFF); for (i in 0 until 8) write((value ushr (8 * i)).toInt() and 0xFF)
        }
    }

    /** [size] zero bytes. */
    private class Zeros(private var size: Long) : ByteSource {
        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (size == 0L) return -1
            val n = minOf(size, length.toLong()).toInt()
            into.fill(0, offset, offset + n)
            size -= n
            return n
        }
    }

    /** A sink that only accepts zeros. */
    private class ZeroCheck : ByteSink {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            for (i in offset until offset + length) check(bytes[i].toInt() == 0) { "nonzero byte" }
        }
    }

    /** Captures written bytes, keeping 4 KiB pages that hold a nonzero byte and treating the rest as zeros. */
    private class HoleSink : ByteSink {
        private val pages = HashMap<Long, ByteArray>()
        var size = 0L
            private set

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var i = 0
            while (i < length) {
                val page = (size + i) ushr 12
                val within = ((size + i) and 4095).toInt()
                val n = minOf(length - i, 4096 - within)
                var nonzero = false
                for (k in 0 until n) if (bytes[offset + i + k].toInt() != 0) { nonzero = true; break }
                if (nonzero || pages.containsKey(page)) bytes.copyInto(pages.getOrPut(page) { ByteArray(4096) }, within, offset + i, offset + i + n)
                i += n
            }
            size += length
        }

        fun source(): RandomAccessSource = object : RandomAccessSource {
            override val size: Long get() = this@HoleSink.size
            override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
                if (offset >= size) return -1
                val total = minOf(length.toLong(), size - offset).toInt()
                var i = 0
                while (i < total) {
                    val at = offset + i
                    val within = (at and 4095).toInt()
                    val n = minOf(total - i, 4096 - within)
                    val page = pages[at ushr 12]
                    if (page == null) into.fill(0, intoOffset + i, intoOffset + i + n)
                    else page.copyInto(into, intoOffset + i, within, within + n)
                    i += n
                }
                return total
            }
        }
    }

    private fun RandomAccessSource.sequential(): ByteSource = object : ByteSource {
        private var position = 0L
        override fun read(into: ByteArray, offset: Int, length: Int): Int =
            this@sequential.read(position, into, offset, length).also { if (it > 0) position += it }
    }

    @Test
    fun theHoleSinkKeepsOnlyNonzeroPages() {
        val sink = HoleSink()
        sink.write(ByteArray(10_000), 0, 10_000)
        sink.write(byteArrayOf(5), 0, 1)
        val back = ByteArray(10_001)
        assertEquals(10_001, sink.source().read(0, back, 0, back.size))
        assertEquals(5, back.last().toInt())
        assertNull(back.dropLast(1).firstOrNull { it.toInt() != 0 })
    }
}
