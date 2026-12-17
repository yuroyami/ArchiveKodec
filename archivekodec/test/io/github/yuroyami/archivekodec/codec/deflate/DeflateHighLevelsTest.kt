package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.LevelOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Levels 10 to 12 (libdeflate's near-optimal parser) and the Zopfli mode: round trips, sessions, wrappers. */
class DeflateHighLevelsTest {

    private val samples = listOf(
        ByteArray(0),
        "a".encodeToByteArray(),
        "ab".repeat(2000).encodeToByteArray(),
        ByteArray(70_000) { 0 },
        text(40_000),
        noise(20_000),
    )

    private val settings: List<CodecOptions> = listOf(
        LevelOptions(10), LevelOptions(11), LevelOptions(12),
        DeflateOptions { iterations = 1 }, DeflateOptions { level = 12; iterations = 3 },
    )

    @Test
    fun everySettingRoundTripsThroughEveryWrapper() {
        for (codec in listOf<Codec>(Codecs.DEFLATE, Codecs.ZLIB, Codecs.GZIP)) {
            for (options in settings) {
                for (sample in samples) {
                    val packed = codec.compress(sample, options)
                    assertContentEquals(sample, codec.decompress(packed), "${codec.id} $options size ${sample.size}")
                }
            }
        }
    }

    @Test
    fun sessionsSpanChunksAndKeepHistory() {
        // Larger than the 300,000-byte chunk of levels 10 to 12, so a chunk boundary falls inside.
        val data = text(700_000)
        for (options in listOf(LevelOptions(11), DeflateOptions { iterations = 1 })) {
            val out = ArrayList<Byte>()
            val session = Codecs.GZIP.encoder(ByteSink { bytes, offset, length -> for (i in offset until offset + length) out += bytes[i] }, options)
            var at = 0
            while (at < data.size) {
                val n = minOf(65_521, data.size - at)
                session.write(data, at, n)
                at += n
            }
            session.finish()
            assertContentEquals(data, Codecs.GZIP.decompress(out.toByteArray()), "$options")
        }
    }

    @Test
    fun higherSettingsAreNoLargerOnText() {
        val data = text(120_000)
        val nine = Codecs.DEFLATE.compress(data, LevelOptions(9)).size
        val twelve = Codecs.DEFLATE.compress(data, LevelOptions(12)).size
        val zopfli = Codecs.DEFLATE.compress(data, DeflateOptions { iterations = 5 }).size
        assertTrue(twelve <= nine, "level 12 $twelve vs level 9 $nine")
        assertTrue(zopfli <= twelve + twelve / 100, "zopfli $zopfli vs level 12 $twelve")
    }

    @Test
    fun strategiesOtherThanDefaultAreRejected() {
        assertFailsWith<IllegalArgumentException> { DeflateOptions { level = 10; strategy = DeflateStrategy.HUFFMAN_ONLY } }
        assertFailsWith<IllegalArgumentException> { DeflateOptions { iterations = 2; strategy = DeflateStrategy.HUFFMAN_ONLY } }
        assertFailsWith<IllegalArgumentException> { DeflateOptions { iterations = -1 } }
    }

    private fun text(n: Int): ByteArray {
        val words = listOf("archive", "the", "of", "stream", "block", "match", "Huffman", "length", "window", "zip", "\n")
        var x = 7
        val sb = StringBuilder()
        while (sb.length < n) {
            x = x * 1103515245 + 12345
            sb.append(words[(x ushr 16) % words.size]).append(' ')
        }
        return sb.substring(0, n).encodeToByteArray()
    }

    private fun noise(n: Int): ByteArray {
        var x = 0x12345678
        return ByteArray(n) {
            x = x * 1103515245 + 12345
            (x ushr 16).toByte()
        }
    }
}
