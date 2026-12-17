package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * brotli's qualities in the brotli encoder: every quality one-shot and as a session over more
 * than 3 MiB, the window option, the smallest inputs (checked byte for byte against
 * `brotli -q N`, on a file and on a pipe), flushes, and bad options.
 */
class BrotliLevelsTest {
    private val random = Random(17)
    private val words = listOf("lorem", "ipsum", "dolor", "sit", "amet", "archive", "kodec", "the", "of", "and", "\n")
    private val text = buildString { while (length < 120_000) append(words[random.nextInt(words.size)]).append(' ') }.encodeToByteArray()
    private val noise = random.nextBytes(60_000)
    private val mixed = text.copyOf(40_000) + noise.copyOf(20_000) + text.copyOfRange(500, 40_500) + ByteArray(3000) +
        ByteArray(20_000) { (it % 7).toByte() } + text.copyOfRange(9, 60_000)

    @Test
    fun everyQualityRoundTrips() {
        for (quality in BrotliOptions.QUALITIES) {
            for (data in listOf(text, noise, mixed)) {
                val packed = Codecs.BROTLI.compress(data, BrotliOptions { this.quality = quality })
                assertContentEquals(data, Codecs.BROTLI.decompress(packed), "quality $quality, ${data.size} bytes")
            }
        }
    }

    @Test
    fun sessionsOverThreeMiBRoundTrip() {
        // Text with runs and noise between, past several meta-blocks and the 512 KiB pieces of
        // qualities 0 and 1, written in uneven pieces.
        val block = text + noise.copyOf(4000) + ByteArray(5000) { (it / 100).toByte() }
        val big = ByteArray(3_300_000) { block[it % block.size] }
        for (quality in BrotliOptions.QUALITIES) {
            val out = Sink()
            val session = Codecs.BROTLI.encoder(out, LevelOptions(quality))
            var at = 0
            var n = 0
            while (at < big.size) {
                val length = minOf(1000 + 37_000 * (n++ % 5), big.size - at)
                session.write(big, at, length)
                at += length
            }
            session.finish()
            assertContentEquals(big, Codecs.BROTLI.decompress(out.bytes()), "quality $quality")
        }
    }

    @Test
    fun sessionsDoNotDependOnTheWriteSizes() {
        for (quality in listOf(0, 1, 2, 5, 9, 10, 11)) {
            val whole = Sink()
            Codecs.BROTLI.encoder(whole, BrotliOptions { this.quality = quality }).apply { write(mixed); finish() }
            val pieces = Sink()
            val session = Codecs.BROTLI.encoder(pieces, BrotliOptions { this.quality = quality })
            for (start in mixed.indices step 999) session.write(mixed, start, minOf(999, mixed.size - start))
            session.finish()
            assertContentEquals(whole.bytes(), pieces.bytes(), "quality $quality")
        }
    }

    @Test
    fun flushesKeepTheStreamWhole() {
        for (quality in listOf(0, 1, 3, 4, 7, 10, 11)) {
            val out = Sink()
            val session = Codecs.BROTLI.encoder(out, BrotliOptions { this.quality = quality })
            session.flush()
            for (start in mixed.indices step 20_000) {
                session.write(mixed, start, minOf(20_000, mixed.size - start))
                session.flush()
                session.flush()
            }
            session.finish()
            session.finish()
            assertContentEquals(mixed, Codecs.BROTLI.decompress(out.bytes()), "quality $quality")
            assertFailsWith<IllegalStateException> { session.write(mixed) }
        }
    }

    @Test
    fun theWindowOption() {
        for (quality in listOf(0, 1, 2, 5, 9, 10, 11)) {
            for (window in listOf(10, 16, 24)) {
                val options = BrotliOptions { this.quality = quality; this.window = window }
                val packed = Codecs.BROTLI.compress(mixed, options)
                assertContentEquals(mixed, Codecs.BROTLI.decompress(packed), "quality $quality, window $window")
                // Qualities 0 and 1 declare at least 18 bits, as brotli does.
                assertEquals(maxOf(window, if (quality < 2) 18 else 10), windowBits(packed), "quality $quality, window $window")
                val out = Sink()
                Codecs.BROTLI.encoder(out, options).apply { write(mixed); finish() }
                assertContentEquals(mixed, Codecs.BROTLI.decompress(out.bytes()), "quality $quality, window $window, session")
            }
        }
        // compress fits the window to the input; a session takes 22.
        assertEquals(17, windowBits(Codecs.BROTLI.compress(text, BrotliOptions { quality = 5 })))
        val out = Sink()
        Codecs.BROTLI.encoder(out, BrotliOptions { quality = 5 }).apply { write(text); finish() }
        assertEquals(22, windowBits(out.bytes()))
    }

    @Test
    fun emptyAndOneByteMatchTheTool() {
        for (quality in BrotliOptions.QUALITIES) {
            val fast = quality < 2
            assertEquals(if (fast) "33" else "a101", hex(Codecs.BROTLI.compress(ByteArray(0), LevelOptions(quality))), "empty, quality $quality")
            assertEquals(if (fast) "0300807803" else "210000047803", hex(Codecs.BROTLI.compress(byteArrayOf(0x78), LevelOptions(quality))),
                "one byte, quality $quality")
            assertEquals("0f00807803", hex(Codecs.BROTLI.compress(byteArrayOf(0x78), BrotliOptions { this.quality = quality; window = 24 })))
            // On a pipe the tool does not know the size; a session matches it at window 22.
            val empty = Sink()
            Codecs.BROTLI.encoder(empty, LevelOptions(quality)).finish()
            assertEquals("3b", hex(empty.bytes()), "empty session, quality $quality")
            val one = Sink()
            Codecs.BROTLI.encoder(one, LevelOptions(quality)).apply { write(byteArrayOf(0x78)); finish() }
            assertEquals("0b00807803", hex(one.bytes()), "one-byte session, quality $quality")
        }
    }

    @Test
    fun higherQualitiesCompressBetterAndBadOptionsAreRejected() {
        val sizes = listOf(0, 2, 5, 9, 11).map { Codecs.BROTLI.compress(mixed, BrotliOptions { quality = it }).size }
        assertTrue(sizes.zipWithNext().all { (a, b) -> b < a }, "sizes at 0, 2, 5, 9, 11: $sizes")
        assertContentEquals(Codecs.BROTLI.compress(mixed), Codecs.BROTLI.compress(mixed, BrotliOptions()))
        assertContentEquals(Codecs.BROTLI.compress(mixed, LevelOptions(11)), Codecs.BROTLI.compress(mixed, BrotliOptions.DEFAULT))
        assertEquals(BrotliOptions { quality = 7; window = 20 }, BrotliOptions { quality = 7 }.copy { window = 20 })
        assertEquals(0..11, Codecs.BROTLI.levels)
        assertFailsWith<IllegalArgumentException> { BrotliOptions { quality = 12 } }
        assertFailsWith<IllegalArgumentException> { BrotliOptions { quality = -1 } }
        assertFailsWith<IllegalArgumentException> { BrotliOptions { window = 9 } }
        assertFailsWith<IllegalArgumentException> { BrotliOptions { window = 25 } }
        assertFailsWith<IllegalArgumentException> { Codecs.BROTLI.compress(mixed, LevelOptions(12)) }
        assertFailsWith<IllegalArgumentException> { Codecs.BROTLI.compress(mixed, LevelOptions(-1)) }
        assertFailsWith<IllegalArgumentException> { Codecs.BROTLI.encoder(Sink(), LevelOptions(12)) }
        assertFailsWith<IllegalArgumentException> { Codecs.BROTLI.compress(mixed, io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions()) }
    }

    /** The window bits a stream's header declares (RFC 7932 section 9.1). */
    private fun windowBits(stream: ByteArray): Int {
        val b = stream[0].toInt() and 0xFF
        if (b and 1 == 0) return 16
        val n = (b ushr 1) and 7
        if (n != 0) return 17 + n
        val m = (b ushr 4) and 7
        return if (m == 0) 17 else 8 + m
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private class Sink : ByteSink {
        private val out = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(1024)
        override fun write(bytes: ByteArray, offset: Int, length: Int) { out.append(bytes, offset, length) }
        fun bytes(): ByteArray = out.takeByteArray()
    }
}
