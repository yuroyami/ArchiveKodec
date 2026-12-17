package io.github.yuroyami.archivekodec.archive.sevenzip

import io.github.yuroyami.archivekodec.base.ArchiveFormatException

/**
 * 7z's BCJ2 x86 filter, decode side, after the LZMA SDK's `Bcj2.c` (Igor Pavlov, public
 * domain). Four inputs make one output: the main stream with the E8, E9 and Jcc opcodes left
 * in place, the CALL targets and the JMP and Jcc targets as big-endian absolute addresses, and
 * a range-coded stream of one bit per opcode saying whether its target was moved out.
 */
internal object Bcj2 {
    private const val TOP = 1 shl 24
    private const val PROB_BITS = 11
    private const val MOVE_BITS = 5

    /** Rebuild [outSize] bytes from the four BCJ2 streams. */
    fun decode(main: ByteArray, call: ByteArray, jump: ByteArray, rc: ByteArray, outSize: Int): ByteArray {
        val out = ByteArray(outSize)
        if (rc.size < 5) fail("range coder stream is shorter than five bytes")
        val probs = IntArray(258) { 1 shl (PROB_BITS - 1) }
        var rcPos = 5
        var code = 0
        for (i in 1 until 5) code = (code shl 8) or (rc[i].toInt() and 0xFF)
        var range = -1 // 0xFFFFFFFF
        var inPos = 0
        var outPos = 0
        var callPos = 0
        var jumpPos = 0
        var prev = 0
        while (outPos < outSize) {
            // Copy plain bytes up to and including the next E8, E9 or 0F 8x.
            var b = -1
            var context = 0
            while (outPos < outSize) {
                if (inPos >= main.size) fail("main stream ends early")
                val c = main[inPos++].toInt() and 0xFF
                out[outPos++] = c.toByte()
                if ((c and 0xFE) == 0xE8 || (prev == 0x0F && (c and 0xF0) == 0x80)) { b = c; context = prev; break }
                prev = c
            }
            if (b < 0 || outPos == outSize) break
            val index = if (b == 0xE8) context else if (b == 0xE9) 256 else 257
            val p = probs[index]
            val bound = (range ushr PROB_BITS) * p
            val moved: Boolean
            if (code.toUInt() < bound.toUInt()) {
                range = bound
                probs[index] = p + (((1 shl PROB_BITS) - p) ushr MOVE_BITS)
                moved = false
                prev = b
            } else {
                range -= bound
                code -= bound
                probs[index] = p - (p ushr MOVE_BITS)
                moved = true
            }
            if (range.toUInt() < TOP.toUInt()) {
                if (rcPos >= rc.size) fail("range coder stream ends early")
                range = range shl 8
                code = (code shl 8) or (rc[rcPos++].toInt() and 0xFF)
            }
            if (moved) {
                val src: Int
                if (b == 0xE8) {
                    if (callPos + 4 > call.size) fail("call stream ends early")
                    src = be32(call, callPos); callPos += 4
                } else {
                    if (jumpPos + 4 > jump.size) fail("jump stream ends early")
                    src = be32(jump, jumpPos); jumpPos += 4
                }
                val dest = src - (outPos + 4)
                if (outPos + 4 > outSize) fail("a moved target runs past the output")
                for (k in 0 until 4) out[outPos + k] = (dest ushr (8 * k)).toByte()
                outPos += 4
                prev = dest ushr 24 and 0xFF
            }
        }
        return out
    }

    private fun be32(d: ByteArray, i: Int) = ((d[i].toInt() and 0xFF) shl 24) or ((d[i + 1].toInt() and 0xFF) shl 16) or
        ((d[i + 2].toInt() and 0xFF) shl 8) or (d[i + 3].toInt() and 0xFF)

    private fun fail(message: String): Nothing = throw ArchiveFormatException("7z: BCJ2: $message")
}
