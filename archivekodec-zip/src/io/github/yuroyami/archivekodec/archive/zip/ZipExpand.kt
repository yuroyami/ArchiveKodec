package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * ZIP methods 2 to 5, Reduce with compression factors 1 to 4, after PKWARE APPNOTE 6.3.10
 * section 5.2: 256 follower sets, stored from byte 255 down to byte 0, then bytes coded against
 * the set of the byte before them, which [ZipExpand] turns back into bytes, DLE (144) runs and
 * distance-length pairs reaching back up to 4 KiB. History before the start reads as zeros. The
 * stream has no end marker: it ends at the entry's declared size.
 *
 * Bits are read least significant first. Info-ZIP UnZip ships no Reduce decoder (its
 * `unreduce.c` is an empty stub), so the note's one ambiguity is settled by PKZIP's own streams:
 * an index into a set of N bytes takes B(N) bits, the bits needed for N - 1 but at least one, so
 * a set of one byte still spends one bit on its index. An index past the set, a set of more than
 * 32 bytes and a match that passes the declared size fail.
 */
internal object ZipExpand {
    private const val DLE = 144

    fun decode(source: ByteSource, sink: ByteSink, limits: ArchiveLimits, factor: Int, size: Long): Long {
        ZipLegacy.checkMemory(limits, 256L * 32 + 256 + LegacyOutput.WINDOW, "reduce")
        val bits = LegacyBits(source, "reduce")
        val out = LegacyOutput(sink, limits)
        val followers = ByteArray(256 * 32)
        val counts = IntArray(256)
        for (byte in 255 downTo 0) {
            val n = bits.read(6)
            if (n > 32) throw bits.fail("a follower set of $n bytes")
            counts[byte] = n
            for (i in 0 until n) followers[byte * 32 + i] = bits.read(8).toByte()
        }
        var last = 0
        // The probabilistic stage: the next byte, from the follower set of the one before it.
        fun next(): Int {
            val n = counts[last]
            val value = if (n == 0 || bits.read(1) == 1) bits.read(8) else {
                val index = bits.read(indexBits(n))
                if (index >= n) throw bits.fail("follower index $index past a set of $n")
                followers[last * 32 + index].toInt() and 0xFF
            }
            last = value
            return value
        }
        val lengthBits = 8 - factor
        val lengthMask = (1 shl lengthBits) - 1
        while (out.total < size) {
            val c = next()
            if (c != DLE) {
                out.put(c)
                continue
            }
            val v = next()
            if (v == 0) {
                out.put(DLE)
                continue
            }
            var length = v and lengthMask
            if (length == lengthMask) length += next()
            length += 3
            val distance = (v ushr lengthBits) * 256 + next() + 1
            if (length > size - out.total) throw bits.fail("a match passes the declared size")
            out.copy(distance, length)
        }
        return out.finish()
    }

    /** B(N): the bits of an index into a set of [n] bytes, 1 to 32. */
    private fun indexBits(n: Int): Int = when {
        n > 16 -> 5
        n > 8 -> 4
        n > 4 -> 3
        n > 2 -> 2
        else -> 1
    }
}
