package io.github.yuroyami.archivekodec.archive.sevenzip

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * 7z's BCJ2 x86 filter, after the LZMA SDK's `Bcj2.c` (decode) and `Bcj2Enc.c` (encode, the
 * 2023-04-02 version in LZMA SDK 25.01), both by Igor Pavlov and placed in the public domain.
 * Four streams make one: the main stream with the E8, E9 and Jcc opcodes left in place, the
 * CALL targets and the JMP and Jcc targets as big-endian absolute addresses, and a range-coded
 * stream of one bit per opcode saying whether its target was moved out.
 */
internal object Bcj2 {
    /** `BCJ2_ENC_RELAT_LIMIT_DEFAULT`: relative targets of 240 MiB or more either way stay in place. */
    const val RELAT_LIMIT_DEFAULT: Int = 0x0F shl 24

    /** The four output streams of [encode], in 7z's coder order. */
    class Streams(val main: ByteArray, val call: ByteArray, val jump: ByteArray, val rc: ByteArray)

    /**
     * Split [data] into the four BCJ2 streams, as `Bcj2Enc_Encode` does for one whole input
     * with `BCJ2_ENC_FINISH_MODE_END_STREAM`. A target moves out when its relative value is
     * inside ±[relatLimit] and, when [fileSize] is not negative, the absolute target lands
     * inside the file; 7-Zip sets [fileSize] to the input's size when it knows it.
     */
    fun encode(data: ByteArray, fileSize: Long = -1, relatLimit: Int = RELAT_LIMIT_DEFAULT): Streams {
        require(relatLimit.toUInt() in 1u..0x80000000u) { "relatLimit must be in 1..2^31" }
        val main = ByteArrayBuilder(data.size + 16)
        val call = ByteArrayBuilder()
        val jump = ByteArrayBuilder()
        val rc = ByteArrayBuilder()
        val probs = IntArray(2 + 256) { 1 shl (PROB_BITS - 1) } // [0] Jcc, [1] E9, [2 + previous byte] E8
        var low = 0L // 33 bits used
        var range = -1 // 0xFFFFFFFF
        var cache = 0
        var cacheSize = 1L
        fun shiftLow() {
            if ((low and 0xFFFFFFFFL) < 0xFF000000L || (low ushr 32) != 0L) {
                val high = (low ushr 32).toInt()
                var first = true
                while (cacheSize-- > 0) {
                    rc.append((if (first) cache + high else 0xFF + high).toByte())
                    first = false
                }
                cacheSize = 0
                cache = ((low ushr 24) and 0xFF).toInt()
            }
            cacheSize++
            low = (low and 0x00FFFFFFL) shl 8
        }
        val maxTarget = if (fileSize < 0) -1L else fileSize - 1 // compared unsigned, as fileSize64_minus1
        var prev = 0
        var pos = 0
        while (pos < data.size) {
            if (range.toUInt() < TOP.toUInt()) { shiftLow(); range = range shl 8 }
            val b = data[pos].toInt() and 0xFF
            main.append(b.toByte())
            pos++
            val isJcc = prev == 0x0F && (b and 0xF0) == 0x80
            if ((b and 0xFE) != 0xE8 && !isJcc) { prev = b; continue }
            var convert = false
            if (data.size - pos >= 4) {
                val relat = le32(data, pos)
                // ip > (Jcc ? 1 : 0) always holds here, as the opcode (and the 0F before a Jcc) is in data.
                val target = pos.toLong() + 4 + relat.toLong()
                convert = target.toULong() <= maxTarget.toULong() &&
                    ((relat + relatLimit).toUInt() shr 1) < relatLimit.toUInt()
            }
            val index = if (b == 0xE8) 2 + prev else if (b == 0xE9) 1 else 0
            val p = probs[index]
            val bound = (range ushr PROB_BITS) * p
            if (!convert) {
                range = bound
                probs[index] = p + (((1 shl PROB_BITS) - p) ushr MOVE_BITS)
                prev = b
                continue
            }
            low += bound.toLong() and 0xFFFFFFFFL
            range -= bound
            probs[index] = p - (p ushr MOVE_BITS)
            val relat = le32(data, pos)
            pos += 4
            val absolute = pos + relat
            val out = if (b == 0xE8) call else jump
            for (k in 3 downTo 0) out.append((absolute ushr (8 * k)).toByte())
            prev = relat ushr 24
        }
        if (range.toUInt() < TOP.toUInt()) { shiftLow(); range = range shl 8 }
        repeat(5) { shiftLow() }
        return Streams(main.takeByteArray(), call.takeByteArray(), jump.takeByteArray(), rc.takeByteArray())
    }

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

    private fun le32(d: ByteArray, i: Int) = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8) or
        ((d[i + 2].toInt() and 0xFF) shl 16) or ((d[i + 3].toInt() and 0xFF) shl 24)

    private fun be32(d: ByteArray, i: Int) = ((d[i].toInt() and 0xFF) shl 24) or ((d[i + 1].toInt() and 0xFF) shl 16) or
        ((d[i + 2].toInt() and 0xFF) shl 8) or (d[i + 3].toInt() and 0xFF)

    private fun fail(message: String): Nothing = throw ArchiveFormatException("7z: BCJ2: $message")
}
