package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.util.readI32Le

/**
 * A Huff0 decoding table (RFC 8878 4.2). A cell, looked up by the next [maxBits] bits, holds the
 * symbol in its low 8 bits and the length of its code above them.
 */
internal class HuffmanTable(
    val maxBits: Int, private val cells: ShortArray,
    /** The code length of each byte, 0 for a byte without a code. */
    val codeLengths: IntArray,
) {
    /** Decode target[[from] until [to]) from the stream at input[[start] until [end]), which must hold exactly that. */
    fun decode(input: ByteArray, start: Int, end: Int, target: ByteArray, from: Int, to: Int) {
        val bits = BackwardBits(input, start, end)
        finish(bits, start, target, from, to)
    }

    /**
     * Decode four streams side by side, as a block of more than 1 KiB stores its literals:
     * the first three give [segment] bytes each and the last one the rest up to [size].
     * Stream n is input[starts[n] until starts[n + 1]).
     */
    fun decodeFour(input: ByteArray, starts: IntArray, target: ByteArray, segment: Int, size: Int) {
        val s1 = starts[0]; val s2 = starts[1]; val s3 = starts[2]; val s4 = starts[3]
        val b1 = BackwardBits(input, s1, s2)
        val b2 = BackwardBits(input, s2, s3)
        val b3 = BackwardBits(input, s3, s4)
        val b4 = BackwardBits(input, s4, starts[4])
        var p1 = b1.position; var p2 = b2.position; var p3 = b3.position; var p4 = b4.position
        val cells = cells
        val shift = 32 - maxBits
        val o2 = segment; val o3 = 2 * segment; val o4 = 3 * segment
        val pairs = (size - o4) and -2
        var i = 0
        // One load of four bytes holds two codes of at most 11 bits.
        while (i < pairs && p1 >= 32 && p2 >= 32 && p3 >= 32 && p4 >= 32) {
            var top = (p1 + 7) ushr 3
            var word = readI32Le(input, s1 + top - 4) shl (top * 8 - p1)
            var cell = cells[word ushr shift].toInt()
            target[i] = cell.toByte()
            p1 -= cell ushr 8
            cell = cells[(word shl (cell ushr 8)) ushr shift].toInt()
            target[i + 1] = cell.toByte()
            p1 -= cell ushr 8

            top = (p2 + 7) ushr 3
            word = readI32Le(input, s2 + top - 4) shl (top * 8 - p2)
            cell = cells[word ushr shift].toInt()
            target[o2 + i] = cell.toByte()
            p2 -= cell ushr 8
            cell = cells[(word shl (cell ushr 8)) ushr shift].toInt()
            target[o2 + i + 1] = cell.toByte()
            p2 -= cell ushr 8

            top = (p3 + 7) ushr 3
            word = readI32Le(input, s3 + top - 4) shl (top * 8 - p3)
            cell = cells[word ushr shift].toInt()
            target[o3 + i] = cell.toByte()
            p3 -= cell ushr 8
            cell = cells[(word shl (cell ushr 8)) ushr shift].toInt()
            target[o3 + i + 1] = cell.toByte()
            p3 -= cell ushr 8

            top = (p4 + 7) ushr 3
            word = readI32Le(input, s4 + top - 4) shl (top * 8 - p4)
            cell = cells[word ushr shift].toInt()
            target[o4 + i] = cell.toByte()
            p4 -= cell ushr 8
            cell = cells[(word shl (cell ushr 8)) ushr shift].toInt()
            target[o4 + i + 1] = cell.toByte()
            p4 -= cell ushr 8
            i += 2
        }
        b1.position = p1; b2.position = p2; b3.position = p3; b4.position = p4
        finish(b1, s1, target, i, o2)
        finish(b2, s2, target, o2 + i, o3)
        finish(b3, s3, target, o3 + i, o4)
        finish(b4, s4, target, o4 + i, size)
    }

    private fun finish(bits: BackwardBits, start: Int, target: ByteArray, from: Int, to: Int) {
        for (i in from until to) {
            val cell = cells[bits.peek(maxBits)].toInt()
            bits.skip(cell ushr 8)
            target[i] = cell.toByte()
        }
        // Reading past the start gives zeros, so checking once at the end finds the same streams.
        if (bits.overflowed) throw ArchiveFormatException("zstd: Huffman stream is too short", start.toLong())
        if (!bits.finished) throw ArchiveFormatException("zstd: Huffman stream has unused bits", start.toLong())
    }

    companion object {
        private const val MAX_BITS = 11

        /** Read a tree description at input[[start] until [end]); returns the table and bytes used. */
        fun read(input: ByteArray, start: Int, end: Int): Pair<HuffmanTable, Int> {
            fun fail(message: String): Nothing = throw ArchiveFormatException("zstd: $message", start.toLong())
            if (start >= end) fail("truncated Huffman tree description")
            val header = input[start].toInt() and 0xFF
            val weights = IntArray(256)
            var count: Int
            val used: Int
            if (header < 128) {
                // FSE-compressed weights: two interleaved states over one backward stream.
                val size = header
                if (size == 0 || start + 1 + size > end) fail("truncated Huffman weights")
                val (table, tableBytes) = FseTable.read(input, start + 1, start + 1 + size, 15, 6)
                val bits = BackwardBits(input, start + 1 + tableBytes, start + 1 + size)
                var state1 = bits.read(table.accuracyLog)
                var state2 = bits.read(table.accuracyLog)
                count = 0
                fun next(cell: Int): Int = FseTable.baseline(cell) + bits.read(FseTable.bits(cell))
                while (true) {
                    if (count >= 254) fail("too many Huffman weights")
                    val cell1 = table.cells[state1]
                    weights[count++] = FseTable.symbol(cell1)
                    state1 = next(cell1)
                    if (bits.overflowed) { weights[count++] = FseTable.symbol(table.cells[state2]); break }
                    if (count >= 254) fail("too many Huffman weights")
                    val cell2 = table.cells[state2]
                    weights[count++] = FseTable.symbol(cell2)
                    state2 = next(cell2)
                    if (bits.overflowed) { weights[count++] = FseTable.symbol(table.cells[state1]); break }
                }
                used = 1 + size
            } else {
                count = header - 127
                used = 1 + (count + 1) / 2
                if (start + used > end) fail("truncated Huffman weights")
                for (i in 0 until count) {
                    val b = input[start + 1 + i / 2].toInt() and 0xFF
                    weights[i] = if (i % 2 == 0) b ushr 4 else b and 0x0F
                }
            }
            // The last symbol's weight is implied: it completes the sum to a power of two.
            var total = 0
            for (i in 0 until count) {
                if (weights[i] > MAX_BITS) fail("Huffman weight ${weights[i]} is too large")
                if (weights[i] > 0) total += 1 shl (weights[i] - 1)
            }
            if (total == 0) fail("Huffman weights are all zero")
            val maxBits = highBit(total) + 1
            if (maxBits > MAX_BITS) fail("Huffman codes exceed $MAX_BITS bits")
            val rest = (1 shl maxBits) - total
            if (rest and (rest - 1) != 0) fail("Huffman weights do not complete a tree")
            if (count >= 256) fail("too many Huffman symbols")
            weights[count++] = highBit(rest) + 1

            // Fill the table by weight, lowest (longest code) first, symbols in order.
            val size = 1 shl maxBits
            val cells = ShortArray(size)
            val rankCount = IntArray(MAX_BITS + 2)
            for (i in 0 until count) rankCount[weights[i]]++
            // A complete prefix code has an even number, at least two, of the longest codes.
            if (rankCount[1] < 2 || rankCount[1] % 2 != 0) fail("Huffman weights do not form a valid tree")
            val rankStart = IntArray(MAX_BITS + 2)
            var next = 0
            for (w in 1..maxBits) { rankStart[w] = next; next += rankCount[w] shl (w - 1) }
            for (symbol in 0 until count) {
                val w = weights[symbol]
                if (w == 0) continue
                val length = 1 shl (w - 1)
                val first = rankStart[w]
                cells.fill((symbol or ((maxBits + 1 - w) shl 8)).toShort(), first, first + length)
                rankStart[w] += length
            }
            val codeLengths = IntArray(256) { if (it < count && weights[it] > 0) maxBits + 1 - weights[it] else 0 }
            return HuffmanTable(maxBits, cells, codeLengths) to used
        }
    }
}
