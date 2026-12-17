package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.base.ArchiveFormatException

/**
 * Apple Data Compression (ADC), the LZ77 of old UDIF `UDCO` images. Each code starts with one
 * byte: with its top bit set, a run of `(b and 0x7F) + 1` literal bytes follows; with bit 6
 * set, a match of `(b and 0x3F) + 4` bytes at the 16-bit big-endian distance that follows, plus
 * one; otherwise a match of `((b shr 2) and 15) + 3` bytes at distance `((b and 3) shl 8 | next)
 * + 1`. Distances reach back up to 64 KiB into the output of the same chunk. Written from the
 * format as libdmg-hfsplus's `adc.c` (GPL) describes it, read as a description only.
 */
internal object Adc {
    /** Decode [input] `[from, to)` into exactly [out]`.size` bytes. */
    fun decode(input: ByteArray, from: Int, to: Int, out: ByteArray, offset: Long) {
        var i = from
        var o = 0
        fun fail(message: String): Nothing = throw ArchiveFormatException("DMG: ADC chunk $message", offset)
        while (o < out.size) {
            if (i >= to) fail("ends after ${o} of ${out.size} bytes")
            val b = input[i++].toInt() and 0xFF
            if (b and 0x80 != 0) {
                val n = (b and 0x7F) + 1
                if (to - i < n) fail("literal run is truncated")
                if (out.size - o < n) fail("decodes past its ${out.size} bytes")
                input.copyInto(out, o, i, i + n)
                i += n
                o += n
                continue
            }
            val length: Int
            val distance: Int
            if (b and 0x40 != 0) {
                if (to - i < 2) fail("match is truncated")
                length = (b and 0x3F) + 4
                distance = (((input[i].toInt() and 0xFF) shl 8) or (input[i + 1].toInt() and 0xFF)) + 1
                i += 2
            } else {
                if (to - i < 1) fail("match is truncated")
                length = ((b shr 2) and 0x0F) + 3
                distance = (((b and 3) shl 8) or (input[i].toInt() and 0xFF)) + 1
                i += 1
            }
            if (distance > o) fail("match reaches before the chunk")
            if (out.size - o < length) fail("decodes past its ${out.size} bytes")
            for (k in 0 until length) out[o + k] = out[o + k - distance]
            o += length
        }
    }
}
