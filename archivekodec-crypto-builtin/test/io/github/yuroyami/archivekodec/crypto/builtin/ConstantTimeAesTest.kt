package io.github.yuroyami.archivekodec.crypto.builtin

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The bitsliced AES layers against their definitions. The provider's vectors are tested in the core. */
class ConstantTimeAesTest {
    /** The S-box from its definition: the inverse in GF(2^8), then the affine transform. */
    private fun referenceSbox(x: Int): Int {
        fun mul(a: Int, b: Int): Int {
            var p = 0
            var aa = a
            var bb = b
            while (bb != 0) {
                if (bb and 1 != 0) p = p xor aa
                aa = (aa shl 1) xor (if (aa and 0x80 != 0) 0x11B else 0)
                bb = bb ushr 1
            }
            return p
        }
        val inv = if (x == 0) 0 else (1..255).first { mul(x, it) == 1 }
        var s = inv
        for (i in 1..4) s = s xor (((inv shl i) or (inv ushr (8 - i))) and 0xFF)
        return s xor 0x63
    }

    @Test
    fun sboxMatchesItsDefinitionForEveryByte() {
        for (x in 0 until 256) {
            val word = x or (x shl 8) or (x shl 16) or (x shl 24)
            assertEquals(referenceSbox(x) * 0x01010101, ConstantTimeAes.subWord(word), "S($x)")
        }
    }

    @Test
    fun inverseLayersUndoTheForwardLayers() {
        val random = Random(1)
        repeat(100) {
            val q = IntArray(8) { random.nextInt() }
            assertContentEquals(q, q.copyOf().also(ConstantTimeAes::sbox).also(ConstantTimeAes::invSbox))
            assertContentEquals(q, q.copyOf().also(ConstantTimeAes::mixColumns).also(ConstantTimeAes::invMixColumns))
        }
    }
}
