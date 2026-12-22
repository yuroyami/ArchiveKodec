package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlinx.io.IOException
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.readByteArray
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ArchiveKodecIoTest {

    @Test
    fun sourceFailuresRetainTheirCauseUnderTheArchiveContract() {
        val original = IOException("unavailable source")
        val source = object : RawSource {
            override fun readAtMostTo(sink: Buffer, byteCount: Long): Long = throw original
            override fun close() {}
        }
        val adapters = listOf<(RawSource) -> Unit>(
            { it.readAllBytes() }, { it.toRandomAccessSource() },
            { Codecs.GZIP.compress(it) }, { Codecs.GZIP.decompress(it) },
        )
        for (adapter in adapters) {
            val error = assertFailsWith<ArchiveIOException> { adapter(source) }
            assertSame(original, error.cause)
        }
    }

    @Test
    fun drainsRawSource() {
        for (size in listOf(0, 1, 65_535, 65_536, 65_537, 131_089)) {
            val data = sample(size)
            val source = ShortSource(data)
            try {
                assertContentEquals(data, source.readAllBytes(), "size=$size")
                assertFalse(source.closed)
            } finally {
                source.close()
            }
        }
    }

    @Test
    fun sourceBecomesSeekableAcrossChunkBoundaries() {
        val data = sample(131_089)
        val source = ShortSource(data)
        try {
            val random = source.toRandomAccessSource()
            try {
                assertEquals(data.size.toLong(), random.size)
                for ((offset, length) in listOf(65_529 to 23, 131_070 to 19, 0 to 37, 65_536 to 65_553)) {
                    assertContentEquals(data.copyOfRange(offset, offset + length), random.readFully(offset.toLong(), length))
                }
                assertContentEquals(data, random.readFully(0, data.size))
            } finally {
                random.close()
            }
            assertFalse(source.closed)
        } finally {
            source.close()
        }
    }

    @Test
    fun codecCompressOverSource() {
        val data = sample(131_089)
        for (codec in codecs()) {
            val source = ShortSource(data)
            try {
                val encoded = codec.compress(source)
                assertContentEquals(codec.compress(data), encoded, codec.id.toString())
                assertContentEquals(data, codec.decompress(encoded), codec.id.toString())
                assertFalse(source.closed)
            } finally {
                source.close()
            }
        }
    }

    @Test
    fun codecDecompressOverSource() {
        val data = sample(131_089)
        for (codec in codecs()) {
            val encoded = codec.compress(data)
            assertTrue(encoded.size > 65_536, "${codec.id} must cross the input chunk boundary")
            val source = ShortSource(encoded)
            try {
                assertContentEquals(data, codec.decompress(source), codec.id.toString())
                assertFalse(source.closed)
            } finally {
                source.close()
            }
            val capped = ShortSource(encoded)
            try {
                assertFailsWith<DecompressionBombException> {
                    codec.decompress(capped, ArchiveLimits { maxUncompressedBytes = data.size.toLong() - 1 })
                }
                assertFalse(capped.closed)
            } finally {
                capped.close()
            }
        }
    }

    private fun codecs() = listOf(Codecs.STORE, Codecs.DEFLATE, Codecs.GZIP, Codecs.ZLIB, Codecs.LZ4, Codecs.SNAPPY)

    private fun sample(size: Int): ByteArray {
        var state = 0x12345678
        return ByteArray(size) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            state.toByte()
        }
    }

    private class ShortSource(data: ByteArray) : RawSource {
        private val buffer = Buffer().apply { write(data) }
        private val chunks = longArrayOf(1, 17, 8191, 65_536)
        private var reads = 0
        var closed = false
            private set

        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long =
            buffer.readAtMostTo(sink, minOf(byteCount, chunks[reads++ % chunks.size]))

        override fun close() {
            closed = true
            buffer.close()
        }
    }
}

class StreamingAdapterTest {
    /** The adapters pass data on as it comes, so neither side is held whole (#318). */
    @Test
    fun outputArrivesBeforeTheInputEnds() {
        val data = kotlin.random.Random(318).nextBytes(12_000_000)
        class Counted(private val bytes: ByteArray) : RawSource {
            var read = 0
            override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
                if (read == bytes.size) return -1
                val n = minOf(byteCount, (bytes.size - read).toLong(), 20_000L).toInt()
                sink.write(bytes, read, read + n)
                read += n
                return n.toLong()
            }
            override fun close() = Unit
        }
        class First(private val source: Counted) : kotlinx.io.RawSink {
            val out = Buffer()
            var readAtFirstMiB = -1
            override fun write(source: Buffer, byteCount: Long) {
                out.write(source, byteCount)
                if (readAtFirstMiB < 0 && out.size >= 1_000_000) readAtFirstMiB = this.source.read
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        for (codec in listOf(Codecs.GZIP, Codecs.BZIP2, Codecs.LZ4, Codecs.ZSTD)) {
            val plain = Counted(data)
            val packed = First(plain)
            codec.compress(plain, packed)
            assertTrue(packed.readAtFirstMiB in 1..data.size * 3 / 4, "${codec.id} compress read ${packed.readAtFirstMiB} first")
            val compressed = Counted(packed.out.readByteArray())
            val restored = First(compressed)
            assertEquals(data.size.toLong(), codec.decompress(compressed, restored))
            assertTrue(restored.readAtFirstMiB in 1..data.size * 3 / 4, "${codec.id} decompress read ${restored.readAtFirstMiB} first")
            assertContentEquals(data, restored.out.readByteArray(), codec.id.name)
        }
    }

    @Test
    fun aRawSourceAndARawSinkBecomeTheCoresOwn() {
        var closed = 0
        val original = IOException("broken")
        fun source(fail: Boolean) = object : RawSource {
            private val left = Buffer().apply { write(byteArrayOf(1, 2, 3)) }
            override fun readAtMostTo(sink: Buffer, byteCount: Long): Long =
                if (fail && left.exhausted()) throw original else left.readAtMostTo(sink, byteCount)
            override fun close() { closed++; if (fail) throw original }
        }
        val into = ByteArray(8)
        val good = source(false).asByteSource()
        assertEquals(0, good.read(into, 0, 0))
        assertEquals(2, good.read(into, 3, 2))
        assertEquals(1, good.read(into, 5, 3))
        assertEquals(-1, good.read(into, 0, 8))
        assertContentEquals(byteArrayOf(0, 0, 0, 1, 2, 3, 0, 0), into)
        good.close()
        assertEquals(1, closed)
        val bad = source(true).asByteSource()
        assertEquals(3, bad.read(into, 0, 8))
        assertSame(original, assertFailsWith<ArchiveIOException> { bad.read(into, 0, 8) }.cause)
        assertSame(original, assertFailsWith<ArchiveIOException> { bad.close() }.cause)
        val target = Buffer()
        target.asByteSink().write(byteArrayOf(9, 8, 7, 6), 1, 2)
        assertContentEquals(byteArrayOf(8, 7), target.readByteArray())
    }

    @kotlin.test.Test
    fun decompressesIntoARawSinkInChunks() {
        val data = kotlin.random.Random(11).nextBytes(3_000_000)
        for (codec in listOf(io.github.yuroyami.archivekodec.Codecs.GZIP, io.github.yuroyami.archivekodec.Codecs.LZ4)) {
            val compressed = kotlinx.io.Buffer()
            val size = codec.compress(kotlinx.io.Buffer().apply { write(data) }, compressed)
            kotlin.test.assertEquals(compressed.size, size)
            var writes = 0
            val target = kotlinx.io.Buffer()
            val counting = object : kotlinx.io.RawSink {
                override fun write(source: kotlinx.io.Buffer, byteCount: Long) { writes++; target.write(source, byteCount) }
                override fun flush() {}
                override fun close() {}
            }
            kotlin.test.assertEquals(data.size.toLong(), codec.decompress(compressed, counting))
            kotlin.test.assertContentEquals(data, target.readByteArray())
            if (codec === io.github.yuroyami.archivekodec.Codecs.GZIP) kotlin.test.assertTrue(writes >= 2, "gzip wrote $writes times")
        }
    }

    @kotlin.test.Test
    fun sinkFailuresKeepTheirCause() {
        val original = IOException("disk full")
        val failing = object : RawSource, kotlinx.io.RawSink {
            override fun readAtMostTo(sink: Buffer, byteCount: Long): Long = -1
            override fun write(source: Buffer, byteCount: Long) = throw original
            override fun flush() {}
            override fun close() {}
        }
        val gz = Buffer().apply { write(Codecs.GZIP.compress("payload".encodeToByteArray())) }
        assertSame(original, assertFailsWith<ArchiveIOException> { Codecs.GZIP.decompress(gz, failing as kotlinx.io.RawSink) }.cause)
    }
}
