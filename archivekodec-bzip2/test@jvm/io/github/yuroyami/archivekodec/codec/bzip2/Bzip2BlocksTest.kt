package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Every block found decodes on its own, and the blocks give the stream's output in order. */
class Bzip2BlocksTest {
    private fun text(size: Int, seed: Int): ByteArray {
        val random = Random(seed)
        val words = listOf("block ", "stream ", "signature ", "bits ", "\n", "rotation ")
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            if (random.nextInt(30) == 0) {
                val n = minOf(size - at, random.nextInt(10, 300))
                for (i in 0 until n) out[at + i] = random.nextInt(256).toByte()
                at += n
            } else {
                for (c in words[random.nextInt(words.size)]) if (at < size) out[at++] = c.code.toByte()
            }
        }
        return out
    }

    private fun splitAndJoin(packed: ByteArray, blocks: Int): ByteArray {
        val parts = Bzip2Blocks.parts(packed)!!
        assertEquals(blocks, parts.size)
        val out = java.io.ByteArrayOutputStream()
        for (part in parts) out.write(Bzip2Blocks.decodePart(packed, part, ArchiveLimits.UNBOUNDED))
        return out.toByteArray()
    }

    @Test
    fun blocksOfOneStream() {
        for (seed in 1..4) {
            val data = text(450_000 + seed * 1234, seed)
            // Level 1 blocks hold up to 99,981 bytes after the run-length stage: five here.
            assertContentEquals(data, splitAndJoin(Bzip2Encoder.compress(data, 1), 5))
        }
    }

    @Test
    fun randomisedBlocks() {
        val data = text(250_000, 9)
        assertContentEquals(data, splitAndJoin(Bzip2Encoder.compress(data, 1, randomised = true), 3))
    }

    @Test
    fun blocksAcrossStreams() {
        val a = text(150_000, 5)
        val b = text(120_000, 6)
        val packed = Bzip2Encoder.compress(a, 1) + Bzip2Encoder.compress(ByteArray(0)) + Bzip2Encoder.compress(b, 1)
        assertContentEquals(a + b, splitAndJoin(packed, 4))
    }

    @Test
    fun aSingleBlockOrABadLayoutIsNotSplit() {
        assertNull(Bzip2Blocks.parts(Bzip2Encoder.compress(text(1000, 1))))
        assertNull(Bzip2Blocks.parts(ByteArray(0)))
        val packed = Bzip2Encoder.compress(text(300_000, 2), 1)
        assertNull(Bzip2Blocks.parts(packed + byteArrayOf(1)))
        val badCrc = packed.copyOf().also { it[it.size - 2] = (it[it.size - 2].toInt() xor 1).toByte() }
        assertNull(Bzip2Blocks.parts(badCrc))
    }
}
