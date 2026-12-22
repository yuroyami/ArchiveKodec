package io.github.yuroyami.archivekodec.codec.lzx

import io.github.yuroyami.archivekodec.util.commonLength
import io.github.yuroyami.archivekodec.codec.huffman.HuffmanCode

/**
 * LZX encoder, in the two forms [Lzx] decodes: a cabinet folder's stream (an E8 header, then
 * one block per 32 KiB frame, each frame ending on a 16-bit boundary, matches reaching back
 * through the window across frames but never past a frame's end) and a WIM chunk (coded alone,
 * E8 translation always on with WIM's size of 12,000,000, a shorter block size field, no frames).
 *
 * Each block is verbatim or aligned-offset, whichever is smaller, or stored when coding does not
 * pay; its trees are coded as deltas from the previous block's through pretrees with run codes.
 * Matches come from hash chains; the repeated-offset queue is honoured, a match at one of its
 * three offsets being coded as such.
 *
 * Levels follow wimlib's (1 to 100, 50 by default): up to 34 a lazy parse with a search depth of
 * 3 * level and a nice length of 4 * level; above, a near-optimal parse that prices every
 * literal, repeated-offset match and match length by the previous pass's codes, carrying the
 * offset queue along the cheapest path, with depth 24 * level / 50, nice length 48 * level / 50
 * and one to four passes. Written from the format (the LZX DELTA specification and the decoders);
 * wimlib's compressor (LGPL) was read only for its level scaling.
 */
internal class LzxEncoder(private val windowBits: Int, level: Int, private val wim: Boolean, private val e8Size: Int) {
    private val windowSize = 1 shl windowBits
    private val slots = Lzx.positionSlots(windowBits)
    private val mainSymbols = 256 + 8 * slots
    private val maxOffset = minOf(windowSize - 3, Lzx.POSITION_BASE[slots - 1] + (1 shl Lzx.EXTRA_BITS[slots - 1]) - 1 - 2)

    private val optimal = level > MAX_FAST_LEVEL
    private val depth = if (optimal) maxOf(1, 48 * level / 50) else maxOf(1, 60 * level / 20)
    private val nice = minOf(MAX_MATCH, if (optimal) maxOf(3, 48 * level / 50) else maxOf(3, 80 * level / 20))
    private val passes = if (!optimal) 0 else 1 + (if (level >= 45) 1 else 0) + (if (level >= 70) 1 else 0) + (if (level >= 100) 1 else 0)

    // The stream's state across blocks.
    private val previousMain = IntArray(mainSymbols)
    private val previousLength = IntArray(LENGTH_SYMBOLS)
    private var r0 = 1
    private var r1 = 1
    private var r2 = 1
    private var started = false

    // History and the piece being coded; buffer[0] is stream position [base]. It grows to twice the
    // window as input arrives, and slides once for each window of input after that.
    private var buffer = ByteArray(if (wim) 0 else 2 * FRAME)
    private var held = 0
    private var base = 0L
    private val chains = MatchChains(buffer.size)

    private val out = Bytes(FRAME + 1024)
    private val bits = BitWriter(out)

    /**
     * Encode the next cabinet frame, `data[from, from + length)`: 32 KiB but for the last. Returns
     * the frame's compressed bytes, which end on a 16-bit boundary and are one data block's worth.
     */
    fun frame(data: ByteArray, from: Int, length: Int): ByteArray {
        require(!wim && length in 0..FRAME)
        if (!started) {
            started = true
            chains.reset(buffer)
            if (e8Size != 0) { bits.write(1, 1); bits.write(e8Size ushr 16, 16); bits.write(e8Size and 0xFFFF, 16) } else bits.write(0, 1)
        }
        if (held + length > buffer.size && buffer.size < 2 * windowSize) {
            buffer = buffer.copyOf(2 * buffer.size)
            chains.replaceBuffer(buffer)
        } else if (held + length > buffer.size) {
            val drop = held - windowSize
            buffer.copyInto(buffer, 0, drop, held)
            chains.slide(drop)
            held -= drop
            base += drop
        }
        data.copyInto(buffer, held, from, from + length)
        if (e8Size != 0 && (base + held) / FRAME < 32768) e8Forward(buffer, held, held + length, e8Size, (base + held).toInt())
        val start = held
        held += length
        if (length > 0) block(start, held)
        bits.align()
        return out.takeCopy()
    }

    /** Encode one WIM chunk, all of [data], into its compressed bytes. */
    private fun chunk(data: ByteArray): ByteArray {
        buffer = data.copyOf()
        held = buffer.size
        chains.reset(buffer)
        e8Forward(buffer, 0, held, WIM_E8_SIZE, 0)
        var start = 0
        while (start < held) {
            val end = minOf(held, start + FRAME)
            block(start, end)
            start = end
        }
        bits.align()
        return out.takeByteArray()
    }

    // ---- Parsing ----

    // Items: itemLength 0 is a literal itemValue; else a match of that length and code itemValue
    // (0 to 2 a repeated offset, 3 and up the formatted offset, offset + 2).
    private var itemLength = IntArray(FRAME + 1)
    private var itemValue = IntArray(FRAME + 1)
    private var itemCount = 0

    private fun addItem(length: Int, value: Int) {
        if (itemCount == itemLength.size) {
            itemLength = itemLength.copyOf(itemCount * 2)
            itemValue = itemValue.copyOf(itemCount * 2)
        }
        itemLength[itemCount] = length
        itemValue[itemCount] = value
        itemCount++
    }

    private fun matchLength(p: Int, offset: Int, limit: Int): Int = commonLength(buffer, p - offset, p, limit)

    /** A lazy parse of `[start, end)` from the current queue, which it advances. */
    private fun lazyParse(start: Int, end: Int) {
        itemCount = 0
        var p = start
        while (p < end) {
            val limit = minOf(MAX_MATCH, end - p)
            if (limit < MIN_MATCH) { addItem(0, buffer[p].toInt() and 0xFF); p++; continue }
            var repLength = 0
            var repIndex = 0
            for (k in 0..2) {
                val r = when (k) { 0 -> r0; 1 -> r1; else -> r2 }
                if (r > p) continue
                val l = matchLength(p, r, limit)
                if (l > repLength) { repLength = l; repIndex = k }
            }
            val found = if (repLength >= nice) 0L else chains.longest(p, end, maxOffset, limit, nice, depth)
            var length = (found ushr 32).toInt()
            var offset = found.toInt()
            if (length > 0 && (offset == r0 || offset == r1 || offset == r2)) {
                // The chains found a repeated offset; the repeat check above has it already.
                length = 0
            }
            if (repLength >= MIN_MATCH && repLength + 1 >= length) {
                takeRepeat(repIndex, repLength)
                p += repLength
                continue
            }
            if (length >= MIN_MATCH) {
                if (length < nice && p + 1 < end) {
                    val next = chains.longest(p + 1, end, maxOffset, minOf(MAX_MATCH, end - p - 1), nice, maxOf(1, depth / 2))
                    if ((next ushr 32).toInt() > length + 1) {
                        addItem(0, buffer[p].toInt() and 0xFF)
                        p++
                        continue
                    }
                }
                takeExplicit(offset, length)
                p += length
                continue
            }
            if (repLength == 2 && repIndex == 0) {
                takeRepeat(0, 2)
                p += 2
                continue
            }
            addItem(0, buffer[p].toInt() and 0xFF)
            p++
        }
    }

    private fun takeRepeat(k: Int, length: Int) {
        when (k) {
            1 -> { val t = r0; r0 = r1; r1 = t }
            2 -> { val t = r0; r0 = r2; r2 = t }
        }
        addItem(length, k)
    }

    private fun takeExplicit(offset: Int, length: Int) {
        r2 = r1; r1 = r0; r0 = offset
        addItem(length, offset + 2)
    }

    // ---- Near-optimal parsing ----

    private var cost = IntArray(FRAME + 1)
    private var from = IntArray(FRAME + 1)
    private var fromLength = IntArray(FRAME + 1)
    private var fromCode = IntArray(FRAME + 1)
    private var queue0 = IntArray(FRAME + 1)
    private var queue1 = IntArray(FRAME + 1)
    private var queue2 = IntArray(FRAME + 1)
    private var matchFirst = IntArray(FRAME + 1)
    private var matchLengths = IntArray(FRAME * 4)
    private var matchOffsets = IntArray(FRAME * 4)
    private val found = IntArray(MAX_MATCH + 2)
    private val foundOffsets = IntArray(MAX_MATCH + 2)
    private val mainCost = IntArray(mainSymbols)
    private val lengthCost = IntArray(LENGTH_SYMBOLS)

    private fun optimalParse(start: Int, end: Int) {
        val n = end - start
        if (cost.size < n + 1) {
            cost = IntArray(n + 1); from = IntArray(n + 1); fromLength = IntArray(n + 1); fromCode = IntArray(n + 1)
            queue0 = IntArray(n + 1); queue1 = IntArray(n + 1); queue2 = IntArray(n + 1); matchFirst = IntArray(n + 1)
        }
        var stored = 0
        var skipTo = start
        for (p in start until end) {
            matchFirst[p - start] = stored
            if (p < skipTo) continue
            val count = chains.matches(p, end, maxOffset, MAX_MATCH, nice, depth, found, foundOffsets)
            if (stored + count > matchLengths.size) {
                matchLengths = matchLengths.copyOf(maxOf(matchLengths.size * 2, stored + count))
                matchOffsets = matchOffsets.copyOf(matchLengths.size)
            }
            for (k in 0 until count) { matchLengths[stored + k] = found[k]; matchOffsets[stored + k] = foundOffsets[k] }
            stored += count
            if (count > 0 && found[count - 1] >= nice) skipTo = p + found[count - 1]
        }
        matchFirst[n] = stored
        chains.insertUntil(end, end)
        val s0 = r0
        val s1 = r1
        val s2 = r2
        // The first pass prices symbols with a fixed model; each later one with the codes the
        // previous pass's parse would get.
        for (s in 0 until 256) mainCost[s] = 8
        for (s in 256 until mainSymbols) mainCost[s] = 10
        lengthCost.fill(6)
        repeat(passes) { pass ->
            r0 = s0; r1 = s1; r2 = s2
            if (pass > 0) prices()
            program(start, n)
        }
    }

    /** Prices from the codes the current items would get. */
    private fun prices() {
        val main = IntArray(mainSymbols)
        val length = IntArray(LENGTH_SYMBOLS)
        for (k in 0 until itemCount) countItem(k, main, length, null)
        val mainLengths = MatchChains.lengths(main, MAX_CODE)
        for (s in 0 until mainSymbols) mainCost[s] = if (mainLengths[s] == 0) UNUSED_COST else mainLengths[s]
        var any = false
        for (f in length) if (f > 0) any = true
        if (any) {
            val lengthLengths = MatchChains.lengths(length, MAX_CODE)
            for (s in 0 until LENGTH_SYMBOLS) lengthCost[s] = if (lengthLengths[s] == 0) UNUSED_COST else lengthLengths[s]
        } else {
            lengthCost.fill(UNUSED_COST - 4)
        }
    }

    private fun lengthPart(main: Int, l: Int): Int {
        val header = l - MIN_MATCH_CODED
        return if (header < 7) mainCost[main + header] else mainCost[main + 7] + lengthCost[header - 7]
    }

    private fun program(start: Int, n: Int) {
        cost.fill(Int.MAX_VALUE, 0, n + 1)
        cost[0] = 0
        queue0[0] = r0; queue1[0] = r1; queue2[0] = r2
        for (i in 0 until n) {
            val here = cost[i]
            if (here == Int.MAX_VALUE) continue
            val p = start + i
            val q0 = queue0[i]
            val q1 = queue1[i]
            val q2 = queue2[i]
            val literal = here + mainCost[buffer[p].toInt() and 0xFF]
            if (literal < cost[i + 1]) set(i + 1, literal, i, 0, 0, q0, q1, q2)
            val limit = minOf(MAX_MATCH, n - i)
            if (limit < MIN_MATCH_CODED) continue
            for (k in 0..2) {
                val r = when (k) { 0 -> q0; 1 -> q1; else -> q2 }
                if (r > p || (k == 1 && r == q0) || (k == 2 && (r == q0 || r == q1))) continue
                val l = matchLength(p, r, limit)
                if (l < MIN_MATCH_CODED) continue
                val main = 256 + (k shl 3)
                val a = when (k) { 0 -> q0; 1 -> q1; else -> q2 }
                val b = when (k) { 1 -> q0; else -> q1 }
                val c = when (k) { 2 -> q0; else -> q2 }
                val top = if (l >= nice) l else 2
                for (len in maxOf(MIN_MATCH_CODED, top)..l) {
                    val total = here + lengthPart(main, len)
                    if (total < cost[i + len]) set(i + len, total, i, len, k, a, b, c)
                }
            }
            val first = matchFirst[i]
            val last = matchFirst[i + 1]
            var shorter = MIN_MATCH - 1
            for (m in first until last) {
                val length = minOf(matchLengths[m], limit)
                val offset = matchOffsets[m]
                if (offset == q0 || offset == q1 || offset == q2) { shorter = length; continue }
                val formatted = offset + 2
                val slot = slotOf(formatted)
                val main = 256 + (slot shl 3)
                val extra = Lzx.EXTRA_BITS[slot]
                val lowest = if (length >= nice && m == last - 1) length else shorter + 1
                for (len in lowest..length) {
                    val total = here + lengthPart(main, len) + extra
                    if (total < cost[i + len]) set(i + len, total, i, len, formatted, offset, q0, q1)
                }
                shorter = length
            }
        }
        var count = 0
        var i = n
        while (i > 0) { count++; i = from[i] }
        if (itemLength.size < count) { itemLength = IntArray(count); itemValue = IntArray(count) }
        itemCount = count
        i = n
        var k = count
        while (i > 0) {
            val j = from[i]
            k--
            if (fromLength[i] == 0) { itemLength[k] = 0; itemValue[k] = buffer[start + j].toInt() and 0xFF }
            else { itemLength[k] = fromLength[i]; itemValue[k] = fromCode[i] }
            i = j
        }
        r0 = queue0[n]; r1 = queue1[n]; r2 = queue2[n]
    }

    private fun set(at: Int, total: Int, j: Int, length: Int, code: Int, a: Int, b: Int, c: Int) {
        cost[at] = total; from[at] = j; fromLength[at] = length; fromCode[at] = code
        queue0[at] = a; queue1[at] = b; queue2[at] = c
    }

    // ---- Blocks ----

    private fun countItem(k: Int, main: IntArray, length: IntArray, aligned: IntArray?) {
        val l = itemLength[k]
        if (l == 0) { main[itemValue[k]]++; return }
        val code = itemValue[k]
        val slot = if (code < 3) code else slotOf(code)
        val header = l - MIN_MATCH_CODED
        main[256 + (slot shl 3) + minOf(header, 7)]++
        if (header >= 7) length[header - 7]++
        if (aligned != null && code >= 3 && Lzx.EXTRA_BITS[slot] >= 3) aligned[(code - Lzx.POSITION_BASE[slot]) and 7]++
    }

    private fun block(start: Int, end: Int) {
        val s0 = r0
        val s1 = r1
        val s2 = r2
        if (optimal) optimalParse(start, end) else lazyParse(start, end)
        val main = IntArray(mainSymbols)
        val length = IntArray(LENGTH_SYMBOLS)
        val aligned = IntArray(ALIGNED_SYMBOLS)
        for (k in 0 until itemCount) countItem(k, main, length, aligned)
        val mainLengths = MatchChains.lengths(main.copyOf(), MAX_CODE)
        val lengthLengths = if (length.any { it > 0 }) MatchChains.lengths(length.copyOf(), MAX_CODE) else IntArray(LENGTH_SYMBOLS)
        val alignedLengths = MatchChains.lengths(aligned.copyOf(), MAX_ALIGNED)

        // The data's cost in bits as verbatim and as aligned-offset coding.
        var verbatim = 0L
        var alignedBits = 24L
        for (s in 0 until mainSymbols) {
            verbatim += main[s].toLong() * mainLengths[s]
            if (s >= 256) {
                val slot = (s - 256) ushr 3
                val extra = Lzx.EXTRA_BITS[slot]
                // Extra bits per use, for explicit slots.
                if (slot >= 3) verbatim += main[s].toLong() * extra
                if (slot >= 3) alignedBits += main[s].toLong() * (if (extra >= 3) extra - 3 else extra)
            }
        }
        for (s in 0 until LENGTH_SYMBOLS) verbatim += length[s].toLong() * lengthLengths[s]
        alignedBits += verbatim - extraBits(main)
        for (s in 0 until ALIGNED_SYMBOLS) alignedBits += aligned[s].toLong() * alignedLengths[s]
        val useAligned = alignedBits < verbatim

        val trees = Bits()
        val treeBits = trees.lengths(mainLengths, previousMain, 0, 256) + trees.lengths(mainLengths, previousMain, 256, mainSymbols) +
            trees.lengths(lengthLengths, previousLength, 0, LENGTH_SYMBOLS)
        val coded = 3 + sizeFieldBits(end - start) + treeBits + minOf(verbatim, alignedBits)
        val stored = 3 + sizeFieldBits(end - start) + 16 + 96 + 8L * (end - start)
        if (coded >= stored) {
            r0 = s0; r1 = s1; r2 = s2
            bits.write(UNCOMPRESSED, 3)
            sizeField(end - start)
            if (bits.pending == 0) bits.write(0, 16) else bits.align()
            for (r in intArrayOf(r0, r1, r2)) { out.append(r and 0xFF); out.append((r ushr 8) and 0xFF); out.append((r ushr 16) and 0xFF); out.append(r ushr 24) }
            out.append(buffer, start, end - start)
            if ((end - start) and 1 != 0) out.append(0)
            return
        }
        bits.write(if (useAligned) ALIGNED else VERBATIM, 3)
        sizeField(end - start)
        if (useAligned) for (s in 0 until ALIGNED_SYMBOLS) bits.write(alignedLengths[s], 3)
        trees.replay(bits)
        mainLengths.copyInto(previousMain)
        lengthLengths.copyInto(previousLength)

        val mainCodes = HuffmanCode.canonicalCodes(mainLengths)
        val lengthCodes = HuffmanCode.canonicalCodes(lengthLengths)
        val alignedCodes = HuffmanCode.canonicalCodes(alignedLengths)
        for (k in 0 until itemCount) {
            val l = itemLength[k]
            if (l == 0) { val b = itemValue[k]; bits.write(mainCodes[b], mainLengths[b]); continue }
            val code = itemValue[k]
            val slot = if (code < 3) code else slotOf(code)
            val header = l - MIN_MATCH_CODED
            val symbol = 256 + (slot shl 3) + minOf(header, 7)
            bits.write(mainCodes[symbol], mainLengths[symbol])
            if (header >= 7) bits.write(lengthCodes[header - 7], lengthLengths[header - 7])
            if (code >= 3) {
                val extra = Lzx.EXTRA_BITS[slot]
                val footer = code - Lzx.POSITION_BASE[slot]
                if (useAligned && extra >= 3) {
                    bits.write(footer ushr 3, extra - 3)
                    bits.write(alignedCodes[footer and 7], alignedLengths[footer and 7])
                } else {
                    bits.write(footer, extra)
                }
            }
        }
    }

    private fun extraBits(main: IntArray): Long {
        var total = 0L
        for (s in 256 until mainSymbols) {
            val slot = (s - 256) ushr 3
            if (slot >= 3) total += main[s].toLong() * Lzx.EXTRA_BITS[slot]
        }
        return total
    }

    private fun sizeFieldBits(size: Int): Int = if (!wim) 24 else if (size == FRAME) 1 else if (windowBits >= 16) 25 else 17

    private fun sizeField(size: Int) {
        if (!wim) { bits.write(size ushr 8, 16); bits.write(size and 0xFF, 8); return }
        if (size == FRAME) { bits.write(1, 1); return }
        bits.write(0, 1)
        if (windowBits >= 16) { bits.write(size ushr 8, 16); bits.write(size and 0xFF, 8) } else bits.write(size, 16)
    }

    private fun slotOf(formatted: Int): Int {
        var lo = 0
        var hi = slots - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (Lzx.POSITION_BASE[mid] <= formatted) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** Bits written most significant first into little-endian 16-bit words. */
    private class BitWriter(private val out: Bytes) {
        private var word = 0

        /** Bits in [word], 0 to 15. */
        var pending = 0
            private set

        fun write(value: Int, count: Int) {
            var n = count
            while (n > 0) {
                val take = minOf(n, 16 - pending)
                val chunk = (value ushr (n - take)) and ((1 shl take) - 1)
                word = (word shl take) or chunk
                pending += take
                n -= take
                if (pending == 16) {
                    out.append(word and 0xFF); out.append((word ushr 8) and 0xFF)
                    word = 0
                    pending = 0
                }
            }
        }

        fun align() {
            if (pending > 0) write(0, 16 - pending)
        }
    }

    /** A tree's code lengths as pretree-coded deltas, measured first and written once chosen. */
    private class Bits {
        private val writes = ArrayList<Long>()

        /** Code `lengths[first, last)` against [previous]; returns the bits it takes. */
        fun lengths(lengths: IntArray, previous: IntArray, first: Int, last: Int): Int {
            val symbols = ArrayList<Int>()
            val extras = ArrayList<Int>()
            var i = first
            while (i < last) {
                val v = lengths[i]
                var run = 1
                while (i + run < last && lengths[i + run] == v) run++
                if (v == 0 && run >= 20) {
                    val n = minOf(run, 51)
                    symbols += 18; extras += n - 20; i += n; continue
                }
                if (v == 0 && run >= 4) {
                    val n = minOf(run, 19)
                    symbols += 17; extras += n - 4; i += n; continue
                }
                if (run >= 4) {
                    val n = minOf(run, 5)
                    symbols += 19; extras += ((n - 4) shl 8) or ((previous[i] - v + 17) % 17); i += n; continue
                }
                symbols += (previous[i] - v + 17) % 17; extras += 0
                i++
            }
            val frequencies = IntArray(PRETREE_SYMBOLS)
            for ((k, s) in symbols.withIndex()) {
                frequencies[s]++
                if (s == 19) frequencies[extras[k] and 0xFF]++
            }
            val tree = MatchChains.lengths(frequencies, MAX_PRETREE)
            val codes = HuffmanCode.canonicalCodes(tree)
            var total = 0
            fun put(value: Int, count: Int) { writes += (value.toLong() shl 8) or count.toLong(); total += count }
            for (s in 0 until PRETREE_SYMBOLS) put(tree[s], 4)
            for ((k, s) in symbols.withIndex()) {
                put(codes[s], tree[s])
                when (s) {
                    17 -> put(extras[k], 4)
                    18 -> put(extras[k], 5)
                    19 -> { put(extras[k] ushr 8, 1); val d = extras[k] and 0xFF; put(codes[d], tree[d]) }
                }
            }
            return total
        }

        fun replay(bits: BitWriter) {
            for (w in writes) bits.write((w ushr 8).toInt(), (w and 0xFF).toInt())
        }
    }

    companion object {
        const val FRAME = 32768
        private const val VERBATIM = 1
        private const val ALIGNED = 2
        private const val UNCOMPRESSED = 3
        private const val MIN_MATCH_CODED = 2
        private const val MIN_MATCH = 3
        private const val MAX_MATCH = 257
        private const val LENGTH_SYMBOLS = 249
        private const val ALIGNED_SYMBOLS = 8
        private const val PRETREE_SYMBOLS = 20
        private const val MAX_CODE = 15
        private const val MAX_ALIGNED = 7
        private const val MAX_PRETREE = 15
        private const val UNUSED_COST = 11
        private const val MAX_FAST_LEVEL = 34
        const val WIM_E8_SIZE = 12_000_000

        /**
         * Encode a WIM chunk: [data], compressed alone with a 2^[windowBits] window (the chunk
         * size rounded up, at least 2^15) at [level].
         */
        fun wimChunk(data: ByteArray, windowBits: Int, level: Int): ByteArray =
            LzxEncoder(windowBits, level, wim = true, e8Size = 0).chunk(data)

        /** Turn relative `E8` call operands in [start, end) into absolute ones; [data] starts at stream position [base]. */
        fun e8Forward(data: ByteArray, start: Int, end: Int, fileSize: Int, base: Int) {
            if (end - start <= 10) return
            var i = start
            val tail = end - 10
            while (i < tail) {
                if (data[i] != 0xE8.toByte()) { i++; continue }
                val current = base + (i - start)
                val relative = (data[i + 1].toInt() and 0xFF) or ((data[i + 2].toInt() and 0xFF) shl 8) or
                    ((data[i + 3].toInt() and 0xFF) shl 16) or (data[i + 4].toInt() shl 24)
                if (relative >= -current && relative < fileSize) {
                    val absolute = if (relative < fileSize - current) relative + current else relative - fileSize
                    data[i + 1] = absolute.toByte(); data[i + 2] = (absolute ushr 8).toByte()
                    data[i + 3] = (absolute ushr 16).toByte(); data[i + 4] = (absolute ushr 24).toByte()
                }
                i += 5
            }
        }
    }
}
