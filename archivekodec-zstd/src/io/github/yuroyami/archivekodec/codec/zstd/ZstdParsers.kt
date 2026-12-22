/*
 * Ported from zstd 1.5.5 (lib/compress: zstd_fast.c, zstd_double_fast.c, zstd_lazy.c, zstd_opt.c).
 *
 * Copyright (c) Meta Platforms, Inc. and affiliates. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification, are
 * permitted provided that the following conditions are met:
 *  - Redistributions of source code must retain the above copyright notice, this list of
 *    conditions and the following disclaimer.
 *  - Redistributions in binary form must reproduce the above copyright notice, this list of
 *    conditions and the following disclaimer in the documentation and/or other materials
 *    provided with the distribution.
 *  - Neither the name Facebook, nor Meta, nor the names of its contributors may be used to
 *    endorse or promote products derived from this software without specific prior written
 *    permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS
 * OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF
 * MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE
 * COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
 * EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE
 * GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
 * NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
 * OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.util.hash64
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.readI64Le

// The match finders and parsers of the zstd encoder, one per strategy, after zstd's own design.
// Positions are indices into the whole input; a match reaches back at most the window, and
// never before the input. Each parser fills a SequenceStore for one block, with the literals
// after its last match.

internal fun read32(d: ByteArray, i: Int): Int = readI32Le(d, i)

internal fun read64(d: ByteArray, i: Int): Long = readI64Le(d, i)

/** zstd's multiplicative hash of the [mls] bytes at [i], in [bits] bits. */
internal fun hashAt(d: ByteArray, i: Int, bits: Int, mls: Int): Int = when (mls) {
    3 -> ((read32(d, i) shl 8) * 506832829) ushr (32 - bits)
    4 -> (read32(d, i) * -1640531535) ushr (32 - bits)
    5 -> hash64(d, i, 24, 207, 465362107, bits)
    6 -> hash64(d, i, 16, 53019, -1126383717, bits)
    7 -> hash64(d, i, 8, 13573052, -591420061, bits)
    else -> hash64(d, i, 0, -820265764, -1213897629, bits)
}

/** How many bytes from [a] equal those from [b] (b < a), stopping at [limit]. */
internal fun matchCount(d: ByteArray, a: Int, b: Int, limit: Int): Int {
    var n = 0
    while (a + n + 4 <= limit) {
        // Little-endian words put the first byte that differs in the low bits.
        val different = readI32Le(d, a + n) xor readI32Le(d, b + n)
        if (different != 0) return n + (different.countTrailingZeroBits() ushr 3)
        n += 4
    }
    while (a + n < limit && d[a + n] == d[b + n]) n++
    return n
}

private const val SEARCH_STRENGTH = 8

/**
 * How far back matches reach: [window] bytes, and never before [floor]. With a dictionary before
 * the input, the encoder lifts the window while the frame's output still fits its window, as
 * zstd does, so that the whole dictionary stays in reach, and raises the floor past the
 * dictionary once it does not.
 */
internal class MatchBounds(var window: Int) {
    var floor = 0

    /** Follow input that moved [by] bytes towards the buffer's start. */
    fun move(by: Int) { floor = maxOf(0, floor - by) }

    /** The oldest position a match at [pos] may reach. */
    fun low(pos: Int): Int = maxOf(floor, pos - window)
}

/** Follow input that moved [by] bytes towards the buffer's start: positions that left it become -1, which is none. */
internal fun IntArray.movePositions(by: Int) {
    if (by == 0) return
    for (i in indices) {
        val at = this[i]
        this[i] = if (at >= by) at - by else -1
    }
}

internal abstract class ZstdParser(
    protected var data: ByteArray, protected val params: ZstdParams,
    protected val bounds: MatchBounds = MatchBounds(1 shl params.windowLog),
) {
    /** The oldest position a match at [pos] may reach. */
    protected fun windowLow(pos: Int) = bounds.low(pos)

    /**
     * Index the dictionary data[[start] until [end]) before the first block, as
     * ZSTD_loadDictionaryContent does, and resume indexing at [end].
     */
    open fun loadDictionary(start: Int, end: Int) { nextToUpdate = end }

    /**
     * The input now lies in [data], [by] bytes nearer its start; what was before that is gone.
     * [by] is a multiple of the match finder's cycle, 2^[ZstdParams.cycleLog] positions.
     */
    open fun move(data: ByteArray, by: Int) {
        this.data = data
        nextToUpdate = maxOf(0, nextToUpdate - by)
    }

    /** Parse data[[start] until [end]) into [store]. */
    abstract fun parse(store: SequenceStore, start: Int, end: Int)

    /** The repeat offset [rep] when a match at [pos] may use it, else 0. */
    protected fun validRep(rep: Int, pos: Int) = if (rep <= pos - windowLow(pos)) rep else 0

    /**
     * zstd's ms->nextToUpdate: the first position the match finder has not indexed. The fast
     * strategies never move it themselves; long-distance matching does, below.
     */
    open var nextToUpdate: Int = 0

    /** ZSTD_buildSeqStore's limited update at a block's start [ip], after a very long match. */
    fun limitBlockUpdate(ip: Int) {
        if (ip > nextToUpdate + 384) nextToUpdate = ip - minOf(192, ip - nextToUpdate - 384)
    }

    /** ZSTD_ldm_limitTableUpdate: index at most about 512 positions of a long-distance match before [ip]. */
    fun limitTableUpdate(ip: Int) {
        if (ip > nextToUpdate + 1024) nextToUpdate = ip - minOf(512, ip - nextToUpdate - 1024)
    }

    /** ZSTD_ldm_fillFastTables: index the positions before [end] a long-distance match skipped (fast and dfast only). */
    open fun fillFastTables(end: Int) {}
}

/** zstd's fast strategy: one hash table, positions examined in pairs, the step growing over misses. */
internal class FastParser(data: ByteArray, params: ZstdParams, bounds: MatchBounds = MatchBounds(1 shl params.windowLog)) :
    ZstdParser(data, params, bounds) {
    private val hlog = params.hashLog
    private val mls = params.minMatch.coerceIn(4, 7)
    private val table = IntArray(1 shl hlog) { -1 }
    private val stepSize = params.targetLength + (if (params.targetLength == 0) 1 else 0) + 1

    private fun hash(p: Int) = hashAt(data, p, hlog, mls)

    override fun move(data: ByteArray, by: Int) {
        super.move(data, by)
        table.movePositions(by)
    }

    /** ZSTD_fillHashTableForCCtx with ZSTD_dtlm_fast: every third position from [nextToUpdate]. */
    override fun fillFastTables(end: Int) {
        val iend = end - 8
        var ip = nextToUpdate
        while (ip + 3 < iend + 2) { table[hash(ip)] = ip; ip += 3 }
    }

    /** ZSTD_fillHashTable with ZSTD_dtlm_full: every third position, and the two after it where their cells are empty. */
    override fun loadDictionary(start: Int, end: Int) {
        val iend = end - 8
        var ip = start
        while (ip + 3 < iend + 2) {
            table[hash(ip)] = ip
            for (p in 1 until 3) {
                val h = hash(ip + p)
                if (table[h] == -1) table[h] = ip + p
            }
            ip += 3
        }
        nextToUpdate = end
    }

    override fun parse(store: SequenceStore, start: Int, end: Int) {
        val ilimit = end - 8
        var anchor = start
        var ip0 = start + if (start == 0) 1 else 0
        var rep1 = validRep(store.reps[0], ip0)
        var rep2 = validRep(store.reps[1], ip0)
        val stepIncrement = 1 shl (SEARCH_STRENGTH - 1)
        while (true) {
            var step = stepSize
            var nextStep = ip0 + stepIncrement
            var ip1 = ip0 + 1
            var ip2 = ip0 + step
            var ip3 = ip2 + 1
            if (ip3 >= ilimit) break
            var hash0 = hash(ip0)
            var hash1 = hash(ip1)
            var idx = table[hash0]
            var kind = 0 // 0: no match before the limit, 1: repeat match, 2: match at idx
            var current0: Int
            var matchAt = 0
            var length = 0
            while (true) {
                current0 = ip0
                table[hash0] = current0
                if (rep1 > 0 && read32(data, ip2) == read32(data, ip2 - rep1)) {
                    ip0 = ip2
                    matchAt = ip0 - rep1
                    length = if (matchAt > 0 && data[ip0 - 1] == data[matchAt - 1]) 1 else 0
                    ip0 -= length; matchAt -= length
                    length += 4
                    table[hash1] = ip1
                    kind = 1; break
                }
                if (idx >= windowLow(ip0) && read32(data, idx) == read32(data, ip0)) { table[hash1] = ip1; kind = 2; break }
                idx = table[hash1]
                hash0 = hash1; hash1 = hash(ip2)
                ip0 = ip1; ip1 = ip2; ip2 = ip3
                current0 = ip0
                table[hash0] = current0
                if (idx >= windowLow(ip0) && read32(data, idx) == read32(data, ip0)) {
                    if (step <= 4) table[hash1] = ip1
                    kind = 2; break
                }
                idx = table[hash1]
                hash0 = hash1; hash1 = hash(ip2)
                ip0 = ip1; ip1 = ip2
                ip2 = ip0 + step; ip3 = ip1 + step
                if (ip2 >= nextStep) { step++; nextStep += stepIncrement }
                if (ip3 >= ilimit) break
            }
            if (kind == 0) break
            if (kind == 2) {
                matchAt = idx
                rep2 = rep1
                rep1 = ip0 - matchAt
                length = 4
                while (ip0 > anchor && matchAt > 0 && data[ip0 - 1] == data[matchAt - 1]) { ip0--; matchAt--; length++ }
            }
            length += matchCount(data, ip0 + length, matchAt + length, end)
            store.add(data, anchor, ip0 - anchor, ip0 - matchAt, length)
            ip0 += length
            anchor = ip0
            if (ip0 <= ilimit) {
                table[hash(current0 + 2)] = current0 + 2
                table[hash(ip0 - 2)] = ip0 - 2
                if (rep2 > 0) {
                    while (ip0 <= ilimit && read32(data, ip0) == read32(data, ip0 - rep2)) {
                        val r = matchCount(data, ip0 + 4, ip0 + 4 - rep2, end) + 4
                        val t = rep2; rep2 = rep1; rep1 = t
                        table[hash(ip0)] = ip0
                        store.add(data, anchor, 0, rep1, r)
                        ip0 += r
                        anchor = ip0
                    }
                }
            }
        }
        store.addLast(data, anchor, end)
    }
}

/** zstd's dfast strategy: a table of 8-byte hashes and one of short hashes. */
internal class DoubleFastParser(data: ByteArray, params: ZstdParams, bounds: MatchBounds = MatchBounds(1 shl params.windowLog)) :
    ZstdParser(data, params, bounds) {
    private val longBits = params.hashLog
    private val shortBits = params.chainLog
    private val mls = params.minMatch.coerceIn(4, 7)
    private val hashLong = IntArray(1 shl longBits) { -1 }
    private val hashSmall = IntArray(1 shl shortBits) { -1 }

    private fun hl(p: Int) = hashAt(data, p, longBits, 8)
    private fun hs(p: Int) = hashAt(data, p, shortBits, mls)

    override fun move(data: ByteArray, by: Int) {
        super.move(data, by)
        hashLong.movePositions(by)
        hashSmall.movePositions(by)
    }

    /** ZSTD_fillDoubleHashTableForCCtx with ZSTD_dtlm_fast: every third position from [nextToUpdate], in both tables. */
    override fun fillFastTables(end: Int) {
        val iend = end - 8
        var ip = nextToUpdate
        while (ip + 2 <= iend) { hashSmall[hs(ip)] = ip; hashLong[hl(ip)] = ip; ip += 3 }
    }

    /** ZSTD_fillDoubleHashTable with ZSTD_dtlm_full: every third position, and the two after it in empty long-hash cells. */
    override fun loadDictionary(start: Int, end: Int) {
        val iend = end - 8
        var ip = start
        while (ip + 2 <= iend) {
            for (i in 0 until 3) {
                val curr = ip + i
                if (curr + 8 > data.size) break
                if (i == 0) hashSmall[hs(curr)] = curr
                val h = hl(curr)
                if (i == 0 || hashLong[h] == -1) hashLong[h] = curr
            }
            ip += 3
        }
        nextToUpdate = end
    }

    override fun parse(store: SequenceStore, start: Int, end: Int) {
        val ilimit = end - 8
        var anchor = start
        var ip = start + if (start == 0) 1 else 0
        var offset1 = validRep(store.reps[0], ip)
        var offset2 = validRep(store.reps[1], ip)
        val stepIncrement = 1 shl SEARCH_STRENGTH
        outer@ while (true) {
            var step = 1
            var nextStep = ip + stepIncrement
            var ip1 = ip + step
            if (ip1 > ilimit) break
            var hl0 = hl(ip)
            var idxl0 = hashLong[hl0]
            var hl1 = 0
            var idxl1 = -1
            var curr: Int
            var length: Int
            var offset = 0
            var repeat = false
            while (true) {
                val hs0 = hs(ip)
                val idxs0 = hashSmall[hs0]
                curr = ip
                hashLong[hl0] = curr; hashSmall[hs0] = curr
                if (offset1 > 0 && read32(data, ip + 1 - offset1) == read32(data, ip + 1)) {
                    length = matchCount(data, ip + 1 + 4, ip + 1 + 4 - offset1, end) + 4
                    ip++
                    repeat = true
                    break
                }
                hl1 = hl(ip1)
                val low = windowLow(ip)
                if (idxl0 >= low && read64(data, idxl0) == read64(data, ip)) {
                    var m = idxl0
                    length = matchCount(data, ip + 8, m + 8, end) + 8
                    offset = ip - m
                    while (ip > anchor && m > 0 && data[ip - 1] == data[m - 1]) { ip--; m--; length++ }
                    break
                }
                idxl1 = hashLong[hl1]
                if (idxs0 >= low && read32(data, idxs0) == read32(data, ip)) {
                    if (idxl1 >= windowLow(ip1) && read64(data, idxl1) == read64(data, ip1)) {
                        ip = ip1
                        var m = idxl1
                        length = matchCount(data, ip + 8, m + 8, end) + 8
                        offset = ip - m
                        while (ip > anchor && m > 0 && data[ip - 1] == data[m - 1]) { ip--; m--; length++ }
                    } else {
                        var m = idxs0
                        length = matchCount(data, ip + 4, m + 4, end) + 4
                        offset = ip - m
                        while (ip > anchor && m > 0 && data[ip - 1] == data[m - 1]) { ip--; m--; length++ }
                    }
                    break
                }
                if (ip1 >= nextStep) { step++; nextStep += stepIncrement }
                ip = ip1
                ip1 += step
                hl0 = hl1
                idxl0 = idxl1
                if (ip1 > ilimit) break@outer
            }
            if (repeat) {
                store.add(data, anchor, ip - anchor, offset1, length)
            } else {
                offset2 = offset1
                offset1 = offset
                if (step < 4) hashLong[hl1] = ip1
                store.add(data, anchor, ip - anchor, offset, length)
            }
            ip += length
            anchor = ip
            if (ip <= ilimit) {
                val insert = curr + 2
                hashLong[hl(insert)] = insert
                hashLong[hl(ip - 2)] = ip - 2
                hashSmall[hs(insert)] = insert
                hashSmall[hs(ip - 1)] = ip - 1
                while (ip <= ilimit && offset2 > 0 && read32(data, ip) == read32(data, ip - offset2)) {
                    val r = matchCount(data, ip + 4, ip + 4 - offset2, end) + 4
                    val t = offset2; offset2 = offset1; offset1 = t
                    hashSmall[hs(ip)] = ip
                    hashLong[hl(ip)] = ip
                    store.add(data, anchor, 0, offset1, r)
                    ip += r
                    anchor = ip
                }
            }
        }
        store.addLast(data, anchor, end)
    }
}

/** A match search: [find] returns the length of the best match at a position, its offset in [offset]. */
internal interface MatchSearch {
    var offset: Int
    var nextToUpdate: Int
    fun find(ip: Int, end: Int): Int

    /** Index the positions from [nextToUpdate] to [target], comparing no further than [end]. */
    fun load(target: Int, end: Int)

    /** See [ZstdParser.move]. */
    fun move(data: ByteArray, by: Int)
}

/** zstd's hash chain: up to 2^searchLog candidates of the same hash, newest first. */
internal class HashChain(
    private var data: ByteArray, params: ZstdParams, private val bounds: MatchBounds = MatchBounds(1 shl params.windowLog),
) : MatchSearch {
    private val hashLog = params.hashLog
    private val mls = params.minMatch.coerceIn(4, 6)
    private val head = IntArray(1 shl hashLog) { -1 }
    private val chain = IntArray(1 shl params.chainLog)
    private val chainMask = chain.size - 1
    private val attempts = 1 shl params.searchLog
    override var nextToUpdate = 0
    override var offset = 0

    override fun move(data: ByteArray, by: Int) {
        this.data = data
        nextToUpdate = maxOf(0, nextToUpdate - by)
        head.movePositions(by)
        chain.movePositions(by)
    }

    override fun load(target: Int, end: Int) {
        while (nextToUpdate < target) {
            val h = hashAt(data, nextToUpdate, hashLog, mls)
            chain[nextToUpdate and chainMask] = head[h]
            head[h] = nextToUpdate
            nextToUpdate++
        }
    }

    override fun find(ip: Int, end: Int): Int {
        load(ip, end)
        val low = bounds.low(ip)
        val minChain = if (ip > chain.size) ip - chain.size else 0
        var candidate = head[hashAt(data, ip, hashLog, mls)]
        var best = 3
        var n = attempts
        while (candidate >= low && n-- > 0) {
            if (read32(data, candidate + best - 3) == read32(data, ip + best - 3)) {
                val length = matchCount(data, ip, candidate, end)
                if (length > best) {
                    best = length
                    offset = ip - candidate
                    if (ip + length == end) break
                }
            }
            if (candidate <= minChain) break
            candidate = chain[candidate and chainMask]
        }
        return best
    }
}

/**
 * A binary tree of earlier positions, sorted by the bytes that follow them, after zstd's bt
 * match finders: [best] for btlazy2, [allMatches] for the optimal parser.
 */
internal class BinaryTree(
    private var data: ByteArray, private val params: ZstdParams, private val bounds: MatchBounds = MatchBounds(1 shl params.windowLog),
) : MatchSearch {
    private val hashLog = params.hashLog
    private val mls = params.minMatch.coerceIn(4, 6)
    private val head = IntArray(1 shl hashLog) { -1 }
    private val btMask = (1 shl (params.chainLog - 1)) - 1
    private val tree = IntArray(2 * (btMask + 1))
    private val compares = 1 shl params.searchLog
    override var nextToUpdate = 0
    override var offset = 0

    // 3-byte matches, for a minimum match of 3.
    private val hash3Log = if (params.minMatch == 3) minOf(17, params.windowLog) else 0
    private val head3 = if (hash3Log > 0) IntArray(1 shl hash3Log) { -1 } else IntArray(0)
    private var nextToUpdate3 = 0

    private fun less(a: Int, b: Int) = (data[a].toInt() and 0xFF) < (data[b].toInt() and 0xFF)

    /** Insert [ip], comparing up to [end]; returns how many positions to step past. */
    private fun insert(ip: Int, end: Int): Int {
        val h = hashAt(data, ip, hashLog, mls)
        var candidate = head[h]
        head[h] = ip
        var matchEnd = ip + 9
        var bestLength = 8
        var smallerLength = 0
        var largerLength = 0
        var smallerSlot = 2 * (ip and btMask)
        var largerSlot = smallerSlot + 1
        val low = bounds.low(ip)
        val btLow = if (btMask >= ip) 0 else ip - btMask
        var n = compares
        while (n-- > 0 && candidate >= low) {
            val next = 2 * (candidate and btMask)
            var length = minOf(smallerLength, largerLength)
            length += matchCount(data, ip + length, candidate + length, end)
            if (length > bestLength) {
                bestLength = length
                if (length > matchEnd - candidate) matchEnd = candidate + length
            }
            if (ip + length == end) break
            if (less(candidate + length, ip + length)) {
                tree[smallerSlot] = candidate
                smallerLength = length
                if (candidate <= btLow) { smallerSlot = -1; break }
                smallerSlot = next + 1
                candidate = tree[next + 1]
            } else {
                tree[largerSlot] = candidate
                largerLength = length
                if (candidate <= btLow) { largerSlot = -1; break }
                largerSlot = next
                candidate = tree[next]
            }
        }
        if (smallerSlot >= 0) tree[smallerSlot] = -1
        if (largerSlot >= 0) tree[largerSlot] = -1
        val positions = if (bestLength > 384) minOf(192, bestLength - 384) else 0
        return maxOf(positions, matchEnd - (ip + 8))
    }

    override fun load(target: Int, end: Int) = update(target, end)

    override fun move(data: ByteArray, by: Int) {
        this.data = data
        nextToUpdate = maxOf(0, nextToUpdate - by)
        nextToUpdate3 = maxOf(0, nextToUpdate3 - by)
        head.movePositions(by)
        tree.movePositions(by)
        head3.movePositions(by)
    }

    fun update(target: Int, end: Int) {
        var idx = nextToUpdate
        while (idx < target) idx += insert(idx, end)
        nextToUpdate = target
    }

    /** btlazy2's search: the longest match at [ip], preferring near ones unless longer by enough. */
    override fun find(ip: Int, end: Int): Int {
        if (ip < nextToUpdate) return 0
        update(ip, end)
        val h = hashAt(data, ip, hashLog, mls)
        var candidate = head[h]
        head[h] = ip
        var matchEnd = ip + 9
        var bestLength = 0
        var bestValue = 999_999_999
        var smallerLength = 0
        var largerLength = 0
        var smallerSlot = 2 * (ip and btMask)
        var largerSlot = smallerSlot + 1
        val low = bounds.low(ip)
        val btLow = if (btMask >= ip) 0 else ip - btMask
        var n = compares
        while (n-- > 0 && candidate >= low) {
            val next = 2 * (candidate and btMask)
            var length = minOf(smallerLength, largerLength)
            length += matchCount(data, ip + length, candidate + length, end)
            if (length > bestLength) {
                if (length > matchEnd - candidate) matchEnd = candidate + length
                if (4 * (length - bestLength) > highBit(ip - candidate + 1) - highBit(bestValue)) {
                    bestLength = length
                    bestValue = ip - candidate + 3
                }
                if (ip + length == end) break
            }
            if (less(candidate + length, ip + length)) {
                tree[smallerSlot] = candidate
                smallerLength = length
                if (candidate <= btLow) { smallerSlot = -1; break }
                smallerSlot = next + 1
                candidate = tree[next + 1]
            } else {
                tree[largerSlot] = candidate
                largerLength = length
                if (candidate <= btLow) { largerSlot = -1; break }
                largerSlot = next
                candidate = tree[next]
            }
        }
        if (smallerSlot >= 0) tree[smallerSlot] = -1
        if (largerSlot >= 0) tree[largerSlot] = -1
        nextToUpdate = matchEnd - 8
        if (bestLength >= 4) offset = bestValue - 3
        return bestLength
    }


    /**
     * Every match at [ip] longer than those before it, into [lengths] and [values] (offset
     * values: repeat offsets 1 to 3 or offset + 3), shortest first; returns how many.
     */
    fun allMatches(ip: Int, end: Int, reps: IntArray, ll0: Boolean, lengthToBeat: Int, lengths: IntArray, values: IntArray): Int {
        if (ip < nextToUpdate) return 0
        update(ip, end)
        val minMatch = if (params.minMatch == 3) 3 else 4
        val sufficient = minOf(params.targetLength, OPT_NUM - 1)
        val low = bounds.low(ip)
        var bestLength = lengthToBeat - 1
        var count = 0
        val first = if (ll0) 1 else 0
        for (repCode in first until first + 3) {
            val repOffset = if (repCode == 3) reps[0] - 1 else reps[repCode]
            var repLength = 0
            if (repOffset > 0 && ip - repOffset >= low && matchMin(ip, ip - repOffset, minMatch)) {
                repLength = matchCount(data, ip + minMatch, ip + minMatch - repOffset, end) + minMatch
            }
            if (repLength > bestLength) {
                bestLength = repLength
                lengths[count] = repLength; values[count] = repCode - first + 1; count++
                if (repLength > sufficient || ip + repLength == end) return count
            }
        }
        if (hash3Log > 0 && bestLength < 3) {
            while (nextToUpdate3 < ip) { head3[hashAt(data, nextToUpdate3, hash3Log, 3)] = nextToUpdate3; nextToUpdate3++ }
            val m3 = head3[hashAt(data, ip, hash3Log, 3)]
            if (m3 >= low && ip - m3 < (1 shl 18)) {
                val length = matchCount(data, ip, m3, end)
                if (length >= 3) {
                    bestLength = length
                    lengths[0] = length; values[0] = ip - m3 + 3; count = 1
                    if (length > sufficient || ip + length == end) { nextToUpdate = ip + 1; return 1 }
                }
            }
        }
        val h = hashAt(data, ip, hashLog, mls)
        var candidate = head[h]
        head[h] = ip
        var matchEnd = ip + 9
        var smallerLength = 0
        var largerLength = 0
        var smallerSlot = 2 * (ip and btMask)
        var largerSlot = smallerSlot + 1
        val btLow = if (btMask >= ip) 0 else ip - btMask
        var n = compares
        while (n-- > 0 && candidate >= low) {
            val next = 2 * (candidate and btMask)
            var length = minOf(smallerLength, largerLength)
            length += matchCount(data, ip + length, candidate + length, end)
            if (length > bestLength) {
                if (length > matchEnd - candidate) matchEnd = candidate + length
                bestLength = length
                lengths[count] = length; values[count] = ip - candidate + 3; count++
                if (length > OPT_NUM || ip + length == end) break
            }
            if (less(candidate + length, ip + length)) {
                tree[smallerSlot] = candidate
                smallerLength = length
                if (candidate <= btLow) { smallerSlot = -1; break }
                smallerSlot = next + 1
                candidate = tree[next + 1]
            } else {
                tree[largerSlot] = candidate
                largerLength = length
                if (candidate <= btLow) { largerSlot = -1; break }
                largerSlot = next
                candidate = tree[next]
            }
        }
        if (smallerSlot >= 0) tree[smallerSlot] = -1
        if (largerSlot >= 0) tree[largerSlot] = -1
        nextToUpdate = matchEnd - 8
        return count
    }

    private fun matchMin(a: Int, b: Int, minMatch: Int): Boolean =
        if (minMatch == 3) (read32(data, a) and 0xFFFFFF) == (read32(data, b) and 0xFFFFFF) else read32(data, a) == read32(data, b)
}

/** zstd's greedy, lazy, lazy2 and btlazy2: the best match, or a better one 1 or 2 bytes later. */
internal class LazyParser(
    data: ByteArray, params: ZstdParams, private val search: MatchSearch, private val depth: Int,
    bounds: MatchBounds = MatchBounds(1 shl params.windowLog),
) : ZstdParser(data, params, bounds) {
    override var nextToUpdate: Int
        get() = search.nextToUpdate
        set(value) { search.nextToUpdate = value }

    override fun move(data: ByteArray, by: Int) {
        this.data = data
        search.move(data, by)
    }

    // ZSTD_insertAndFindFirstIndex and ZSTD_updateTree: every position but the last 8.
    override fun loadDictionary(start: Int, end: Int) {
        search.nextToUpdate = start
        if (end - start > 8) search.load(end - 8, end)
        search.nextToUpdate = end
    }

    override fun parse(store: SequenceStore, start: Int, end: Int) {
        val ilimit = end - 8
        var anchor = start
        var ip = start + if (start == 0) 1 else 0
        var offset1 = validRep(store.reps[0], ip)
        var offset2 = validRep(store.reps[1], ip)
        while (ip < ilimit) {
            var matchLength = 0
            var value = 1 // 1: the repeat offset; otherwise offset + 3
            var begin = ip + 1
            if (offset1 > 0 && read32(data, ip + 1) == read32(data, ip + 1 - offset1)) {
                matchLength = matchCount(data, ip + 1 + 4, ip + 1 + 4 - offset1, end) + 4
            }
            if (!(depth == 0 && matchLength > 0)) {
                val found = search.find(ip, end)
                if (found > matchLength) { matchLength = found; begin = ip; value = search.offset + 3 }
                if (matchLength < 4) {
                    ip += ((ip - anchor) shr SEARCH_STRENGTH) + 1
                    continue
                }
                if (depth >= 1) {
                    while (ip < ilimit) {
                        ip++
                        if (offset1 > 0 && read32(data, ip) == read32(data, ip - offset1)) {
                            val rep = matchCount(data, ip + 4, ip + 4 - offset1, end) + 4
                            if (rep >= 4 && rep * 3 > matchLength * 3 - highBit(value) + 1) { matchLength = rep; value = 1; begin = ip }
                        }
                        val found2 = search.find(ip, end)
                        if (found2 >= 4 && found2 * 4 - highBit(search.offset + 3) > matchLength * 4 - highBit(value) + 4) {
                            matchLength = found2; value = search.offset + 3; begin = ip
                            continue
                        }
                        if (depth == 2 && ip < ilimit) {
                            ip++
                            if (offset1 > 0 && read32(data, ip) == read32(data, ip - offset1)) {
                                val rep = matchCount(data, ip + 4, ip + 4 - offset1, end) + 4
                                if (rep >= 4 && rep * 4 > matchLength * 4 - highBit(value) + 1) { matchLength = rep; value = 1; begin = ip }
                            }
                            val found3 = search.find(ip, end)
                            if (found3 >= 4 && found3 * 4 - highBit(search.offset + 3) > matchLength * 4 - highBit(value) + 7) {
                                matchLength = found3; value = search.offset + 3; begin = ip
                                continue
                            }
                        }
                        break
                    }
                }
                if (value > 3) {
                    val offset = value - 3
                    while (begin > anchor && begin - offset > 0 && data[begin - 1] == data[begin - offset - 1]) { begin--; matchLength++ }
                    offset2 = offset1
                    offset1 = offset
                }
            }
            val offset = if (value > 3) value - 3 else offset1
            store.add(data, anchor, begin - anchor, offset, matchLength)
            ip = begin + matchLength
            anchor = ip
            while (ip <= ilimit && offset2 > 0 && read32(data, ip) == read32(data, ip - offset2)) {
                val r = matchCount(data, ip + 4, ip + 4 - offset2, end) + 4
                val t = offset2; offset2 = offset1; offset1 = t
                store.add(data, anchor, 0, offset1, r)
                ip += r
                anchor = ip
            }
        }
        store.addLast(data, anchor, end)
    }
}
