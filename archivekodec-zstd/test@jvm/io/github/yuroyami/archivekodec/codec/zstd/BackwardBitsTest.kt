package io.github.yuroyami.archivekodec.codec.zstd

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** [BackwardBits], with its 64-bit buffer, reads what a bit-by-bit reader does. */
class BackwardBitsTest {
    /** Bit [index] of the stream in [bytes], numbered from the first byte's lowest bit. */
    private fun bit(bytes: ByteArray, index: Int): Int = (bytes[index ushr 3].toInt() ushr (index and 7)) and 1

    private fun expected(bytes: ByteArray, position: Int, n: Int): Int {
        var value = 0
        for (i in position - 1 downTo position - n) value = value shl 1 or (if (i < 0) 0 else bit(bytes, i))
        return value
    }

    @Test
    fun everyFieldIsReadAsBitByBit() {
        val random = Random(20261218)
        repeat(300) { round ->
            val size = 1 + random.nextInt(if (round % 10 == 0) 3 else 200)
            val bytes = ByteArray(size) { random.nextInt(256).toByte() }
            if (bytes[size - 1].toInt() == 0) bytes[size - 1] = 1
            val bits = BackwardBits(bytes, 0, size)
            var position = bits.position.toInt()
            // Fields of 0 to 31 bits, the widest the decoder asks for, until past the start.
            while (position > -40) {
                val n = when (random.nextInt(4)) { 0 -> random.nextInt(32); 1 -> 25 + random.nextInt(7); else -> random.nextInt(12) }
                val want = expected(bytes, position, n)
                assertEquals(want, bits.read(n), "$n bits at $position of $size bytes")
                position -= n
            }
            assertEquals(true, bits.overflowed)
        }
    }
}
