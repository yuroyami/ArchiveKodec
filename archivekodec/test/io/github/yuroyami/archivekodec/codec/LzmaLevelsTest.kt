package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * xz's presets in the LZMA, LZMA2, xz and lzip encoders: the fast parser (0 to 3), the binary
 * tree and optimal parser (4 to 9, and extreme), LZMA2 chunks that keep their state, and
 * chunks stored uncompressed between compressed ones.
 */
class LzmaLevelsTest {
    private val random = Random(11)
    private val words = listOf("lorem", "ipsum", "dolor", "sit", "amet", "archive", "kodec", "the", "of", "and", "\n")
    private val text = buildString { while (length < 120_000) append(words[random.nextInt(words.size)]).append(' ') }.encodeToByteArray()
    private val noise = random.nextBytes(70_000)
    private val inputs = mapOf(
        "empty" to ByteArray(0), "one" to byteArrayOf(7), "short" to "abcabcabcabd".encodeToByteArray(),
        "text" to text, "runs" to ByteArray(90_000) { (it / 5000).toByte() },
        "mixed" to text.copyOf(40_000) + noise.copyOf(30_000) + text.copyOfRange(500, 40_500) + ByteArray(3000),
    )
    private val codecs = listOf(Codecs.LZMA, Codecs.LZMA2, Codecs.XZ, Codecs.LZIP)

    @Test
    fun everyLevelRoundTripsInEveryFormat() {
        for ((name, data) in inputs) {
            for (codec in codecs) {
                for (level in LzmaOptions.LEVELS) {
                    val packed = codec.compress(data, LzmaOptions { this.level = level })
                    assertContentEquals(data, codec.decompress(packed), "${codec.id} $name level $level")
                }
                for (level in listOf(3, 5, 9)) {
                    val packed = codec.compress(data, LzmaOptions { this.level = level; extreme = true })
                    assertContentEquals(data, codec.decompress(packed), "${codec.id} $name level $level extreme")
                }
            }
        }
    }

    @Test
    fun lzma2ChunksKeepTheStateAndSurviveStoredChunks() {
        // Over 2 MiB, so several chunks, with incompressible stretches that are stored and reset the state.
        val big = ByteArray(0) + text + random.nextBytes(300_000) + text + text + random.nextBytes(200_000) +
            ByteArray(2_500_000) { (it % 251).toByte() } + text
        for (codec in listOf(Codecs.LZMA2, Codecs.XZ)) {
            for (level in listOf(1, 6)) {
                val packed = codec.compress(big, LzmaOptions { this.level = level })
                assertContentEquals(big, codec.decompress(packed), "${codec.id} level $level")
            }
        }
    }

    @Test
    fun sessionsWithOptionsMatchTheirInput() {
        val data = text + noise + text
        for (codec in codecs) {
            for (options in listOf(LzmaOptions { level = 0 }, LzmaOptions { level = 6 }, LevelOptions(4))) {
                val out = Sink()
                val session = codec.encoder(out, options)
                var at = 0
                while (at < data.size) {
                    val n = minOf(7000, data.size - at)
                    session.write(data, at, n)
                    at += n
                }
                session.finish()
                assertContentEquals(data, codec.decompress(out.bytes()), "${codec.id} $options")
            }
        }
    }

    @Test
    fun higherLevelsCompressBetterAndBadOptionsAreRejected() {
        val data = inputs.getValue("mixed")
        val fast = Codecs.XZ.compress(data, LzmaOptions { level = 0 }).size
        val normal = Codecs.XZ.compress(data, LzmaOptions { level = 6 }).size
        assertTrue(normal < fast, "level 0: $fast, level 6: $normal")
        assertFailsWith<IllegalArgumentException> { LzmaOptions { level = 10 } }
        assertFailsWith<IllegalArgumentException> { Codecs.XZ.compress(data, LevelOptions(-1)) }
        assertFailsWith<IllegalArgumentException> { Codecs.XZ.compress(data, LevelOptions(10)) }
    }

    private class Sink : ByteSink {
        private val out = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(1024)
        override fun write(bytes: ByteArray, offset: Int, length: Int) { out.append(bytes, offset, length) }
        fun bytes(): ByteArray = out.takeByteArray()
    }
}
