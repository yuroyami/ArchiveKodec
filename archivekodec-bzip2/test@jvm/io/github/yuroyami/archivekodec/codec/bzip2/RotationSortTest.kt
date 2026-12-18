package io.github.yuroyami.archivekodec.codec.bzip2

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** The SA-IS rotation sort gives the order prefix doubling gives, ties included. */
class RotationSortTest {
    private fun check(block: ByteArray) {
        val n = block.size
        assertContentEquals(
            Bzip2Encoder.sortRotationsByDoubling(block, n),
            Bzip2Encoder.sortRotations(block, n),
            "block ${block.joinToString(",")}".take(200),
        )
    }

    @Test
    fun randomBlocksOverSmallAlphabets() {
        val random = Random(20261218)
        for (alphabet in intArrayOf(1, 2, 3, 4, 26, 256)) {
            repeat(400) {
                val n = random.nextInt(0, 300)
                check(ByteArray(n) { random.nextInt(alphabet).toByte() })
            }
        }
    }

    @Test
    fun repeatedAndNearlyRepeatedBlocks() {
        val random = Random(7)
        repeat(300) {
            val unit = ByteArray(random.nextInt(1, 8)) { random.nextInt(3).toByte() }
            val times = random.nextInt(1, 40)
            val block = ByteArray(unit.size * times) { unit[it % unit.size] }
            check(block)
            if (block.isNotEmpty()) {
                check(block.copyOf(block.size - 1))
                check(block.copyOf().also { it[random.nextInt(it.size)] = 9 })
            }
        }
    }

    @Test
    fun largeTextLikeBlock() {
        val random = Random(3)
        val words = listOf("the ", "archive ", "kodec ", "block ", "sort ", "\n")
        val text = buildString { while (length < 200_000) append(words[random.nextInt(words.size)]) }
        check(text.encodeToByteArray())
    }
}
