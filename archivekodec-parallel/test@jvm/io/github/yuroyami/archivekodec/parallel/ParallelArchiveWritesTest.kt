package io.github.yuroyami.archivekodec.parallel

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipCoder
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Archives written from a staged write at once are the one-thread writer's bytes. */
class ParallelArchiveWritesTest {
    private fun content(index: Int, size: Int = 20_000 + Random(index).nextInt(60_000)): ByteArray {
        val random = Random(index)
        return ByteArray(size) { if (random.nextInt(8) == 0) random.nextInt(256).toByte() else (97 + it % 7).toByte() }
    }

    // A streamed entry's source is read once, so each write gets fresh entries.
    private val specs: List<EntrySpec> get() = buildList {
        add(EntrySpec.directory("dir"))
        for (i in 0 until 24) add(EntrySpec.file("dir/file-$i.txt", content(i)))
        add(EntrySpec.file("empty", ByteArray(0)))
        add(EntrySpec.symbolicLink("link", "dir/file-3.txt"))
        add(EntrySpec("streamed") { data(io.github.yuroyami.archivekodec.codec.ByteSource.of(content(99)), content(99).size.toLong()) })
    }

    @Test
    fun zipGivesTheWriterBytes() = runBlocking {
        fun mixed() = specs + listOf(
            EntrySpec.file("stored", content(40)) { method = CodecId.STORE },
            EntrySpec.file("xz", content(41)) { method = CodecId.XZ; options = LevelOptions(1) },
            EntrySpec.file("deflate-9", content(42)) { method = CodecId.DEFLATE; options = LevelOptions(9) },
        )
        val options = ArchiveWriteOptions { comment = "parallel"; codecs = Codecs.REGISTRY }
        val expected = ZipWriter.writeEntries(mixed(), options)
        for (parallelism in listOf(1, 3, 8)) {
            assertContentEquals(expected, ParallelArchives.write(ZipWriter.staged(mixed(), options), parallelism))
        }
        assertContentEquals(expected, ZipWriter.staged(mixed(), options).writeInOrder())
        assertContentEquals(ZipWriter.writeEntries(emptyList()), ParallelArchives.write(ZipWriter.staged(emptyList())))
    }

    @Test
    fun sevenZipGivesTheWriterBytes() = runBlocking {
        val variants = listOf(
            SevenZipWriteOptions.DEFAULT,
            SevenZipWriteOptions { solidBlockFiles = 5 },
            SevenZipWriteOptions { this.solid = false },
            SevenZipWriteOptions { solidBlockSize = 150_000; compressHeaders = false },
            SevenZipWriteOptions { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2()); solidBlockFiles = 7 },
            SevenZipWriteOptions { methods = listOf(SevenZipCoder.delta(4), SevenZipCoder.lzma2(LevelOptions(1))); solidBlockFiles = 4 },
        )
        fun withMethods() = specs + EntrySpec.file("bzip2", content(50)) { method = CodecId.BZIP2 }
        for (sevenZip in variants) {
            val options = ArchiveWriteOptions { codecs = Codecs.REGISTRY }
            val expected = SevenZipWriter.writeEntries(withMethods(), options, sevenZip)
            assertContentEquals(expected, SevenZipWriter.staged(withMethods(), options, sevenZip).writeInOrder(), "$sevenZip in order")
            for (parallelism in listOf(2, 8)) {
                assertContentEquals(expected, ParallelArchives.write(SevenZipWriter.staged(withMethods(), options, sevenZip), parallelism), "$sevenZip")
            }
        }
        assertContentEquals(SevenZipWriter.writeEntries(emptyList()), ParallelArchives.write(SevenZipWriter.staged(emptyList())))
    }

    /** Random bytes from a counter, so encrypted output can be compared. */
    @OptIn(ExperimentalArchiveImplementation::class)
    private class CountingRandom : CryptoProvider by BuiltInCryptoProvider {
        private var next = 0
        override fun randomBytes(count: Int): ByteArray = synchronized(this) { ByteArray(count) { (next++).toByte() } }
    }

    @Test
    fun encryptedSevenZip() = runBlocking {
        val password = "staged"
        fun options(crypto: CryptoProvider?, headers: Boolean) = SevenZipWriteOptions {
            solidBlockFiles = 4
            this.password = password.toCharArray()
            keyDerivationPower = 4
            encryptHeaders = headers
            this.crypto = crypto
        }
        for (headers in listOf(false, true)) {
            // In order, the same random draws give the same bytes.
            assertContentEquals(
                SevenZipWriter.writeEntries(specs, ArchiveWriteOptions.DEFAULT, options(CountingRandom(), headers)),
                SevenZipWriter.staged(specs, ArchiveWriteOptions.DEFAULT, options(CountingRandom(), headers)).writeInOrder(),
            )
            // At once, the IVs are drawn in any order: the archive reads back.
            val archive = ParallelArchives.write(SevenZipWriter.staged(specs, ArchiveWriteOptions.DEFAULT, options(null, headers)))
            val reader = SevenZipReader(ByteArrayRandomAccessSource(archive), ArchiveOpenOptions { this.password = ArchivePasswordProvider { password.toCharArray() } })
            try {
                val files = reader.entries().filter { it.type == EntryType.FILE && it.name.startsWith("dir/") }
                assertEquals(24, files.size)
                for (entry in files) assertContentEquals(content(entry.name.removeSuffix(".txt").substringAfterLast('-').toInt()), reader.read(entry))
            } finally {
                reader.close()
            }
        }
    }

    @Test
    fun badEntriesFailBeforeAnyPiece() {
        val bad = specs + EntrySpec.file("../escape", byteArrayOf(1))
        assertFailsWith<ArchiveFormatException> { SevenZipWriter.staged(bad) }
        assertFailsWith<ArchiveFormatException> { ZipWriter.staged(listOf(EntrySpec.file("dir/", byteArrayOf(1)))) }
    }
}
