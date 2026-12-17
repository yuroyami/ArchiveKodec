package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.ppmd.Ppmd7z
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdOptions
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdRestore
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 7-Zip's PPMd levels: ZIP's var.I through the codec and 7z's var.H through [Ppmd7z], each
 * level's order and memory as 7-Zip writes them, the memory shrunk for small inputs, and
 * sessions with options giving `compress`'s output.
 */
class PpmdLevelsTest {
    private val random = Random(21)
    private val words = listOf("lorem", "ipsum", "dolor", "sit", "amet", "archive", "kodec", "the", "of", "and", "\n")
    private val text = buildString { while (length < 120_000) append(words[random.nextInt(words.size)]).append(' ') }.encodeToByteArray()
    private val inputs = mapOf(
        "empty" to ByteArray(0), "one" to byteArrayOf(7), "text" to text, "noise" to random.nextBytes(40_000),
        "mixed" to text.copyOf(30_000) + random.nextBytes(10_000) + ByteArray(5000) + text.copyOfRange(7, 50_000),
    )

    @Test
    fun everyLevelRoundTripsInBothVariants() {
        for ((name, data) in inputs) {
            for (level in PpmdOptions.LEVELS) {
                val options = PpmdOptions { this.level = level }
                assertContentEquals(data, Codecs.PPMD.decompress(Codecs.PPMD.compress(data, options)), "var.I $name level $level")
                val packed = Ppmd7z.compress(data, options)
                val properties = Ppmd7z.properties(options, data.size.toLong())
                assertContentEquals(data, Ppmd7z.decompress(packed, properties, data.size.toLong(), ArchiveLimits.DEFAULT), "var.H $name level $level")
            }
        }
    }

    @Test
    fun levelsChooseSevenZipsOrderAndMemory() {
        val big = 100_000_000L
        for (level in PpmdOptions.LEVELS) {
            val header = Codecs.PPMD.compress(text.copyOf(10), PpmdOptions { this.level = level; memoryMiB = 1 })
            assertEquals(3 + level, (header[0].toInt() and 0xF) + 1, "var.I order at level $level")
            assertEquals(if (level >= 7) 1 else 0, (header[1].toInt() and 0xF0) ushr 4, "var.I restore at level $level")
            val properties = Ppmd7z.properties(PpmdOptions { this.level = level }, big)
            assertEquals(listOf(4, 4, 5, 5, 6, 8, 16, 24, 32)[level - 1], properties[0].toInt())
            assertEquals(1 shl (19 + level), le32(properties, 1), "var.H memory at level $level")
        }
        // Small inputs shrink the memory as 7-Zip does: 16 times the input, rounded up.
        assertEquals(1 shl 19, le32(Ppmd7z.properties(PpmdOptions { level = 9 }, 20_000), 1))
        assertEquals(1 shl 16, le32(Ppmd7z.properties(PpmdOptions { level = 9 }, 1000), 1))
        val zip = Codecs.PPMD.compress(ByteArray(300_000) { text[it % text.size] }, PpmdOptions { level = 9 })
        assertEquals(8, (((zip[0].toInt() and 0xFF) or ((zip[1].toInt() and 0xFF) shl 8)) ushr 4 and 0xFF) + 1)
    }

    @Test
    fun sessionsWithOptionsMatchCompress() {
        val data = inputs.getValue("mixed") + text
        for (options in listOf(PpmdOptions { level = 1 }, PpmdOptions { level = 7 }, PpmdOptions { order = 3; memoryMiB = 2 }, LevelOptions(4))) {
            val out = Sink()
            val session = Codecs.PPMD.encoder(out, options)
            var at = 0
            while (at < data.size) {
                val n = minOf(9000, data.size - at)
                session.write(data, at, n)
                at += n
            }
            session.finish()
            assertContentEquals(Codecs.PPMD.compress(data, options), out.bytes(), "$options")
        }
    }

    @Test
    fun higherLevelsCompressBetterAndBadOptionsAreRejected() {
        // Random words gain nothing from long contexts; repeated passages do.
        val passages = ByteArray(200_000) { text[(it % 20_000) + (it / 50_000) * 7] }
        val sizes = listOf(1, 5, 9).map { Codecs.PPMD.compress(passages, PpmdOptions { level = it }).size }
        assertTrue(sizes.zipWithNext().all { (a, b) -> b < a }, "var.I sizes at 1, 5, 9: $sizes")
        val cutOff = Codecs.PPMD.compress(text, PpmdOptions { level = 3; restore = PpmdRestore.CUT_OFF })
        assertEquals(1, (cutOff[1].toInt() and 0xF0) ushr 4, "an explicit restore method replaces the level's")
        assertContentEquals(text, Codecs.PPMD.decompress(cutOff))
        assertFailsWith<IllegalArgumentException> { PpmdOptions { level = 0 } }
        assertFailsWith<IllegalArgumentException> { PpmdOptions { order = 65 } }
        assertFailsWith<IllegalArgumentException> { PpmdOptions { memoryMiB = 257 } }
        assertFailsWith<IllegalArgumentException> { Codecs.PPMD.compress(text, PpmdOptions { order = 17 }) }
        assertFailsWith<IllegalArgumentException> { Codecs.PPMD.compress(text, LevelOptions(10)) }
    }

    private fun le32(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
        ((bytes[at + 2].toInt() and 0xFF) shl 16) or ((bytes[at + 3].toInt() and 0xFF) shl 24)

    private class Sink : ByteSink {
        private val out = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(1024)
        override fun write(bytes: ByteArray, offset: Int, length: Int) { out.append(bytes, offset, length) }
        fun bytes(): ByteArray = out.takeByteArray()
    }
}
