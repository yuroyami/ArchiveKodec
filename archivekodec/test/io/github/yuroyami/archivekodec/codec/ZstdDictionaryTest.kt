package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdDictionary
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * zstd dictionaries (design/stage-7-read-everything.md, step 5): frames `zstd -D` wrote decode,
 * frames written with a dictionary round-trip at every level, and training picks the content
 * `zstd --train` picks. The fixtures come from the zstd 1.5.5 CLI, on the records [record] makes,
 * one file each, named r000, r001 and on.
 */
@OptIn(ExperimentalEncodingApi::class)
class ZstdDictionaryTest {
    private val words = listOf("archive", "kodec", "stream", "frame", "block", "window", "table", "offset", "literal", "match", "dictionary", "sample")

    /** A small JSON record, much like its neighbours: what dictionaries are for. */
    private fun record(i: Int): ByteArray {
        var state = i * 2654435761L.toInt() + 17
        fun next(n: Int): Int { state = state * 1103515245 + 12345; return (state ushr 8) % n }
        return buildString {
            append("{\"id\":").append(i * 7919 % 100_003).append(",\"user\":\"user-").append(i).append("\",\"email\":\"user").append(i).append("@example.com\",")
            append("\"active\":").append(i % 3 != 0).append(",\"roles\":[\"reader\"").append(if (i % 4 == 0) ",\"editor\"" else "").append("],")
            append("\"created\":\"2026-").append((i % 12 + 1).toString().padStart(2, '0')).append('-').append((i % 28 + 1).toString().padStart(2, '0')).append("T12:00:00Z\",\"bio\":\"")
            repeat(8 + next(12)) { append(words[next(words.size)]).append(' ') }
            append("\"}\n")
        }.encodeToByteArray()
    }

    // zstd --train r000 ... r039 --maxdict=1024
    private val trained = ZstdDictionary.of(Base64.decode(
        "N6Qw7AZUmToUEBA+HeABABYBCCGllFKm5Ii2MCwzAgAcFg/DCjXGAAAkQICAN0UuAwMVFiKjkEFB6AwDAhnCIBiCCDGEECUtEZqRmiRJBxS3" +
        "wiKuTQghIiIiIiIiIiJJkqQDAQAAAAQAAAAIAAAAaW9uYXJ5IGZyYW1lIGtvZGVjIGxpdGVyYWwgdGFibGUgc2FtcGxlIGxpdGVyYWwgc3Ry" +
        "ZWFtIGxpdGVyYWwgIn0KeyJpZCI6MTU4MzgsInVzZXIiOiJ1c2VyLTIiLCJlbWFpbCI6InVzZXIyQGV4YW1wbGUuY29tIiwiYWN0aXZlIjp0" +
        "cnVlLCJyb2xlcyI6WyJyZWFkZXIiXSwiY3JlYXRlZCI6IjIwMjYtMDMtMDNUMTI6MDA6MDBaIiwiYmlvIjoiZGljdGlvbmFyeSBhcmNoaXZl" +
        "IGZyYW1lIHdpbmRvdyBsaXRlcmFsIGtvZGVjIGtvZGVjIG9mZnNldCB3aW5kb3cgZnJhbWUga29kZWMgb2Zmc2V0IGZyYW1lIHdpbmRvdyBv" +
        "ZmZzZXQgZnJhbWUgbGl0ZXJhbCBsaXRlcmFsICJ9CnsiaWQiOjg1MDc4LCJ1c2VyIjoidXNlci0zNiIsImVtYWlsIjoidXNlcjM2QGV4YW1w" +
        "bGUuY29tIiwiYWN0aXZlIjpmYWxzZSwicm9sZXMiOlsicmVhZGVyIiwiZWRpdG9yIl0sImNyZWF0ZWQiOiIyMDI2LTAxLTA5VDEyOjAwOjAw" +
        "WiIsImJpbyI6ImFyY2hpdmUgd2luZG93IG9mZnNldHZlIGtvZGVjIHN0cmVhbSB3aW5kb3cgbWF0Y2ggbWF0Y2ggd2luZG93IG9mZnNldCB0" +
        "YWJsZSBrb2RlYyBvZmZzZXQgYmxvY2sgZGljdGlvbmFyeSBrb2RlYyBtYXRjaCBibG9jayBzdHJlYW0gIn0KeyJpZCI6NzkxOTAsInVzZXIi" +
        "OiJ1c2VyLTEwIiwiZW1haWwiOiJ1c2VyMTBAZXhhbXBsZS5jb20iLCJhY3RpdmUiOnRydWUsInJvbGVzIjpbInJlYWRlciJdLCJjcmVhdGVk" +
        "IjoiMjAyNi0xMS0xMVQxMjowMDowMFoiLCJiaW8iOiJvZmZzZXQgbWF0Y2gga29kZWMgc3RyZWFtIG1hdGNoIGxpdGVyYWwgYXJjaGl2ZSBm" +
        "cmFtZSBzYW1wbGUgbWF0Y2ggbGl0ZXJhbCBkaWN0aW9uYXJ5IG1hdGNoICJ9CnsiaWQiOjQ3NTE0LCJ1c2VyIjoidXNlci02IiwiZW1haWwi" +
        "OiJ1c2VyNkBleGFtcGxlLmNvbSIsImFjdGl2ZSI6ZmFsc2UsInJvbGVzIjpbInJlYWRlcg==",
    ))

    // zstd -19 -D trained r045
    private val frame45 = Base64.decode("KLUv/WcGVJk6DgCNAQBwezU2MzQ2NDU0NTAtMTgO/F2tJl/n0qxy0hzlU8QgPNtPocdVnmOINy/SMlAzNHYrsYwpWQ==")

    // zstd -3 -D raw r102, raw holding record(100) and record(101): raw content, a frame with no dictionary ID.
    private val rawContent = record(100) + record(101)
    private val rawFrame102 = Base64.decode("KLUv/WQUALUCACQCeyJpZCI6NzcxNDIyZmFsczctMTlvZmZzZXRtYXRjaCJ9ChMARYuAEEKCFKdP3WBfCSWLQWAHcLx4ETWQvASgloFnMrgMJC4DQELazUOgPpjZMbK6JUw1oQ==")

    // About 1.2 MB of records: past the 512 KiB window of level 1.
    private val many = ByteArrayBuilder(1 shl 20).apply { for (i in 0 until 5000) append(record(i)) }.takeByteArray()

    private fun stream(decoder: Decoder, bytes: ByteArray, step: Int, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray {
        var position = 0
        val out = ByteArrayBuilder(1024)
        val count = decoder.decompress(ByteSource { into, offset, length ->
            if (position == bytes.size) -1 else minOf(length, step, bytes.size - position).also { n ->
                bytes.copyInto(into, offset, position, position + n); position += n
            }
        }, ByteSink { b, o, n -> out.append(b, o, n) }, limits)
        return out.takeByteArray().also { assertEquals(it.size.toLong(), count) }
    }

    /** The order `zstd --train` reads its files in: DiB_shuffle, seeded with 0xFD2FB528. */
    private fun <T> zstdShuffle(items: List<T>): List<T> {
        val out = items.toMutableList()
        var seed = 0xFD2FB528.toInt()
        for (i in out.size - 1 downTo 1) {
            seed = (seed * -1640531535 xor -2048144777).rotateLeft(13)
            val j = ((seed ushr 5).toLong() % (i + 1)).toInt()
            out[i] = out[j].also { out[j] = out[i] }
        }
        return out
    }

    @Feature("zstd", "dictionary")
    @Test
    fun readsZstdsDictionaryAndFrames() {
        assertEquals(983_127_046L, trained.id)
        assertFalse(trained.isRawContent)
        assertEquals(1024, trained.size)
        assertEquals(913, trained.contentSize)
        assertEquals(trained, ZstdDictionary.of(trained.toByteArray()))
        assertEquals("ZstdDictionary(id=983127046, 1024 B, content 913 B)", trained.toString())
        val decoder = ZstdCodecs.decoder(trained)
        assertContentEquals(record(45), decoder.decompress(frame45))
        for (step in listOf(1, 7, 1 shl 16)) assertContentEquals(record(45), stream(decoder, frame45, step))
    }

    @Feature("zstd", "dictionary")
    @Test
    fun readsRawContentFrames() {
        val raw = ZstdDictionary.of(rawContent)
        assertTrue(raw.isRawContent)
        assertEquals(0L, raw.id)
        assertEquals(raw, ZstdDictionary.raw(rawContent))
        assertNotEquals(trained, ZstdDictionary.raw(trained.toByteArray()))
        assertContentEquals(record(102), ZstdCodecs.decoder(raw).decompress(rawFrame102))
        assertContentEquals(record(102), stream(ZstdCodecs.decoder(raw), rawFrame102, 5))
    }

    @Test
    fun aFrameDecodesWithTheDictionaryItNames() {
        val other = ZstdDictionary.of(trained.toByteArray().also { it[4] = 1 })
        assertNotEquals(trained.id, other.id)
        assertContentEquals(record(45), ZstdCodecs.decoder(other, trained).decompress(frame45))
        val missing = assertFailsWith<ArchiveUnsupportedException> { ZstdCodecs.ZSTD.decompress(frame45) }
        assertTrue(missing.message!!.contains("983127046"), missing.message)
        val wrong = assertFailsWith<ArchiveFormatException> { ZstdCodecs.decoder(other).decompress(frame45) }
        assertTrue(wrong.message!!.contains("983127046"), wrong.message)
        assertFailsWith<ArchiveFormatException> { stream(ZstdCodecs.decoder(other), frame45, 3) }
        // Without its dictionary, a frame whose matches reach before its start is damaged.
        assertFailsWith<ArchiveFormatException> { ZstdCodecs.ZSTD.decompress(rawFrame102) }
    }

    @Test
    fun theDictionaryCountsTowardsDecoderMemory() {
        val limits = ArchiveLimits { maxDecoderMemory = trained.contentSize - 1L }
        assertFailsWith<DecompressionBombException> { ZstdCodecs.decoder(trained).decompress(frame45, limits) }
        assertFailsWith<DecompressionBombException> { stream(ZstdCodecs.decoder(trained), frame45, 100, limits) }
    }

    @Test
    fun damagedDictionariesAreRefused() {
        val bytes = trained.toByteArray()
        val reps = bytes.size - trained.contentSize - 12
        assertFailsWith<ArchiveFormatException> { ZstdDictionary.of(bytes.copyOf().also { for (i in 0 until 4) it[reps + i] = 0 }) }
        assertFailsWith<ArchiveFormatException> { ZstdDictionary.of(bytes.copyOf().also { it[reps + 2] = 0x10 }) }
        assertFailsWith<ArchiveFormatException> { ZstdDictionary.of(bytes.copyOf(40)) }
        // Too short for a header: raw content, as zstd reads it.
        assertTrue(ZstdDictionary.of(bytes.copyOf(7)).isRawContent)
    }

    @Feature("zstd", "dictionary-encode")
    @Test
    fun everyLevelRoundTripsWithADictionary() {
        val decoder = ZstdCodecs.decoder(trained)
        val sample = record(50)
        for (level in listOf(-5, 1, 3, 5, 9, 13, 16, 19, 22)) {
            val options = ZstdOptions { this.level = level; dictionary = trained }
            for (data in listOf(ByteArray(0), byteArrayOf(7), record(7).copyOf(7), sample, record(51) + record(52))) {
                val frame = ZstdCodecs.ZSTD.compress(data, options)
                // The frame names the dictionary, in four bytes.
                assertEquals(3, frame[4].toInt() and 3, "level $level")
                assertContentEquals(data, decoder.decompress(frame), "level $level, ${data.size} bytes")
                assertContentEquals(data, stream(decoder, frame, 3), "level $level, ${data.size} bytes")
            }
            val plain = ZstdCodecs.ZSTD.compress(sample, ZstdOptions { this.level = level })
            val frame = ZstdCodecs.ZSTD.compress(sample, options)
            assertTrue(frame.size * 2 < plain.size, "level $level: ${frame.size} B with the dictionary, ${plain.size} B without")
        }
    }

    @Feature("zstd", "dictionary-encode")
    @Test
    fun rawContentAndLargeInputsRoundTrip() {
        val raw = ZstdDictionary.raw(rawContent)
        for (level in listOf(1, 3, 19)) {
            val frame = ZstdCodecs.ZSTD.compress(record(102), ZstdOptions { this.level = level; dictionary = raw })
            assertEquals(0, frame[4].toInt() and 3)
            assertContentEquals(record(102), ZstdCodecs.decoder(raw).decompress(frame))
        }
        for (level in listOf(1, 6)) {
            val options = ZstdOptions { this.level = level; dictionary = trained }
            assertContentEquals(many, ZstdCodecs.decoder(trained).decompress(ZstdCodecs.ZSTD.compress(many, options)), "level $level")
            val streamed = ByteArrayBuilder(1 shl 16)
            ZstdCodecs.ZSTD.encoder(ByteSink { b, o, n -> streamed.append(b, o, n) }, options).apply {
                for (start in many.indices step 100_000) write(many, start, minOf(100_000, many.size - start))
                finish()
            }
            assertContentEquals(many, ZstdCodecs.decoder(trained).decompress(streamed.takeByteArray()), "level $level, streamed")
        }
    }

    @Feature("zstd", "dictionary-train")
    @Test
    fun trainsTheContentZstdTrains() {
        val samples = zstdShuffle((0 until 40).map { record(it) })
        val ours = ZstdDictionary.train(samples, 1024)
        // The same content gives the same ID. The entropy tables differ a little: they come from
        // this encoder's statistics, and it parses differently from zstd's.
        assertEquals(trained.id, ours.id)
        assertEquals(1024, ours.size)
        val decoder = ZstdCodecs.decoder(ours)
        for (i in 40 until 50) {
            val frame = ZstdCodecs.ZSTD.compress(record(i), ZstdOptions { dictionary = ours })
            assertContentEquals(record(i), decoder.decompress(frame))
        }
        assertEquals(ours, ZstdDictionary.train(samples, 1024))
    }

    @Test
    fun trainingNeedsEnoughSamples() {
        val samples = (0 until 40).map { record(it) }
        assertFailsWith<IllegalArgumentException> { ZstdDictionary.train(samples.take(6), 1024) }
        assertFailsWith<IllegalArgumentException> { ZstdDictionary.train(samples, 255) }
        assertFailsWith<IllegalArgumentException> { ZstdDictionary.train(List(10) { ByteArray(0) }, 1024) }
        assertTrue(ZstdDictionary.train(samples.take(7), 1024).size <= 1024)
    }

    @Test
    fun optionsCarryTheDictionary() {
        val options = ZstdOptions { level = 9; dictionary = trained }
        assertEquals(trained, options.dictionary)
        assertEquals(options, options.copy())
        assertNotEquals(options, options.copy { dictionary = null })
        assertEquals(ZstdOptions { level = 9 }.hashCode(), options.copy { dictionary = null }.hashCode())
        assertEquals("ZstdOptions(level=9, longDistance=false, dictionary=ZstdDictionary(id=983127046, 1024 B, content 913 B))", options.toString())
        assertNull(ZstdOptions.DEFAULT.dictionary)
    }
}
