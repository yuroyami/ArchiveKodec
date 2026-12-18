package io.github.yuroyami.archivekodec.accel.node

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
import kotlin.test.assertTrue

/** The Node codecs decode as the pure codecs do: the same bytes, or the same error. */
class NodeCodecsTest {
    private val pairs: List<Pair<Codec, Codec>> = listOf(
        NodeCodecs.DEFLATE to Codecs.DEFLATE,
        NodeCodecs.ZLIB to Codecs.ZLIB,
        NodeCodecs.GZIP to Codecs.GZIP,
        NodeCodecs.BROTLI to Codecs.BROTLI,
    )

    private fun text(size: Int, seed: Int): ByteArray {
        val random = Random(seed)
        val words = listOf("node ", "zlib ", "accelerated ", "pure ", "parity ", "\n")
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

    private fun same(node: Codec, pure: Codec, input: ByteArray, limits: ArchiveLimits, what: String) {
        assertEquals(outcome { pure.decompress(input, limits) }, outcome { node.decompress(input, limits) }, "${node.id} $what")
    }

    @Test
    fun nodeIsHere() = assertTrue(NodeCodecs.isAvailable)

    @Test
    fun validStreamsBothWays() {
        for ((node, pure) in pairs) {
            for (size in listOf(0, 1, 100, 70_000, 300_000)) {
                val data = text(size, size)
                for (packed in listOf(pure.compress(data), node.compress(data), node.compress(data, LevelOptions(1)))) {
                    assertContentEquals(data, node.decompress(packed, ArchiveLimits.UNBOUNDED))
                    assertContentEquals(data, pure.decompress(packed, ArchiveLimits.UNBOUNDED))
                }
            }
        }
        // Options Node does not take go to the pure encoder: the pure encoder's bytes.
        val data = text(50_000, 7)
        assertContentEquals(Codecs.DEFLATE.compress(data, LevelOptions(11)), NodeCodecs.DEFLATE.compress(data, LevelOptions(11)))
        assertContentEquals(Codecs.ZLIB.compress(data, DeflateOptions { level = 6; windowBits = 12 }), NodeCodecs.ZLIB.compress(data, DeflateOptions { level = 6; windowBits = 12 }))
        assertFailsWith<IllegalArgumentException> { NodeCodecs.GZIP.compress(data, LevelOptions(13)) }
        assertFailsWith<IllegalArgumentException> { NodeCodecs.BROTLI.compress(data, LevelOptions(12)) }
    }

    @Test
    fun damagedStreamsFailAsThePureCodecs() {
        val random = Random(42)
        for ((node, pure) in pairs) {
            val packed = pure.compress(text(20_000, 3), LevelOptions(5))
            repeat(300) { round ->
                val damaged = when (round % 4) {
                    0 -> packed.copyOf().also { val at = random.nextInt(it.size); it[at] = (it[at].toInt() xor (1 shl random.nextInt(8))).toByte() }
                    1 -> packed.copyOf(random.nextInt(packed.size))
                    2 -> packed + ByteArray(random.nextInt(1, 6)) { random.nextInt(256).toByte() }
                    else -> packed + ByteArray(random.nextInt(1, 6))
                }
                same(node, pure, damaged, ArchiveLimits.UNBOUNDED, "round $round")
            }
            // Two gzip members, and a member then junk.
            same(node, pure, packed + packed, ArchiveLimits.UNBOUNDED, "joined")
            same(node, pure, ByteArray(0), ArchiveLimits.UNBOUNDED, "empty input")
        }
    }

    @Test
    fun limitsFailAsThePureCodecs() {
        val data = ByteArray(1_000_000) { (it / 5000).toByte() }
        for ((node, pure) in pairs) {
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
                same(node, pure, packed, limits, limits.toString())
            }
        }
    }
}
