package io.github.yuroyami.archivekodec.parallel

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.IndependentChunks
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.SplittableDecoder
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import io.github.yuroyami.archivekodec.codec.lzma.XzFilter
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Runs on Dispatchers.Default, whose threads are real on the JVM. */
class ParallelCodecsTest {
    /** Text-like input that compresses, with a random stretch that does not. */
    private fun input(size: Int, seed: Int = 1): ByteArray {
        val random = Random(seed)
        val words = listOf("archive ", "kodec ", "parallel ", "chunk ", "frame ", "block ", "\n")
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            if (random.nextInt(40) == 0) {
                val n = minOf(size - at, random.nextInt(64, 512))
                for (i in 0 until n) out[at + i] = random.nextInt(256).toByte()
                at += n
            } else {
                for (c in words[random.nextInt(words.size)]) if (at < size) out[at++] = c.code.toByte()
            }
        }
        return out
    }

    /** What the codec's own session writes for [data] in one write. */
    private fun session(codec: Codec, data: ByteArray, options: CodecOptions?): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val sink = ByteSink { bytes, offset, length -> out.write(bytes, offset, length) }
        val session = if (options == null) codec.encoder(sink) else codec.encoder(sink, options)
        session.write(data, 0, data.size)
        session.finish()
        return out.toByteArray()
    }

    private fun checkCompress(codec: Codec, options: CodecOptions?, sizes: List<Int>) = runBlocking {
        val probe = if (options == null) codec.encoder(ByteSink { _, _, _ -> }) else codec.encoder(ByteSink { _, _, _ -> }, options)
        val chunk = (probe as IndependentChunks).chunkSize
        assertTrue(sizes.any { it > 2 * chunk }, "${codec.id} $options: some input spans several chunks of $chunk")
        for (size in sizes) {
            val data = input(size, size)
            val parallel = ParallelCodecs.compress(codec, data, options, parallelism = 3)
            assertContentEquals(session(codec, data, options), parallel, "${codec.id} $options, $size bytes")
            assertContentEquals(data, codec.decompress(parallel, ArchiveLimits.UNBOUNDED), "${codec.id} round trip, $size bytes")
            assertContentEquals(data, ParallelCodecs.decompress(codec, parallel, ArchiveLimits.UNBOUNDED), "${codec.id} parallel round trip")
        }
    }

    @Test
    fun zstdGivesTheSessionBytes() {
        val sizes = listOf(0, 1, 1000, (1 shl 20) - 1, 1 shl 20, (1 shl 20) + 1, 3 * (1 shl 20) + 12345)
        checkCompress(Codecs.ZSTD, null, sizes)
        checkCompress(Codecs.ZSTD, ZstdOptions { level = 1 }, sizes)
        checkCompress(Codecs.ZSTD, LevelOptions(9), listOf(2 * (1 shl 20) + 7))
    }

    @Test
    fun xzGivesTheSessionBytes() {
        val sizes = listOf(0, 1, 100_000, 300_000, 1_000_001)
        checkCompress(Codecs.XZ, LzmaOptions { level = 1; blockSize = 100_000 }, sizes)
        checkCompress(Codecs.XZ, LzmaOptions { level = 1; blockSize = 65_536; filters = listOf(XzFilter.Delta(4)) }, listOf(400_000))
        checkCompress(Codecs.XZ, null, listOf(5 * (1 shl 20) + 3))
    }

    @Test
    fun lz4AndLzipAndLznt1GiveTheSessionBytes() {
        checkCompress(Codecs.LZ4, null, listOf(0, 10, 9 * (1 shl 20) + 1))
        checkCompress(Codecs.LZIP, LevelOptions(0), listOf(0, 10, 5 * (1 shl 20) + 1))
        checkCompress(Codecs.LZNT1, null, listOf(0, 10, 200_000))
    }

    @Test
    fun otherCodecsRunTheirSession() = runBlocking {
        val data = input(500_000)
        for (codec in listOf(Codecs.GZIP, Codecs.BZIP2)) {
            assertContentEquals(session(codec, data, null), ParallelCodecs.compress(codec, data))
            assertContentEquals(data, ParallelCodecs.decompress(codec, codec.compress(data)))
        }
    }

    @Test
    fun theTotalIsCheckedBeforeAnyPartIsDecoded() = runBlocking {
        val data = input(3 * (1 shl 20))
        for (codec in listOf(Codecs.ZSTD, Codecs.XZ)) {
            val packed = ParallelCodecs.compress(codec, data, if (codec == Codecs.XZ) LzmaOptions { level = 0; blockSize = 1 shl 20 } else null)
            assertFailsWith<DecompressionBombException> {
                ParallelCodecs.decompress(codec, packed, ArchiveLimits { maxUncompressedBytes = data.size - 1L })
            }
            assertFailsWith<DecompressionBombException> {
                ParallelCodecs.decompress(codec, packed, ArchiveLimits { maxCompressionRatio = 1 })
            }
            assertContentEquals(data, ParallelCodecs.decompress(codec, packed, ArchiveLimits { maxUncompressedBytes = data.size.toLong() }))
            assertTrue((codec as SplittableDecoder).parts(packed)!!.size >= 3, "${codec.id} splits into parts")
        }
    }

    @Test
    fun aDamagedPartFailsAsTheOneThreadDecoderFails() = runBlocking {
        val data = input(3 * (1 shl 20))
        for (codec in listOf(Codecs.ZSTD, Codecs.XZ)) {
            val packed = ParallelCodecs.compress(codec, data, if (codec == Codecs.XZ) LzmaOptions { level = 0; blockSize = 1 shl 20 } else null)
            for (at in listOf(packed.size / 2, packed.size / 3, packed.size - 40)) {
                val damaged = packed.copyOf()
                damaged[at] = (damaged[at].toInt() xor 0x10).toByte()
                assertFailsWith<ArchiveException>("${codec.id} at $at") { codec.decompress(damaged, ArchiveLimits.UNBOUNDED) }
                assertFailsWith<ArchiveException>("${codec.id} parallel at $at") {
                    ParallelCodecs.decompress(codec, damaged, ArchiveLimits.UNBOUNDED)
                }
            }
        }
    }

    @Test
    fun xzStreamsWithPaddingOrSeveralStreamsDecodeOnOneThread() = runBlocking {
        val a = input(200_000, 7)
        val b = input(150_000, 8)
        val options = LzmaOptions { level = 0; blockSize = 50_000 }
        val joined = Codecs.XZ.compress(a, options) + ByteArray(4) + Codecs.XZ.compress(b, options)
        assertContentEquals(a + b, ParallelCodecs.decompress(Codecs.XZ, joined))
        assertTrue(Codecs.XZ.decompress(joined).contentEquals(a + b))
    }
}
