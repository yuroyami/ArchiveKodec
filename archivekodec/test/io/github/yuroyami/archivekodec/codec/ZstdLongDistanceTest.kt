package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * zstd's long-distance matching (`zstd --long`): every strategy round-trips with it, and a repeat
 * farther back than the level's own window is found.
 */
class ZstdLongDistanceTest {
    private val random = Random(29)
    private val words = listOf("lorem", "ipsum", "dolor", "sit", "amet", "archive", "kodec", "the", "of", "and", "\n")
    private val noise = random.nextBytes(300_000)
    private val text = buildString { while (length < 2_600_000) append(words[random.nextInt(words.size)]).append(' ') }.encodeToByteArray()
    // The noise again 2.6 MB later: past the 2 MiB window of levels up to 7 without --long.
    private val data = noise + text + noise + text.copyOf(50_000)

    @Test
    fun everyStrategyRoundTripsAndFindsTheDistantRepeat() {
        for (level in listOf(-3, 1, 3, 6, 13, 16, 19)) {
            val long = Codecs.ZSTD.compress(data, ZstdOptions { this.level = level; longDistance = true })
            assertContentEquals(data, Codecs.ZSTD.decompress(long), "level $level")
            if (level <= 6) {
                val plain = Codecs.ZSTD.compress(data, ZstdOptions { this.level = level })
                assertTrue(long.size + 250_000 < plain.size, "level $level: ${long.size} with --long, ${plain.size} without")
            }
        }
    }

    @Test
    fun optionsCarryTheFlag() {
        val options = ZstdOptions { level = 9; longDistance = true }
        assertTrue(options.longDistance)
        assertEquals(options, options.copy())
        assertNotEquals(options, options.copy { longDistance = false })
        assertEquals("ZstdOptions(level=9, longDistance=true)", options.toString())
        assertEquals(false, ZstdOptions.DEFAULT.longDistance)
    }
}
