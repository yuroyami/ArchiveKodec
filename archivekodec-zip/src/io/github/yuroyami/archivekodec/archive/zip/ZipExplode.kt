package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * ZIP method 6, Implode, after PKWARE APPNOTE 6.3.10 section 5.3: a 4 or 8 KiB window (general
 * purpose flag bit 1) and two or three Shannon-Fano trees (bit 2: a literal tree, which raises the
 * minimum match from 2 to 3), stored as run-length coded bit lengths ahead of the data. The
 * stream has no end marker: it ends at the entry's declared size. History before the start
 * reads as zeros.
 *
 * Codes are built as the note's section 5.3.8 builds them and read a bit at a time, least
 * significant bit of each byte first, which takes the note's bit reversal into account.
 * Info-ZIP UnZip 6.0's `explode.c` (Info-ZIP license) settled the order of a match's fields
 * (the low distance bits uncoded, then the coded high bits, then the length, then the extra
 * length byte after length code 63) and the check that a tree's runs give exactly 256 or 64
 * lengths. An oversubscribed tree, an incomplete one whose codes are not a prefix code, a code no
 * symbol has and a match that passes the declared size fail. An incomplete tree that is a prefix
 * code is accepted, where `explode.c` refuses it, as long as its unused codes are not read. PKZIP 1.01 and
 * 1.02 streams, which take the minimum match from the window flag, are not recognized.
 */
internal object ZipExplode {
    fun decode(source: ByteSource, sink: ByteSink, limits: ArchiveLimits, flags: Int, size: Long): Long {
        // Three trees of at most 256 symbols (symbol, 4 B) plus their run tables, and the ring.
        ZipLegacy.checkMemory(limits, 3L * (256 * 4 + 17 * 12) + LegacyOutput.WINDOW, "implode")
        val bits = LegacyBits(source, "implode")
        val largeWindow = flags and 0x02 != 0
        val literals = if (flags and 0x04 != 0) Tree.read(bits, 256) else null
        val lengths = Tree.read(bits, 64)
        val distances = Tree.read(bits, 64)
        val minimum = if (literals != null) 3 else 2
        val lowBits = if (largeWindow) 7 else 6
        val out = LegacyOutput(sink, limits)
        while (out.total < size) {
            if (bits.read(1) == 1) {
                out.put(literals?.decode(bits) ?: bits.read(8))
                continue
            }
            val low = bits.read(lowBits)
            val distance = ((distances.decode(bits) shl lowBits) or low) + 1
            var length = lengths.decode(bits)
            if (length == 63) length += bits.read(8)
            length += minimum
            if (length > size - out.total) throw bits.fail("a match passes the declared size")
            out.copy(distance, length)
        }
        return out.finish()
    }

    /**
     * A Shannon-Fano code. Symbols sorted by bit length, ties in symbol order, take codes that
     * fall as the position rises, so the symbols of one length hold consecutive codes: [high]
     * is the code of the first of them, at [start] in [sorted], and [count] says how many.
     */
    private class Tree(private val sorted: IntArray, private val start: IntArray, private val count: IntArray, private val high: IntArray) {
        fun decode(bits: LegacyBits): Int {
            var code = 0
            for (length in 1..16) {
                code = (code shl 1) or bits.read(1)
                val k = high[length] - code
                if (k >= 0 && k < count[length]) return sorted[start[length] + k]
            }
            throw bits.fail("a Shannon-Fano code no symbol has")
        }

        companion object {
            /** Read a tree of [symbols] bit lengths: a byte of runs less one, then a byte per run. */
            fun read(bits: LegacyBits, symbols: Int): Tree {
                val lengthOf = IntArray(symbols)
                val runs = bits.read(8) + 1
                var k = 0
                repeat(runs) {
                    val run = bits.read(8)
                    val length = (run and 0x0F) + 1
                    val n = (run ushr 4) + 1
                    if (k + n > symbols) throw bits.fail("a tree has more than $symbols lengths")
                    repeat(n) { lengthOf[k++] = length }
                }
                if (k != symbols) throw bits.fail("a tree has $k lengths, not $symbols")
                val count = IntArray(17)
                for (length in lengthOf) count[length]++
                val start = IntArray(17)
                for (length in 2..16) start[length] = start[length - 1] + count[length - 1]
                val sorted = IntArray(symbols)
                val fill = start.copyOf()
                for (symbol in 0 until symbols) sorted[fill[lengthOf[symbol]]++] = symbol
                // Section 5.3.8: from the last sorted symbol up, each code is the one after it
                // plus the step of the one after it, 2^(16 - its length).
                val high = IntArray(17)
                var code = 0
                var step = 0
                var lastLength = 0
                for (i in symbols - 1 downTo 0) {
                    code += step
                    val length = lengthOf[sorted[i]]
                    if (length != lastLength) {
                        lastLength = length
                        step = 1 shl (16 - length)
                    }
                    if (code + step > 0x10000) throw bits.fail("a Shannon-Fano tree is oversubscribed")
                    // A complete tree keeps every code a multiple of its step; an incomplete one
                    // may not, and its codes are then not a prefix code.
                    if (code and (step - 1) != 0) throw bits.fail("a Shannon-Fano tree is not a prefix code")
                    // The first sorted symbol of each length is the last one this loop reaches.
                    high[length] = code ushr (16 - length)
                }
                return Tree(sorted, start, count, high)
            }
        }
    }
}
