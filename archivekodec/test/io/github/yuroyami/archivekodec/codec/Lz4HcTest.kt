package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.codec.lz4.Lz4
import io.github.yuroyami.archivekodec.codec.lz4.Lz4BlockSize
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** LZ4 levels 3 to 12 (LZ4HC): conformant blocks on every kind of input, and smaller output. */
class Lz4HcTest {
    private fun inputs(): Map<String, ByteArray> {
        val random = Random(7)
        val words = listOf("lorem", "ipsum", "dolor", "sit", "amet", "archive", "kodec", "the", "of", "and")
        val text = buildString { while (length < 200_000) append(words[random.nextInt(words.size)]).append(' ') }.encodeToByteArray()
        val runs = ByteArray(150_000) { (it / 3000).toByte() }
        val period = ByteArray(150_000) { (it % 7 * 31).toByte() }
        val noise = random.nextBytes(80_000)
        val mixed = text.copyOf(60_000) + noise.copyOf(20_000) + runs.copyOf(30_000) + text.copyOfRange(1000, 61_000)
        // A repeat at exactly 64 KiB and just beyond it.
        val far = random.nextBytes(70_000).let { it + it.copyOf(5000) }
        return mapOf(
            "empty" to ByteArray(0), "one" to byteArrayOf(1), "twelve" to ByteArray(12) { 'a'.code.toByte() },
            "thirteen" to ByteArray(13) { 'a'.code.toByte() }, "short text" to text.copyOf(100),
            "text" to text, "runs" to runs, "period" to period, "noise" to noise, "mixed" to mixed, "far" to far,
        )
    }

    @Test
    fun everyLevelRoundTripsEveryInput() {
        for ((name, data) in inputs()) {
            for (level in Lz4Options.LEVELS) {
                for (linked in listOf(false, true)) {
                    val options = Lz4Options { this.level = level; linkedBlocks = linked; blockSize = Lz4BlockSize.KB_64 }
                    val packed = Lz4.frameCompress(data, options)
                    assertContentEquals(data, Lz4.frameDecompress(packed), "$name, level $level, linked $linked")
                }
            }
        }
    }

    @Test
    fun higherLevelsCompressBetter() {
        val data = inputs().getValue("mixed")
        val fast = Lz4.frameCompress(data).size
        val hc = Lz4.frameCompress(data, Lz4Options { level = 9 }).size
        val optimal = Lz4.frameCompress(data, Lz4Options { level = 12 }).size
        assertTrue(hc < fast && optimal <= hc, "level 1: $fast, 9: $hc, 12: $optimal")
    }

    @Test
    fun levelsOutsideOneToTwelveAreRejected() {
        assertFailsWith<IllegalArgumentException> { Lz4Options { level = 0 } }
        assertFailsWith<IllegalArgumentException> { Lz4Options { level = 13 } }
    }
}
