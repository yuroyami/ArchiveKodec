package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Stage 2 step 7: encrypted ZIP members read to a sink decrypt as they stream. A WinZip AES
 * member is authenticated over its whole ciphertext before the sink sees a byte, and a wrong
 * ZipCrypto password fails as a password problem, as a whole read does.
 */
class ZipStreamingCipherTest {
    private val data = Random(7).let { random -> ByteArray(300_000) { if (it % 3 == 0) random.nextInt().toByte() else (it / 50).toByte() } }

    private fun archive(encryption: ZipEncryption) = ZipWriter.write(listOf(ZipWriter.FileSpec("a.bin", data)), encryption)

    private fun open(bytes: ByteArray, password: String) = ArchiveKodec.open(
        ByteArrayRandomAccessSource(bytes), null,
        ArchiveOpenOptions { this.password = ArchivePasswordProvider { password.toCharArray() } },
    )

    private fun ArchiveReader.toSink(entry: ArchiveEntry): Pair<Long, ByteArray> {
        val out = ByteArrayBuilder(1024)
        val count = read(entry, ByteSink { b, o, n -> out.append(b, o, n) })
        return count to out.takeByteArray()
    }

    @Test
    fun everyWinZipAesStrengthStreams() {
        for (bits in intArrayOf(128, 192, 256)) {
            val reader = open(archive(ZipEncryption("secret".toCharArray(), bits)), "secret")
            val (count, bytes) = reader.toSink(reader.entries().single())
            assertEquals(data.size.toLong(), count)
            assertContentEquals(data, bytes, "AES-$bits")
        }
    }

    @Test
    fun alteredAesDataFailsBeforeTheSinkSeesAByte() {
        val zip = archive(ZipEncryption("secret".toCharArray()))
        val entry = open(zip, "secret").entries().single()
        val at = (entry.dataOffset + entry.compressedSize / 2).toInt()
        zip[at] = (zip[at].toInt() xor 0x40).toByte()
        val reader = open(zip, "secret")
        var written = 0L
        assertFailsWith<ArchiveAuthenticationException> { reader.read(reader.entries().single(), ByteSink { _, _, n -> written += n }) }
        assertEquals(0L, written)
        assertFailsWith<ArchiveAuthenticationException> { reader.read(reader.entries().single()) }
    }

    @Test
    fun aWrongPasswordFailsTheSameWayOnBothRoutes() {
        for (encryption in listOf(ZipEncryption("secret".toCharArray()), ZipEncryption.insecureZipCrypto("secret".toCharArray()))) {
            val reader = open(archive(encryption), "wrong")
            val entry = reader.entries().single()
            assertFailsWith<ArchivePasswordException> { reader.read(entry) }
            assertFailsWith<ArchivePasswordException> { reader.read(entry, ByteSink { _, _, _ -> }) }
        }
    }

    @Test
    fun zipCryptoStreams() {
        val reader = open(archive(ZipEncryption.insecureZipCrypto("secret".toCharArray())), "secret")
        val (count, bytes) = reader.toSink(reader.entries().single())
        assertEquals(data.size.toLong(), count)
        assertContentEquals(data, bytes)
    }

    /** A source whose bytes at [at] change after [reads] reads have covered that offset. */
    private class Shifting(private val bytes: ByteArray, private val at: Int, private val reads: Int) : RandomAccessSource {
        private var seen = 0
        override val size: Long get() = bytes.size.toLong()
        override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
            val n = minOf(length.toLong(), size - offset).toInt()
            if (n <= 0) return -1
            bytes.copyInto(into, intoOffset, offset.toInt(), offset.toInt() + n)
            if (at >= offset && at < offset + n && ++seen > reads) {
                val i = intoOffset + (at - offset).toInt()
                into[i] = (into[i].toInt() xor 0x40).toByte()
            }
            return n
        }
    }

    @Test
    fun aesDataThatChangesAfterItsCheckIsStillRefused() {
        val zip = archive(ZipEncryption("secret".toCharArray()))
        val entry = open(zip, "secret").entries().single()
        val at = (entry.dataOffset + entry.compressedSize / 2).toInt()
        // The first read of the byte is the authentication pass; the second, the decryption, differs.
        val reader = ArchiveKodec.open(Shifting(zip, at, 1), null, ArchiveOpenOptions { password = ArchivePasswordProvider { "secret".toCharArray() } })
        assertFailsWith<ArchiveAuthenticationException> { reader.read(reader.entries().single(), ByteSink { _, _, _ -> }) }
    }

    @Test
    fun aProviderMayReturnTheSameArrayEveryTime() {
        val password = "secret".toCharArray()
        for (encryption in listOf(ZipEncryption(password.copyOf()), ZipEncryption.insecureZipCrypto(password.copyOf()))) {
            val zip = ZipWriter.write(listOf(ZipWriter.FileSpec("a.bin", data), ZipWriter.FileSpec("b.bin", data)), encryption)
            val reader = ArchiveKodec.open(ByteArrayRandomAccessSource(zip), null, ArchiveOpenOptions { this.password = ArchivePasswordProvider { password } })
            for (entry in reader.entries()) {
                assertContentEquals(data, reader.read(entry))
                assertContentEquals(data, reader.toSink(entry).second)
            }
            assertEquals("secret", password.concatToString())
        }
    }
}
