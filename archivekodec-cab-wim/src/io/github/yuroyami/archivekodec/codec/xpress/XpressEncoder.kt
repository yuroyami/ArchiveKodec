package io.github.yuroyami.archivekodec.codec.xpress

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.huffman.HuffmanCode
import io.github.yuroyami.archivekodec.codec.lzx.MatchChains
import io.github.yuroyami.archivekodec.codec.lzx.Bytes

/**
 * XPRESS Huffman (LZ77+Huffman, [MS-XCA] 2.1) encoder. The output is a series of blocks, one
 * per 65536 bytes of input, each a table of 512 four-bit code lengths and the literals and
 * matches of its bytes; matches reach up to 65535 bytes back, into earlier blocks, but do not
 * cross a block's end. The last block ends with the end-of-data symbol 256, as Windows and
 * wimlib write it. A WIM chunk of up to 64 KiB is one block.
 *
 * Levels follow wimlib's: below 30 greedy parsing, 30 to 59 lazy, 60 and above a near-optimal
 * parse (lowest cost by the previous pass's codes, over every match length), with the search
 * depth and the "nice" length growing with the level as wimlib scales them. Written from the
 * format; wimlib's compressor (LGPL) was read only for its level scaling.
 */
internal class XpressEncoder(level: Int) {
    private val mode: Int = when {
        level < 30 -> GREEDY
        level < 60 -> LAZY
        else -> OPTIMAL
    }
    private val depth: Int
    private val nice: Int
    private val passes: Int

    init {
        when (mode) {
            GREEDY -> { depth = maxOf(1, level * 30 / 16); nice = maxOf(3, level * 60 / 16) }
            LAZY -> { depth = maxOf(2, level * 30 / 32); nice = maxOf(3, level * 60 / 32) }
            else -> { depth = maxOf(1, level * 28 / 100); nice = maxOf(3, level * 56 / 100) }
        }
        passes = if (mode == OPTIMAL) maxOf(1, level / 40) else 0
    }

    private val chains = MatchChains(2 * BLOCK + 8)

    // The items of the block being coded: a literal byte (itemLength 0), or a match of
    // itemLength bytes (3 or more) at offset items.
    private var items = IntArray(BLOCK + 1)
    private var itemLength = IntArray(BLOCK + 1)
    private var itemCount = 0
    private val frequencies = IntArray(SYMBOLS)

    /**
     * Encode `buffer[start, end)` as one block, matches reaching back to [historyStart], and
     * append it to [out]; [last] adds the end-of-data symbol. The caller has inserted nothing:
     * the chains are reset to [buffer] here when [fresh].
     */
    fun block(buffer: ByteArray, historyStart: Int, start: Int, end: Int, last: Boolean, out: Bytes, fresh: Boolean) {
        if (fresh) {
            chains.reset(buffer)
            chains.insertUntil(historyStart, historyStart)
        } else {
            chains.replaceBuffer(buffer)
        }
        chains.insertUntil(start, end)
        if (mode == OPTIMAL) optimal(buffer, start, end) else parse(buffer, start, end)
        write(last, out)
    }

    /** Forget the first [drop] buffer positions, after the caller moved its bytes down. */
    fun slide(drop: Int) = chains.slide(drop)

    private fun addLiteral(b: Int) { itemLength[itemCount] = 0; items[itemCount++] = b }
    private fun addMatch(length: Int, offset: Int) { itemLength[itemCount] = length; items[itemCount++] = offset }

    private fun parse(data: ByteArray, start: Int, end: Int) {
        itemCount = 0
        var p = start
        var pending = -1L
        while (p < end) {
            var match = if (pending >= 0) pending else chains.longest(p, end, MAX_OFFSET, MAX_LENGTH, nice, depth)
            pending = -1
            if (match != 0L && mode == LAZY) {
                val length = (match ushr 32).toInt()
                if (length < nice && p + 1 < end) {
                    val next = chains.longest(p + 1, end, MAX_OFFSET, MAX_LENGTH, nice, maxOf(1, depth / 2))
                    if ((next ushr 32).toInt() > length) {
                        addLiteral(data[p].toInt() and 0xFF)
                        p++
                        pending = next
                        continue
                    }
                }
            }
            if (match == 0L) {
                addLiteral(data[p].toInt() and 0xFF)
                p++
            } else {
                val length = (match ushr 32).toInt()
                addMatch(length, match.toInt())
                p += length
            }
        }
    }

    // ---- Near-optimal parsing ----

    private var cost = IntArray(BLOCK + 1)
    private var from = IntArray(BLOCK + 1)
    private var how = IntArray(BLOCK + 1)
    private var matchLengths = IntArray(BLOCK * 4)
    private var matchOffsets = IntArray(BLOCK * 4)
    private var matchStart = IntArray(BLOCK + 1)
    private val symbolCost = IntArray(SYMBOLS)
    private val found = IntArray(64)
    private val foundOffsets = IntArray(64)

    private fun optimal(data: ByteArray, start: Int, end: Int) {
        val n = end - start
        // Gather the matches of every position once; the passes reuse them.
        var stored = 0
        var p = start
        var skipTo = start
        while (p < end) {
            matchStart[p - start] = stored
            if (p >= skipTo) {
                val count = chains.matches(p, end, MAX_OFFSET, MAX_LENGTH, nice, depth, found, foundOffsets)
                if (stored + count > matchLengths.size) {
                    matchLengths = matchLengths.copyOf(matchLengths.size * 2)
                    matchOffsets = matchOffsets.copyOf(matchOffsets.size * 2)
                }
                for (k in 0 until count) { matchLengths[stored + k] = found[k]; matchOffsets[stored + k] = foundOffsets[k] }
                stored += count
                // A match of the nice length is taken whole: the positions it covers are not searched.
                if (count > 0 && found[count - 1] >= nice) skipTo = p + found[count - 1]
            }
            p++
        }
        matchStart[n] = stored
        // The first pass prices symbols with a fixed model, each later one with the codes the
        // previous pass's parse would get.
        for (s in 0 until SYMBOLS) symbolCost[s] = if (s < 256) 8 else 9
        repeat(passes) { pass ->
            if (pass > 0) {
                countFrequencies(false)
                val lengths = MatchChains.lengths(frequencies.copyOf(), MAX_CODE)
                for (s in 0 until SYMBOLS) symbolCost[s] = if (lengths[s] == 0) UNUSED_COST else lengths[s]
            }
            dynamicProgram(data, start, n)
        }
    }

    private fun matchCost(length: Int, offset: Int): Int {
        val bits = 31 - offset.countLeadingZeroBits()
        val l = length - MIN_MATCH
        val symbol = 256 + (bits shl 4) + minOf(l, 15)
        var c = symbolCost[symbol] + bits
        if (l >= 15) c += if (l - 15 < 255) 8 else 24
        return c
    }

    private fun dynamicProgram(data: ByteArray, start: Int, n: Int) {
        cost.fill(Int.MAX_VALUE, 0, n + 1)
        cost[0] = 0
        for (i in 0 until n) {
            val here = cost[i]
            if (here == Int.MAX_VALUE) continue
            val lit = here + symbolCost[data[start + i].toInt() and 0xFF]
            if (lit < cost[i + 1]) { cost[i + 1] = lit; from[i + 1] = i; how[i + 1] = 0 }
            val first = matchStart[i]
            val last = matchStart[i + 1]
            var shorter = MIN_MATCH - 1
            for (k in first until last) {
                val length = matchLengths[k]
                val offset = matchOffsets[k]
                if (length >= nice && k == last - 1) {
                    // Only the whole long match.
                    val c = here + matchCost(length, offset)
                    if (c < cost[i + length]) { cost[i + length] = c; from[i + length] = i; how[i + length] = offset }
                } else {
                    for (l in shorter + 1..length) {
                        val c = here + matchCost(l, offset)
                        if (c < cost[i + l]) { cost[i + l] = c; from[i + l] = i; how[i + l] = offset }
                    }
                }
                shorter = length
            }
        }
        // Walk back from the end, then lay the items out forwards.
        var count = 0
        var i = n
        while (i > 0) { count++; i = from[i] }
        itemCount = count
        i = n
        var k = count
        while (i > 0) {
            val j = from[i]
            k--
            if (how[i] == 0) { itemLength[k] = 0; items[k] = data[start + j].toInt() and 0xFF }
            else { itemLength[k] = i - j; items[k] = how[i] }
            i = j
        }
    }

    // ---- Output ----

    private fun countFrequencies(last: Boolean) {
        frequencies.fill(0)
        for (k in 0 until itemCount) {
            val item = items[k]
            if (itemLength[k] == 0) { frequencies[item]++; continue }
            val l = itemLength[k] - MIN_MATCH
            val offset = item
            val bits = 31 - offset.countLeadingZeroBits()
            frequencies[256 + (bits shl 4) + minOf(l, 15)]++
        }
        if (last) frequencies[END_OF_DATA]++
    }

    private fun write(last: Boolean, out: Bytes) {
        countFrequencies(last)
        val lengths = MatchChains.lengths(frequencies, MAX_CODE)
        val codes = HuffmanCode.canonicalCodes(lengths)
        val table = ByteArray(TABLE_BYTES)
        for (i in 0 until TABLE_BYTES) table[i] = (lengths[2 * i] or (lengths[2 * i + 1] shl 4)).toByte()
        out.append(table)
        val bits = XcaBitWriter(out)
        for (k in 0 until itemCount) {
            val item = items[k]
            if (itemLength[k] == 0) { bits.bits(codes[item], lengths[item]); continue }
            val l = itemLength[k] - MIN_MATCH
            val offset = item
            val offsetBits = 31 - offset.countLeadingZeroBits()
            val symbol = 256 + (offsetBits shl 4) + minOf(l, 15)
            bits.bits(codes[symbol], lengths[symbol])
            if (l >= 15) {
                if (l - 15 < 255) bits.byte(l - 15) else { bits.byte(255); bits.byte(l); bits.byte(l ushr 8) }
            }
            bits.bits(offset - (1 shl offsetBits), offsetBits)
        }
        if (last) bits.bits(codes[END_OF_DATA], lengths[END_OF_DATA])
        bits.flush()
    }

    /**
     * The bit writer of [MS-XCA] 2.1.4.3: bits fill 16-bit little-endian words most significant
     * bit first, and two words are reserved ahead, so whole bytes written meanwhile land where a
     * decoder that keeps 32 bits loaded reads them next.
     */
    private class XcaBitWriter(private val out: Bytes) {
        private var word1 = out.size
        private var word2 = out.size + 2
        private var free = 16
        private var next = 0

        init {
            out.append(0); out.append(0); out.append(0); out.append(0)
        }

        fun bits(value: Int, count: Int) {
            if (count == 0) return
            if (free >= count) {
                free -= count
                next = (next shl count) or value
            } else {
                next = (next shl free) or (value ushr (count - free))
                free -= count
                put(word1, next)
                word1 = word2
                word2 = out.size
                out.append(0); out.append(0)
                free += 16
                next = value
            }
        }

        fun byte(value: Int) = out.append(value and 0xFF)

        fun flush() {
            next = next shl free
            put(word1, next)
            put(word2, 0)
        }

        private fun put(at: Int, value: Int) {
            out.set(at, value.toByte())
            out.set(at + 1, (value ushr 8).toByte())
        }
    }

    companion object {
        const val BLOCK = 65536
        const val MIN_MATCH = 3
        const val MAX_LENGTH = 65535 + MIN_MATCH
        const val MAX_OFFSET = 65535
        private const val SYMBOLS = 512
        private const val TABLE_BYTES = 256
        private const val END_OF_DATA = 256
        private const val MAX_CODE = 15
        private const val UNUSED_COST = 11
        private const val GREEDY = 0
        private const val LAZY = 1
        private const val OPTIMAL = 2

        /** Encode [data] as a whole [MS-XCA] stream at [level]. */
        fun compress(data: ByteArray, level: Int): ByteArray {
            val out = Bytes(maxOf(300, data.size / 2 + 300))
            val encoder = XpressEncoder(level)
            var start = 0
            do {
                val end = minOf(data.size, start + BLOCK)
                encoder.block(data, maxOf(0, start - MAX_OFFSET), start, end, end == data.size, out, fresh = start == 0)
                start = end
            } while (start < data.size)
            return out.takeByteArray()
        }
    }

    /** Streaming [compress]: a block is coded once the input past it arrives, or at [finish]. */
    class Session(level: Int, private val sink: ByteSink) : EncoderSession {
        private val encoder = XpressEncoder(level)
        private var buffer = ByteArray(2 * BLOCK + MAX_OFFSET)
        private var history = 0
        private var size = 0
        private var fresh = true
        private var finished = false

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            while (at < end) {
                // A full block is coded only once more input shows it is not the last.
                if (size - history == BLOCK) emit(false)
                val n = minOf(end - at, history + BLOCK - size)
                bytes.copyInto(buffer, size, at, at + n)
                size += n
                at += n
            }
        }

        /** Nothing is written before [finish]: the last block alone carries the end symbol. */
        override fun flush() {
            check(!finished) { "the session is finished" }
        }

        override fun finish() {
            if (finished) return
            finished = true
            emit(true)
        }

        private fun emit(last: Boolean) {
            val out = Bytes(BLOCK / 2 + 300)
            encoder.block(buffer, 0, history, size, last, out, fresh)
            fresh = false
            val bytes = out.takeByteArray()
            sink.write(bytes, 0, bytes.size)
            // Keep the last 64 KiB as history for the next block.
            val keep = minOf(size, MAX_OFFSET)
            val drop = size - keep
            if (drop > 0) {
                buffer.copyInto(buffer, 0, drop, size)
                encoder.slide(drop)
            }
            history = keep
            size = keep
        }
    }
}
