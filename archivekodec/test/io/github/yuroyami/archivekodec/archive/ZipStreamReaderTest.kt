package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.ArchivePathException
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Stage 2 step 11: the ZIP sequential profile reads what the random-access reader reads. */
class ZipStreamReaderTest {
    private val text = "sequential profile ".repeat(5000).encodeToByteArray()
    private val noise = ByteArray(70_000).also { var x = 5; for (i in it.indices) { x = x * 1103515245 + 12345; it[i] = (x ushr 16).toByte() } }

    private class Collector : ByteSink {
        val out = ByteArrayBuilder(1024)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = out.append(bytes, offset, length)
    }

    /** A source that hands out at most [step] bytes per read, so headers and descriptors straddle reads. */
    private fun trickle(bytes: ByteArray, step: Int): ByteSource {
        var at = 0
        return ByteSource { into, offset, length ->
            if (at == bytes.size) -1 else minOf(length, step, bytes.size - at).also { bytes.copyInto(into, offset, at, at + it); at += it }
        }
    }

    /** Every entry's name, size, time and data, read forward in pieces of [step] bytes. */
    private fun forward(archive: ByteArray, step: Int, limits: ArchiveLimits = ArchiveLimits.DEFAULT): List<Pair<String, ByteArray>> {
        val reader = ZipStreamReader(trickle(archive, step), limits)
        val out = mutableListOf<Pair<String, ByteArray>>()
        while (true) {
            val entry = reader.next() ?: break
            val sink = Collector()
            assertEquals(reader.read(sink), sink.out.size.toLong())
            out += entry.name to sink.out.takeByteArray()
        }
        assertNull(reader.next())
        return out
    }

    private fun random(archive: ByteArray): List<Pair<String, ByteArray>> =
        ZipReader(ByteArrayRandomAccessSource(archive)).use { reader -> reader.entries().map { it.name to reader.read(it) } }

    private fun assertSameAsRandomAccess(archive: ByteArray) {
        val want = random(archive)
        for (step in listOf(1, 7, 4096, Int.MAX_VALUE)) {
            val got = forward(archive, step)
            assertEquals(want.map { it.first }, got.map { it.first }, "step $step")
            for ((w, g) in want.zip(got)) assertContentEquals(w.second, g.second, "${w.first} step $step")
        }
    }

    @Test
    fun readsWhatZipWriterWrites() {
        val archive = ZipWriter.write(listOf(
            ZipWriter.FileSpec("a.txt", text),
            ZipWriter.FileSpec("stored.bin", noise, ZipMethod.STORED),
            ZipWriter.FileSpec("dir/", ByteArray(0)),
            ZipWriter.FileSpec("dir/empty", ByteArray(0)),
            ZipWriter.FileSpec("dir/ünïcode.txt", "x".encodeToByteArray()),
        ))
        assertSameAsRandomAccess(archive)
        ZipStreamReader(ByteSource.of(archive)).apply {
            val first = next()!!
            assertEquals(text.size.toLong(), first.size)
            assertEquals(first.crc32, ZipReader(ByteArrayRandomAccessSource(archive)).use { it.entries().first().crc32 })
        }
    }

    @Test
    fun readsDescriptorEntriesThatZipStreamWriterWrites() {
        // Stored data holding a descriptor signature that does not match must not end the entry.
        val tricky = noise + byteArrayOf(0x50, 0x4b, 7, 8, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12) + text
        val out = Collector()
        ZipStreamWriter(out).apply {
            putFile("deflated", ByteSource.of(text))
            putFile("stored", ByteSource.of(tricky), ZipMethod.STORED)
            putFile("empty", ByteSource.of(ByteArray(0)), ZipMethod.STORED)
            putDirectory("dir")
            putFile("dir/noise", ByteSource.of(noise))
            finish()
        }
        val archive = out.out.takeByteArray()
        assertSameAsRandomAccess(archive)
        // A descriptor entry's size is known once it is read.
        ZipStreamReader(ByteSource.of(archive)).apply {
            assertEquals(-1L, next()!!.size)
            assertEquals(text.size.toLong(), read(Collector()))
        }
    }

    @Test
    fun nextSkipsWhatWasNotRead() {
        val out = Collector()
        ZipStreamWriter(out).apply {
            putFile("one", ByteSource.of(text)); putFile("two", ByteSource.of(noise), ZipMethod.STORED); putFile("three", ByteSource.of(text)); finish()
        }
        val archive = out.out.takeByteArray()
        val reader = ZipStreamReader(trickle(archive, 1000))
        assertEquals("one", reader.next()!!.name)
        assertEquals("two", reader.next()!!.name)
        assertEquals("three", reader.next()!!.name)
        val sink = Collector()
        reader.read(sink)
        assertContentEquals(text, sink.out.takeByteArray())
        assertFailsWith<IllegalStateException> { reader.read(Collector()) }
        assertNull(reader.next())
    }

    @Test
    fun encryptedEntriesAreRefusedButSkipped() {
        val archive = ZipWriter.write(listOf(ZipWriter.FileSpec("secret", text), ZipWriter.FileSpec("also", noise)), ZipEncryption("pw".toCharArray()))
        val reader = ZipStreamReader(ByteSource.of(archive))
        assertTrue(reader.next()!!.isEncrypted)
        assertFailsWith<ArchiveUnsupportedException> { reader.read(Collector()) }
        // The refusal fails the reader, as any error but a size refusal does.
        assertFailsWith<ArchiveUnsupportedException> { reader.next() }
        val skipping = ZipStreamReader(ByteSource.of(archive))
        assertEquals(listOf("secret", "also"), generateSequence { skipping.next() }.map { it.name }.toList())
    }

    @Test
    fun damageIsReported() {
        val archive = ZipWriter.write(listOf(ZipWriter.FileSpec("stored", noise, ZipMethod.STORED)))
        val corrupt = archive.copyOf().also { it[30 + "stored".length + 100] = (it[30 + "stored".length + 100] + 1).toByte() }
        assertFailsWith<ArchiveFormatException> { forward(corrupt, 4096) }
        assertFailsWith<ArchiveFormatException> { forward(archive.copyOf(1000), 4096) }
        // A self-extracting stub before the first local header is outside the profile.
        assertFailsWith<ArchiveFormatException> { forward(ByteArray(64) + archive, 4096) }
        // An empty input holds no entries.
        assertNull(ZipStreamReader(ByteSource.of(ByteArray(0))).next())
    }

    @Test
    fun limitsApply() {
        // The writer refuses an unsafe name, so one is patched in.
        val archive = ZipWriter.write(listOf(ZipWriter.FileSpec("big", text), ZipWriter.FileSpec("xx/evil", noise))).also { bytes ->
            for (i in 0 until bytes.size - 1) if (bytes[i] == 'x'.code.toByte() && bytes[i + 1] == 'x'.code.toByte()) { bytes[i] = 46; bytes[i + 1] = 46 }
        }
        val reader = ZipStreamReader(ByteSource.of(archive))
        reader.next()
        // A size refusal consumes nothing, so the reader can still move on.
        assertFailsWith<DecompressionBombException> { reader.read(Collector(), ArchiveLimits { maxUncompressedBytes = 10 }) }
        assertFailsWith<ArchivePathException> { reader.next() }
        val counted = ZipStreamReader(ByteSource.of(archive), ArchiveLimits { maxEntries = 1; rejectUnsafeNames = false })
        counted.next()
        assertFailsWith<DecompressionBombException> { counted.next() }
        // A descriptor entry's size is checked as it is decoded.
        val out = Collector()
        ZipStreamWriter(out).apply { putFile("deflated", ByteSource.of(text)); finish() }
        val streamed = ZipStreamReader(ByteSource.of(out.out.takeByteArray()), ArchiveLimits { maxUncompressedBytes = 1000 })
        streamed.next()
        assertFailsWith<DecompressionBombException> { streamed.read(Collector()) }
    }

    /** A local header with flag bit 3 and zero sizes, then [data] and a signed descriptor of [descriptor]. */
    private fun descriptorMember(name: String, method: Int, data: ByteArray, extra: ByteArray, descriptor: ByteArray): ByteArray {
        val out = ByteArrayBuilder(64 + data.size)
        fun u16(v: Int) { out.append(v.toByte()); out.append((v ushr 8).toByte()) }
        fun u32(v: Long) { u16(v.toInt() and 0xFFFF); u16((v ushr 16).toInt() and 0xFFFF) }
        val nameBytes = name.encodeToByteArray()
        u32(0x04034b50); u16(45); u16(0x0008); u16(method); u16(0); u16(0x21); u32(0); u32(0); u32(0)
        u16(nameBytes.size); u16(extra.size); out.append(nameBytes); out.append(extra)
        out.append(data)
        u32(0x08074b50); out.append(descriptor)
        return out.takeByteArray()
    }

    private fun le(value: Long, bytes: Int) = ByteArray(bytes) { (value ushr (8 * it)).toByte() }

    @Test
    fun aStoredDescriptorEntryAnswersToTheLimitsBeforeItIsWritten() {
        val data = ByteArray(60_000) { (it % 251).toByte() }
        val crc = io.github.yuroyami.archivekodec.checksum.Crc32.of(data)
        val member = descriptorMember("stored", 0, data, ByteArray(0), le(crc, 4) + le(60_000, 4) + le(60_000, 4))
        val reader = ZipStreamReader(ByteSource.of(member))
        reader.next()
        val out = Collector()
        assertFailsWith<DecompressionBombException> { reader.read(out, ArchiveLimits { maxUncompressedBytes = 1000 }) }
        assertTrue(out.out.size <= 1000, "${out.out.size} bytes written")
    }

    @Test
    fun anEmptyEntrysZip64DescriptorIsReadWhole() {
        // Info-ZIP writes this for empty input to a pipe: a ZIP64 extra, then an 8-byte descriptor
        // whose 4-byte reading also matches.
        val zip64Extra = le(1, 2) + le(16, 2) + ByteArray(16)
        val empty = descriptorMember("empty", 8, byteArrayOf(3, 0), zip64Extra, le(0, 4) + le(2, 8) + le(0, 8))
        val text = "next file".encodeToByteArray()
        val next = descriptorMember("next", 0, text, ByteArray(0), le(io.github.yuroyami.archivekodec.checksum.Crc32.of(text), 4) + le(text.size.toLong(), 4) + le(text.size.toLong(), 4))
        val reader = ZipStreamReader(ByteSource.of(empty + next))
        assertEquals("empty", reader.next()?.name)
        val first = Collector()
        assertEquals(0L, reader.read(first))
        assertEquals("next", reader.next()?.name)
        val second = Collector()
        reader.read(second)
        assertContentEquals(text, second.out.takeByteArray())
    }
}
