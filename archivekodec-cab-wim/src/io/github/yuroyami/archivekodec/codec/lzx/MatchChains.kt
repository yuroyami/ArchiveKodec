package io.github.yuroyami.archivekodec.codec.lzx

import io.github.yuroyami.archivekodec.codec.huffman.HuffmanCode

/**
 * Hash chains over a buffer of history and input, the match finder of the LZX and XPRESS
 * encoders: every position is inserted under a hash of its next three bytes, and a search walks
 * the positions with the same hash from the nearest back, up to a depth. [matches] gives, for the
 * parsers that weigh every length, each match longer than the one before it, nearest first;
 * [longest] gives the longest for greedy and lazy parsing.
 *
 * [slide] drops the oldest bytes of the buffer, so a stream's encoder keeps its window and the
 * piece being coded, not the whole stream.
 */
internal class MatchChains(capacity: Int, private val hashBits: Int = 16) {
    var data: ByteArray = ByteArray(0)
        private set
    private val head = IntArray(1 shl hashBits) { -1 }
    private var previous = IntArray(capacity)

    /** The next position to insert; everything before it is in the chains. */
    var inserted: Int = 0
        private set

    /** Search [buffer], whose positions before [from] are history that matches may reach into. */
    fun reset(buffer: ByteArray) {
        data = buffer
        head.fill(-1)
        if (previous.size < buffer.size) previous = IntArray(buffer.size)
        inserted = 0
    }

    /** Use [buffer] after it grew or its content moved by [slide]; the chains stay. */
    fun replaceBuffer(buffer: ByteArray) {
        data = buffer
        if (previous.size < buffer.size) previous = previous.copyOf(buffer.size)
    }

    private fun hash(p: Int): Int {
        val v = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8) or ((data[p + 2].toInt() and 0xFF) shl 16)
        return (v * -0x61c88647) ushr (32 - hashBits)
    }

    /** Insert every position before [p] whose three bytes lie before [end]. */
    fun insertUntil(p: Int, end: Int) {
        val last = minOf(p, end - 2)
        while (inserted < last) {
            val h = hash(inserted)
            previous[inserted] = head[h]
            head[h] = inserted
            inserted++
        }
        if (inserted < p) inserted = p
    }

    /**
     * The matches at [p] that end by [end], at most [maxOffset] back and [maxLength] long: each
     * longer than the last, nearest first, into [lengths] and [offsets]. The search stops after
     * [depth] candidates or at a match of [nice] bytes. Returns the count.
     */
    fun matches(p: Int, end: Int, maxOffset: Int, maxLength: Int, nice: Int, depth: Int, lengths: IntArray, offsets: IntArray): Int {
        insertUntil(p, end)
        val limit = minOf(maxLength, end - p)
        if (limit < 3) return 0
        var count = 0
        var best = 2
        var candidate = head[hash(p)]
        var left = depth
        val d = data
        while (candidate >= 0 && left-- > 0) {
            val offset = p - candidate
            if (offset > maxOffset) break
            if (d[candidate + best] == d[p + best] && d[candidate] == d[p] && d[candidate + 1] == d[p + 1]) {
                var l = 2
                while (l < limit && d[candidate + l] == d[p + l]) l++
                if (l > best) {
                    best = l
                    lengths[count] = l
                    offsets[count] = offset
                    count++
                    if (l >= nice || l == limit) break
                }
            }
            candidate = previous[candidate]
        }
        return count
    }

    /** The longest match at [p] as `length shl 32 or offset`, or 0 when none reaches three bytes. */
    fun longest(p: Int, end: Int, maxOffset: Int, maxLength: Int, nice: Int, depth: Int): Long {
        insertUntil(p, end)
        val limit = minOf(maxLength, end - p)
        if (limit < 3) return 0
        var best = 2
        var bestOffset = 0
        var candidate = head[hash(p)]
        var left = depth
        val d = data
        while (candidate >= 0 && left-- > 0) {
            val offset = p - candidate
            if (offset > maxOffset) break
            if (d[candidate + best] == d[p + best] && d[candidate] == d[p] && d[candidate + 1] == d[p + 1]) {
                var l = 2
                while (l < limit && d[candidate + l] == d[p + l]) l++
                if (l > best) {
                    best = l
                    bestOffset = offset
                    if (l >= nice || l == limit) break
                }
            }
            candidate = previous[candidate]
        }
        return if (best >= 3) (best.toLong() shl 32) or bestOffset.toLong() else 0
    }

    /**
     * Forget the first [drop] positions, after the caller moved the buffer's bytes down by as many.
     * A long match may have left positions past [drop] uninserted; they are inserted as history
     * when the next search reaches them.
     */
    fun slide(drop: Int) {
        for (i in head.indices) head[i] = if (head[i] >= drop) head[i] - drop else -1
        for (i in 0 until inserted - drop) {
            val v = previous[i + drop]
            previous[i] = if (v >= drop) v - drop else -1
        }
        inserted = maxOf(0, inserted - drop)
    }

    companion object {
        /**
         * Huffman code lengths of at most [maxLength] bits for [frequencies], with at least two
         * symbols coded, since the decoders accept only complete codes.
         */
        fun lengths(frequencies: IntArray, maxLength: Int): IntArray {
            var used = 0
            for (f in frequencies) if (f > 0) used++
            if (used < 2) {
                var added = 0
                for (i in frequencies.indices) {
                    if (frequencies[i] == 0) { frequencies[i] = 1; added++ }
                    if (used + added >= 2) break
                }
            }
            return HuffmanCode.lengths(frequencies, maxLength)
        }
    }
}
