package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.crypto.ArchiveEncryption
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** ZIP members read into a sink stream, with their size and CRC-32 checked at the end. */
class ZipStreamingReadTest {
    private class Collector : ByteSink {
        val writes = ArrayList<Int>()
        private val out = ArrayList<Byte>()
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            writes += length
            for (i in offset until offset + length) out += bytes[i]
        }
        fun bytes() = out.toByteArray()
    }

    private val text = ByteArray(2_600_000) { "zip streaming\n"[it % 14].code.toByte() }
    private val random = Random(8).nextBytes(2_300_000)
    private val zip = ZipWriter.write(listOf(
        zipFile("stored.bin", random) { method = ZipMethod.STORED },
        zipFile("deflated.txt", text),
        zipFile("empty", ByteArray(0)),
    ))

    @Test
    fun streamedMembersMatchBufferedReads() {
        ArchiveKodec.open(zip).use { reader ->
            for (entry in reader.entries()) {
                val sink = Collector()
                assertEquals(entry.size, reader.read(entry, sink))
                assertContentEquals(reader.read(entry), sink.bytes(), entry.name)
                if (entry.size > 2_000_000) assertTrue(sink.writes.size >= 2, "${entry.name} in ${sink.writes}")
                assertTrue(sink.writes.all { it <= (1 shl 20) + 65536 }, "${entry.name} chunks ${sink.writes}")
            }
        }
    }

    @Test
    fun damageAndLimitsAreCaught() {
        val names = ArchiveKodec.open(zip).use { r -> r.entries().associate { it.name to it.dataOffset } }
        for (name in listOf("stored.bin", "deflated.txt")) {
            // A changed payload byte fails the CRC-32 once the member is written.
            val damaged = zip.copyOf()
            val at = (names.getValue(name) + 30 + name.length + 5000).toInt()
            damaged[at] = (damaged[at] + 1).toByte()
            ArchiveKodec.open(damaged).use { reader ->
                assertFailsWith<ArchiveFormatException> { reader.read(reader.entries().single { it.name == name }, Collector()) }
            }
        }
        ArchiveKodec.open(zip).use { reader ->
            val entry = reader.entries().single { it.name == "deflated.txt" }
            val sink = Collector()
            assertFailsWith<DecompressionBombException> { reader.read(entry, sink, ArchiveLimits { maxUncompressedBytes = 1_000_000 }) }
            assertTrue(sink.writes.sum() <= 1_000_000)
        }
    }

    /** [archive], counting what is read from it. */
    private class CountingSource(private val archive: ByteArray) : RandomAccessSource {
        var read = 0L
        override val size: Long get() = archive.size.toLong()
        override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
            if (offset >= archive.size) return -1
            val n = minOf(length, (archive.size - offset).toInt())
            archive.copyInto(into, intoOffset, offset.toInt(), offset.toInt() + n)
            read += n
            return n
        }
        override fun close() = Unit
    }

    private fun drain(source: ByteSource): ByteArray {
        val out = ByteArrayBuilder()
        val buffer = ByteArray(10_000)
        while (true) { val n = source.read(buffer, 0, buffer.size); if (n < 0) return out.takeByteArray(); out.append(buffer, 0, n) }
    }

    @Test
    fun openStreamsEncryptedMembers() {
        for (encryption in listOf(ZipEncryption("secret".toCharArray()), ZipEncryption.insecureZipCrypto("secret".toCharArray()))) {
            val archive = ZipWriter.write(
                listOf(zipFile("stored.bin", random) { method = ZipMethod.STORED }, zipFile("deflated.bin", random)),
                ZipWriteOptions { this.encryption = encryption },
            )
            val source = CountingSource(archive)
            val options = ArchiveOpenOptions { password = ArchivePasswordProvider.of("secret") }
            ZipReader(source, options).use { reader ->
                for (entry in reader.entries()) {
                    source.read = 0
                    reader.open(entry).use { data ->
                        val head = ByteArray(16)
                        var got = 0
                        while (got < 16) got += data.read(head, got, 16 - got)
                        assertContentEquals(random.copyOf(16), head)
                    }
                    // AES members are authenticated in a first pass, before any byte is released.
                    val most = if (encryption.scheme == ArchiveEncryption.ZIP_CRYPTO_INSECURE) random.size / 2 else random.size * 3 / 2
                    assertTrue(source.read < most, "$encryption ${entry.name}: ${source.read} bytes read for 16")
                    assertContentEquals(random, drain(reader.open(entry)), "$encryption ${entry.name}")
                }
            }
        }
    }

    @Test
    fun openReadsMembersSizedByTheirDescriptor() {
        val out = ByteArrayBuilder()
        ZipStreamWriter(ByteSink { bytes, offset, length -> out.append(bytes, offset, length) }).apply {
            putFile("deflated.txt", ByteSource.of(text))
            putFile("stored.bin", ByteSource.of(random), ZipMethod.STORED)
            finish()
        }
        ArchiveKodec.open(out.takeByteArray()).use { reader ->
            val (first, second) = reader.entries()
            // Two members open at once, read in turn.
            val a = reader.open(first)
            val b = reader.open(second)
            val head = ByteArray(1)
            assertEquals(1, a.read(head, 0, 1))
            assertEquals(1, b.read(head, 0, 1))
            assertContentEquals(text.copyOfRange(1, text.size), drain(a))
            assertContentEquals(random.copyOfRange(1, random.size), drain(b))
        }
    }

    @Test
    fun openFailsAtTheEndOfADamagedMember() {
        val at = ArchiveKodec.open(zip).use { r -> r.entries().first().dataOffset } + 30 + "stored.bin".length + 5000
        val damaged = zip.copyOf()
        damaged[at.toInt()] = (damaged[at.toInt()] + 1).toByte()
        ArchiveKodec.open(damaged).use { reader ->
            assertFailsWith<ArchiveFormatException> { drain(reader.open(reader.entries().first())) }
        }
    }
}
