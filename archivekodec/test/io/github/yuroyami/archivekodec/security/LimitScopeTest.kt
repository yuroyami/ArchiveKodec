package io.github.yuroyami.archivekodec.security

import io.github.yuroyami.archivekodec.archive.write
import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipCoder
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.archive.use
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What each limit counts: the output a caller asked for, and never valid data by default. */
class LimitScopeTest {
    @Test
    fun theDefaultLimitsReadWhatTheCodecsWrite() {
        val zeros = ByteArray(1 shl 20)
        for (codec in listOf(Codecs.ZSTD, Codecs.BZIP2, Codecs.BROTLI, Codecs.XZ, Codecs.GZIP)) {
            val packed = codec.compress(zeros)
            assertContentEquals(zeros, codec.decompress(packed), "${codec.id}")
            var count = 0L
            codec.decompress(ByteSource.of(packed), ByteSink { _, _, n -> count += n }, ArchiveLimits.DEFAULT)
            assertEquals(zeros.size.toLong(), count, "${codec.id} streamed")
        }
    }

    @Test
    fun aRepetitiveStartPassesAStreamedRatio() {
        val data = ByteArray(200_000) + Random(1).nextBytes(400_000)
        val packed = Codecs.ZSTD.compress(data)
        var count = 0L
        Codecs.ZSTD.decompress(ByteSource.of(packed), ByteSink { _, _, n -> count += n }, ArchiveLimits { maxCompressionRatio = 100 })
        assertEquals(data.size.toLong(), count)
    }

    @Test
    fun a7zReadIsLimitedByTheFilesAskedForWithEveryMethod() {
        val big = Random(2).nextBytes(300_000).also { it.fill(7, 0, 100_000) }
        val files = listOf(EntrySpec.file("a", byteArrayOf(1)), EntrySpec.file("b", big), EntrySpec.file("c", byteArrayOf(3, 4)))
        val limits = ArchiveLimits { maxUncompressedBytes = 1000 }
        val methods = listOf(
            SevenZipCoder.lzma2(), SevenZipCoder.lzma(), SevenZipCoder.ppmd(), SevenZipCoder.bzip2(),
            SevenZipCoder.deflate(), SevenZipCoder.deflate64(), SevenZipCoder.COPY,
        )
        for (method in methods) {
            val bytes = SevenZipWriter.write(
                files, SevenZipWriteOptions { codecs = Codecs.REGISTRY; this.methods = listOf(method) })
            ArchiveKodec.open(bytes, limits).use { reader ->
                val (a, b, c) = reader.entries()
                assertContentEquals(byteArrayOf(1), reader.read(a), "$method")
                assertContentEquals(byteArrayOf(3, 4), reader.read(c), "$method")
                assertFailsWith<DecompressionBombException>("$method") { reader.read(b) }
                val out = ByteArrayBuilder(16)
                reader.read(a, ByteSink { x, o, n -> out.append(x, o, n) })
                assertContentEquals(byteArrayOf(1), out.takeByteArray(), "$method to a sink")
            }
            // The folder still reads whole, streamed or not.
            ArchiveKodec.open(bytes).use { reader ->
                assertContentEquals(big, reader.read(reader.entries()[1]), "$method")
            }
        }
    }

    @Test
    fun aDamagedFileIsStillFoundWhenTheFolderStopsEarly() {
        val files = listOf(EntrySpec.file("a", ByteArray(500) { it.toByte() }), EntrySpec.file("b", ByteArray(5000)))
        val bytes = SevenZipWriter.write(files, SevenZipWriteOptions { methods = listOf(SevenZipCoder.COPY) })
        bytes[32 + 10] = 99
        val reader = SevenZipReader(ByteArrayRandomAccessSource(bytes), ArchiveLimits { maxUncompressedBytes = 1000 })
        assertFailsWith<io.github.yuroyami.archivekodec.base.ArchiveFormatException> { reader.read(reader.entries()[0]) }
    }

    @Test
    fun aCompressedTarHasTheSameEntryLimitsAsAPlainOne() {
        val random = Random(8)
        val files = List(3) { EntrySpec.file("$it.bin", random.nextBytes(512 * 1024)) }
        val tar = TarWriter.write(files)
        val limits = ArchiveLimits { maxUncompressedBytes = 1L shl 20 }
        val snapshot = ArchiveKodec.layerSnapshotLimit
        try {
            for (held in listOf(snapshot, 1 shl 16)) {
                ArchiveKodec.layerSnapshotLimit = held
                for (bytes in listOf(tar, Codecs.GZIP.compress(tar), Codecs.ZSTD.compress(tar))) {
                    ArchiveKodec.open(bytes, limits).use { reader ->
                        assertEquals(3, reader.entries().size)
                        for (entry in reader.entries()) assertEquals(512 * 1024, reader.read(entry).size)
                        assertFailsWith<DecompressionBombException> { reader.read(reader.entries()[0], ArchiveLimits { maxUncompressedBytes = 1000 }) }
                    }
                }
            }
        } finally {
            ArchiveKodec.layerSnapshotLimit = snapshot
        }
    }

    @Test
    fun aLayerThatExpandsWithoutEndIsRefused() {
        // 64 MiB of zeros in about 100 bytes of bzip2, under limits that make 1 MiB of work free.
        val zeros = TarWriter.write(listOf(EntrySpec.file("z", ByteArray(64 shl 20))))
        val packed = Codecs.BZIP2.compress(zeros)
        assertFailsWith<DecompressionBombException> {
            val snapshot = ArchiveKodec.layerSnapshotLimit
            ArchiveKodec.layerSnapshotLimit = 1 shl 16
            try {
                ArchiveKodec.open(packed, ArchiveLimits { maxUncompressedBytes = 1L shl 20 }).use { it.entries() }
            } finally {
                ArchiveKodec.layerSnapshotLimit = snapshot
            }
        }
    }
}
