package io.github.yuroyami.archivekodec.accel.apple

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The libz codecs decode as the pure codecs do: the same bytes, or the same error. */
class AppleCodecsTest {
    private val pairs: List<Pair<Codec, Codec>> = listOf(
        AppleCodecs.DEFLATE to Codecs.DEFLATE,
        AppleCodecs.ZLIB to Codecs.ZLIB,
        AppleCodecs.GZIP to Codecs.GZIP,
    )

    private fun text(size: Int, seed: Int): ByteArray {
        val random = Random(seed)
        val words = listOf("apple ", "zlib ", "accelerated ", "pure ", "parity ", "\n")
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            if (random.nextInt(25) == 0) {
                val n = minOf(size - at, random.nextInt(5, 200))
                for (i in 0 until n) out[at + i] = random.nextInt(256).toByte()
                at += n
            } else {
                for (c in words[random.nextInt(words.size)]) if (at < size) out[at++] = c.code.toByte()
            }
        }
        return out
    }

    /** The outcome of [block]: its bytes, or its error's class and message. */
    private fun outcome(block: () -> ByteArray): Any = try {
        block().toList()
    } catch (e: Exception) {
        "${e::class.simpleName}: ${e.message}"
    }

    private fun same(libz: Codec, pure: Codec, input: ByteArray, limits: ArchiveLimits, what: String) {
        assertEquals(outcome { pure.decompress(input, limits) }, outcome { libz.decompress(input, limits) }, "${libz.id} $what")
    }

    @Test
    fun libzIsHere() = assertTrue(AppleCodecs.libzVersion.startsWith("1."), AppleCodecs.libzVersion)

    /** libz itself decodes what it should, so the tests below compare libz with the pure codecs. */
    @Test
    fun libzTakesTheCallsItShould() {
        val data = text(200_000, 11)
        for ((kind, pure) in listOf(Kind.DEFLATE to Codecs.DEFLATE, Kind.ZLIB to Codecs.ZLIB, Kind.GZIP to Codecs.GZIP)) {
            val packed = pure.compress(data)
            assertContentEquals(data, Libz.decode(kind, packed, ArchiveLimits.UNBOUNDED), "$kind")
            assertContentEquals(data, Libz.decode(kind, packed, ArchiveLimits { maxUncompressedBytes = data.size.toLong() }), "$kind at the cap")
            assertNull(Libz.decode(kind, packed, ArchiveLimits { maxUncompressedBytes = data.size - 1L }), "$kind over the cap")
            assertNull(Libz.decode(kind, packed + byteArrayOf(0), ArchiveLimits.UNBOUNDED), "$kind with a trailing byte")
            assertNull(Libz.decode(kind, packed.copyOf(packed.size - 1), ArchiveLimits.UNBOUNDED), "$kind truncated")
            assertNotNull(Libz.encode(kind, data, 6), "$kind encode")
        }
        val gzip = Codecs.GZIP.compress(data)
        assertContentEquals(data + data, Libz.decode(Kind.GZIP, gzip + gzip, ArchiveLimits.UNBOUNDED), "two gzip members")
        // A zlib stream with a preset dictionary needs it: libz stops, and the pure codec says why.
        val withDictionary = Codecs.ZLIB.compress(data, DeflateOptions { dictionary = data.copyOf(1000) })
        assertNull(Libz.decode(Kind.ZLIB, withDictionary, ArchiveLimits.UNBOUNDED))
        same(AppleCodecs.ZLIB, Codecs.ZLIB, withDictionary, ArchiveLimits.UNBOUNDED, "preset dictionary")
    }

    @Test
    fun validStreamsBothWays() {
        for ((libz, pure) in pairs) {
            for (size in listOf(0, 1, 100, 70_000, 300_000)) {
                val data = text(size, size)
                for (packed in listOf(pure.compress(data), libz.compress(data), libz.compress(data, LevelOptions(1)))) {
                    assertContentEquals(data, libz.decompress(packed, ArchiveLimits.UNBOUNDED))
                    assertContentEquals(data, pure.decompress(packed, ArchiveLimits.UNBOUNDED))
                }
            }
        }
        // Options libz does not take go to the pure encoder: the pure encoder's bytes.
        val data = text(50_000, 7)
        assertContentEquals(Codecs.DEFLATE.compress(data, LevelOptions(11)), AppleCodecs.DEFLATE.compress(data, LevelOptions(11)))
        assertContentEquals(Codecs.ZLIB.compress(data, DeflateOptions { level = 6; windowBits = 12 }), AppleCodecs.ZLIB.compress(data, DeflateOptions { level = 6; windowBits = 12 }))
        assertFailsWith<IllegalArgumentException> { AppleCodecs.GZIP.compress(data, LevelOptions(13)) }
        assertFailsWith<IllegalArgumentException> { AppleCodecs.ZLIB.compress(data, LevelOptions(13)) }
    }

    @Test
    fun damagedStreamsFailAsThePureCodecs() {
        val random = Random(42)
        for ((libz, pure) in pairs) {
            val packed = pure.compress(text(20_000, 3), LevelOptions(5))
            repeat(300) { round ->
                val damaged = when (round % 4) {
                    0 -> packed.copyOf().also { val at = random.nextInt(it.size); it[at] = (it[at].toInt() xor (1 shl random.nextInt(8))).toByte() }
                    1 -> packed.copyOf(random.nextInt(packed.size))
                    2 -> packed + ByteArray(random.nextInt(1, 6)) { random.nextInt(256).toByte() }
                    else -> packed + ByteArray(random.nextInt(1, 6))
                }
                same(libz, pure, damaged, ArchiveLimits.UNBOUNDED, "round $round")
            }
            // Two gzip members, and a member then junk.
            same(libz, pure, packed + packed, ArchiveLimits.UNBOUNDED, "joined")
            same(libz, pure, ByteArray(0), ArchiveLimits.UNBOUNDED, "empty input")
        }
    }

    @Test
    fun limitsFailAsThePureCodecs() {
        val data = ByteArray(1_000_000) { (it / 5000).toByte() }
        for ((libz, pure) in pairs) {
            val packed = pure.compress(data)
            for (limits in listOf(
                ArchiveLimits { maxUncompressedBytes = data.size - 1L },
                ArchiveLimits { maxUncompressedBytes = data.size.toLong() },
                ArchiveLimits { maxUncompressedBytes = 0 },
                ArchiveLimits { maxCompressionRatio = 10 },
                ArchiveLimits { maxCompressionRatio = data.size / packed.size },
                ArchiveLimits { maxCompressionRatio = data.size / packed.size + 1 },
                ArchiveLimits.DEFAULT,
            )) {
                same(libz, pure, packed, limits, limits.toString())
            }
        }
    }
}
