package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * zstd's levels in the zstd encoder: every strategy from the negative levels' fast parser to
 * btultra2, on inputs that exercise raw, RLE and treeless literals, repeat offsets, tables reused
 * across blocks, raw blocks between compressed ones, and frames larger than the window.
 */
class ZstdLevelsTest {
    private val random = Random(13)
    private val words = listOf("lorem", "ipsum", "dolor", "sit", "amet", "archive", "kodec", "the", "of", "and", "\n")
    private val text = buildString { while (length < 150_000) append(words[random.nextInt(words.size)]).append(' ') }.encodeToByteArray()
    private val noise = random.nextBytes(140_000)
    private val inputs = mapOf(
        "empty" to ByteArray(0), "one" to byteArrayOf(7), "short" to "abcabcabcabd".encodeToByteArray(),
        "text" to text, "runs" to ByteArray(300_000) { (it / 5000).toByte() }, "same" to ByteArray(200_000) { 9 },
        "noise" to noise,
        "mixed" to text.copyOf(40_000) + noise.copyOf(30_000) + text.copyOfRange(500, 40_500) + ByteArray(3000) +
            ByteArray(20_000) { (it % 7).toByte() } + text.copyOfRange(9, 60_000),
    )

    @Test
    fun everyLevelRoundTrips() {
        for ((name, data) in inputs) {
            for (level in ZstdOptions.LEVELS) {
                val packed = Codecs.ZSTD.compress(data, ZstdOptions { this.level = level })
                assertContentEquals(data, Codecs.ZSTD.decompress(packed), "$name level $level")
            }
        }
    }

    @Test
    fun framesLargerThanTheWindowRoundTrip() {
        // Over 8 MiB, so the frame declares its window and matches stay inside it.
        val block = text + noise.copyOf(50_000)
        val big = ByteArray(9_000_000) { block[it % block.size] }
        for (level in listOf(-3, 3, 9, 16)) {
            val packed = Codecs.ZSTD.compress(big, ZstdOptions { this.level = level })
            assertContentEquals(big, Codecs.ZSTD.decompress(packed), "level $level")
        }
    }

    @Test
    fun sessionsWithOptionsMatchTheirInput() {
        val data = text + noise + text
        for (options in listOf(ZstdOptions { level = -5 }, ZstdOptions { level = 12 }, ZstdOptions { level = 19 }, LevelOptions(4))) {
            val out = Sink()
            val session = Codecs.ZSTD.encoder(out, options)
            var at = 0
            while (at < data.size) {
                val n = minOf(7000, data.size - at)
                session.write(data, at, n)
                at += n
            }
            session.finish()
            assertContentEquals(data, Codecs.ZSTD.decompress(out.bytes()), "$options")
        }
    }

    @Test
    fun higherLevelsCompressBetterAndBadOptionsAreRejected() {
        val data = inputs.getValue("mixed")
        // Not every step is smaller: zstd's middle levels skip faster over noise, and so lose
        // more on this input than level 3 does, in zstd's own output as in this encoder's.
        val sizes = listOf(-7, 1, 19).map { Codecs.ZSTD.compress(data, ZstdOptions { level = it }).size }
        assertTrue(sizes.zipWithNext().all { (a, b) -> b < a }, "sizes at -7, 1, 19: $sizes")
        assertContentEquals(Codecs.ZSTD.compress(data), Codecs.ZSTD.compress(data, ZstdOptions()))
        assertContentEquals(Codecs.ZSTD.compress(data, LevelOptions(0)), Codecs.ZSTD.compress(data, LevelOptions(3)))
        assertFailsWith<IllegalArgumentException> { ZstdOptions { level = 23 } }
        assertFailsWith<IllegalArgumentException> { ZstdOptions { level = -8 } }
        assertFailsWith<IllegalArgumentException> { Codecs.ZSTD.compress(data, LevelOptions(23)) }
        assertFailsWith<IllegalArgumentException> { Codecs.ZSTD.compress(data, io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions()) }
    }

    private class Sink : ByteSink {
        private val out = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(1024)
        override fun write(bytes: ByteArray, offset: Int, length: Int) { out.append(bytes, offset, length) }
        fun bytes(): ByteArray = out.takeByteArray()
    }
}
