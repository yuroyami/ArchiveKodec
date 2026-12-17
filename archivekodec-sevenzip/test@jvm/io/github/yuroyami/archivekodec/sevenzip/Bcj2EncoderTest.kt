package io.github.yuroyami.archivekodec.sevenzip

import io.github.yuroyami.archivekodec.archive.sevenzip.Bcj2
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The BCJ2 encoder (after the LZMA SDK's `Bcj2Enc.c`) gives back its input through the BCJ2
 * decoder, and gives the same four streams as the SDK's C encoder: the golden hashes below
 * are of streams that C encoder (LZMA SDK 25.01, one call with END_STREAM) wrote for the
 * same input, which Bcj2.encode matched byte for byte, with and without a file size.
 */
class Bcj2EncoderTest {
    /** x86-looking bytes: calls, jumps and Jcc with near and far targets, stray opcodes, a cut-off call at the end. */
    internal fun sample(): ByteArray {
        var seed = 0x2545F491L
        fun next(): Int { seed = (seed * 6364136223846793005L + 1442695040888963407L); return (seed ushr 33).toInt() }
        val out = java.io.ByteArrayOutputStream()
        fun le(v: Int) { for (k in 0 until 4) out.write(v ushr (8 * k)) }
        repeat(40_000) {
            when (next() and 63) {
                0, 1, 2 -> { out.write(0xE8); le(next() % 30_000) }
                3 -> { out.write(0xE8); le(next()) }
                4, 5 -> { out.write(0xE9); le(next() % 5_000) }
                6 -> { out.write(0x0F); out.write(0x80 + (next() and 15)); le(next() % 100_000) }
                7 -> out.write(0xE8)
                else -> out.write(next())
            }
        }
        out.write(0x0F); out.write(0x85); out.write(1); out.write(2)
        return out.toByteArray()
    }

    private fun hash(s: Bcj2.Streams): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (part in listOf(s.main, s.call, s.jump, s.rc)) md.update(part)
        return md.digest().joinToString("") { "%02x".format(it) } + " " + listOf(s.main, s.call, s.jump, s.rc).joinToString(",") { it.size.toString() }
    }

    @Test
    fun encodesAsTheLzmaSdkDoes() {
        val data = sample()
        val unlimited = Bcj2.encode(data)
        val sized = Bcj2.encode(data, fileSize = data.size.toLong())
        assertEquals(GOLDEN_UNLIMITED, hash(unlimited))
        assertEquals(GOLDEN_SIZED, hash(sized))
        for (s in listOf(unlimited, sized)) assertContentEquals(data, Bcj2.decode(s.main, s.call, s.jump, s.rc, data.size))
    }

    @Test
    fun smallInputs() {
        val jcc = byteArrayOf(0x0F, 0x80.toByte(), 0, 0, 0, 0, 0xE8.toByte(), 0, 0, 0, 0x0F, 0x85.toByte(), 1, 0, 0, 0)
        val s = Bcj2.encode(jcc)
        // The Jcc at the start moves (target 6), the E8 stays (its relative 0x0F000000 is at the default limit), the second Jcc moves (target 17).
        assertContentEquals(byteArrayOf(0x0F, 0x80.toByte(), 0xE8.toByte(), 0, 0, 0, 0x0F, 0x85.toByte()), s.main)
        assertContentEquals(byteArrayOf(0, 0, 0, 6, 0, 0, 0, 17), s.jump)
        assertEquals(0, s.call.size)
        for (input in listOf(ByteArray(0), byteArrayOf(0xE8.toByte()), byteArrayOf(1, 2, 0xE8.toByte(), 1, 2), jcc)) {
            val e = Bcj2.encode(input)
            assertEquals(5, e.rc.size)
            assertContentEquals(input, Bcj2.decode(e.main, e.call, e.jump, e.rc, input.size))
        }
    }

    @Test
    fun relatLimitKeepsFarTargets() {
        val far = byteArrayOf(0x90.toByte(), 0xE8.toByte(), 0, 0, 0, 0x20, 0x90.toByte(), 0x90.toByte(), 0x90.toByte(), 0x90.toByte())
        assertEquals(0, Bcj2.encode(far).call.size)
        assertEquals(4, Bcj2.encode(far, relatLimit = 1 shl 30).call.size)
        assertEquals(0, Bcj2.encode(far, fileSize = far.size.toLong(), relatLimit = 1 shl 30).call.size)
    }

    private companion object {
        const val GOLDEN_UNLIMITED = "ff62f616ff8b55c158cee0c4582c367c22ce11c87a3948057e5414401aa75b32 42651,8156,7716,489"
        const val GOLDEN_SIZED = "bb322014a8ed79d069c5a5aa2cf3c02681a9c92473026ee7b429d5e21042c618 47255,5572,5696,570"
    }
}
