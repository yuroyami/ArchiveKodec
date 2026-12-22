/*
 * Ported from zstd 1.5.5 (lib/compress: zstd_opt.c).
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

internal const val OPT_NUM = 1 shl 12
private const val MAX_PRICE = 1 shl 30
private val BASE_LL_FREQS = intArrayOf(4, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1)
private val BASE_OF_FREQS = intArrayOf(6, 2, 1, 1, 2, 3, 4, 4, 4, 3, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1)

/**
 * zstd's optimal parser (btopt, btultra, btultra2): every match the binary tree finds is priced
 * with statistics of the sequences chosen so far, and the cheapest path through up to 4096
 * bytes is taken. [ultra] prices with fractional bits and never cuts the search short;
 * [ultra2] also parses the first block once to learn its statistics before parsing it again.
 */
internal class OptimalParser(
    data: ByteArray, params: ZstdParams, private val ultra: Boolean, private val ultra2: Boolean,
    bounds: MatchBounds = MatchBounds(1 shl params.windowLog),
) : ZstdParser(data, params, bounds) {
    private var tree = BinaryTree(data, params, bounds)
    private val minMatch = if (params.minMatch == 3) 3 else 4
    private val sufficient = minOf(params.targetLength, OPT_NUM - 1)

    private val litFreq = IntArray(256)
    private val llFreq = IntArray(36)
    private val mlFreq = IntArray(53)
    private val ofFreq = IntArray(32)
    private var litSum = 0
    private var llSum = 0
    private var mlSum = 0
    private var ofSum = 0
    private var litBase = 0
    private var llBase = 0
    private var mlBase = 0
    private var ofBase = 0
    private var started = false

    private val size = OPT_NUM + 8
    private val price = IntArray(size)
    private val mlen = IntArray(size)
    private val off = IntArray(size)
    private val litlen = IntArray(size)
    private val rep = IntArray(3 * size)
    private val matchLengths = IntArray(OPT_NUM + 8)
    private val matchValues = IntArray(OPT_NUM + 8)
    private val repScratch = IntArray(3)

    /** The dictionary's tables, which price the first block when its Huffman code covers every byte. */
    var dictionaryTables: DictionaryTables? = null

    /** The block's long-distance matches, offered as candidates (ms->ldmSeqStore), or null. */
    var ldm: RawSeqStore? = null
    private val optLdm = OptLdm()

    override var nextToUpdate: Int
        get() = tree.nextToUpdate
        set(value) { tree.nextToUpdate = value }

    override fun move(data: ByteArray, by: Int) {
        this.data = data
        tree.move(data, by)
    }

    override fun loadDictionary(start: Int, end: Int) {
        tree.nextToUpdate = start
        if (end - start > 8) tree.update(end - 8, end)
        tree.nextToUpdate = end
    }

    private fun weight(stat: Int): Int {
        val s = stat + 1
        val hb = highBit(s)
        return if (ultra) (hb shl 8) + ((s shl 8) ushr hb) else hb shl 8
    }

    private fun downscale(table: IntArray, shift: Int, base1: Boolean): Int {
        var sum = 0
        for (i in table.indices) {
            table[i] = (if (base1 || table[i] > 0) 1 else 0) + (table[i] ushr shift)
            sum += table[i]
        }
        return sum
    }

    private fun scale(table: IntArray, logTarget: Int): Int {
        val sum = table.sum()
        val factor = sum ushr logTarget
        return if (factor <= 1) sum else downscale(table, highBit(factor), true)
    }

    private fun rescale(start: Int, end: Int) {
        val tables = dictionaryTables
        if (!started && tables != null && tables.huffman.codeLengths.all { it > 0 }) {
            // ZSTD_rescaleFreqs with a dictionary's tables: each symbol as frequent as its code is short.
            started = true
            for (s in 0 until 256) litFreq[s] = 1 shl (11 - tables.huffman.codeLengths[s])
            litSum = litFreq.sum()
            fun fromTable(freq: IntArray, counts: FseCounts): Int {
                for (s in freq.indices) {
                    val n = if (s < counts.counts.size) counts.counts[s] else 0
                    val bits = when (n) {
                        0 -> counts.accuracyLog + 1
                        -1, 1 -> counts.accuracyLog
                        else -> counts.accuracyLog - highBit(n - 1)
                    }
                    freq[s] = if (bits < 10) 1 shl (10 - bits) else 1
                }
                return freq.sum()
            }
            llSum = fromTable(llFreq, tables.ll)
            mlSum = fromTable(mlFreq, tables.ml)
            ofSum = fromTable(ofFreq, tables.of)
        } else if (!started) {
            started = true
            litFreq.fill(0)
            for (i in start until end) litFreq[data[i].toInt() and 0xFF]++
            litSum = downscale(litFreq, 8, false)
            BASE_LL_FREQS.copyInto(llFreq); llSum = llFreq.sum()
            mlFreq.fill(1); mlSum = mlFreq.size
            BASE_OF_FREQS.copyInto(ofFreq); ofSum = ofFreq.sum()
        } else {
            litSum = scale(litFreq, 12)
            llSum = scale(llFreq, 11)
            mlSum = scale(mlFreq, 11)
            ofSum = scale(ofFreq, 11)
        }
        setBasePrices()
    }

    private fun setBasePrices() {
        litBase = weight(litSum); llBase = weight(llSum); mlBase = weight(mlSum); ofBase = weight(ofSum)
    }

    private fun literalPrice(at: Int): Int {
        var p = weight(litFreq[data[at].toInt() and 0xFF])
        val max = litBase - 256
        if (p > max) p = max
        return litBase - p
    }

    private fun llPrice(length: Int): Int {
        if (length == MAX_BLOCK_SIZE) return 256 + llPrice(MAX_BLOCK_SIZE - 1)
        val code = llCode(length)
        return (LL_BITS[code] shl 8) + llBase - weight(llFreq[code])
    }

    private fun matchPrice(value: Int, length: Int): Int {
        val offCode = highBit(value)
        var p = (offCode shl 8) + ofBase - weight(ofFreq[offCode])
        if (!ultra && offCode >= 20) p += (offCode - 19) * 2 * 256
        val code = mlCode(length)
        p += (ML_BITS[code] shl 8) + mlBase - weight(mlFreq[code])
        return p + 256 / 5
    }

    private fun updateStats(literalLength: Int, anchor: Int, value: Int, length: Int) {
        for (i in anchor until anchor + literalLength) litFreq[data[i].toInt() and 0xFF] += 2
        litSum += literalLength * 2
        llFreq[llCode(literalLength)]++; llSum++
        ofFreq[highBit(value)]++; ofSum++
        mlFreq[mlCode(length)]++; mlSum++
    }

    override fun parse(store: SequenceStore, start: Int, end: Int) {
        if (ultra2 && !started && start == 0 && end - start > 8) {
            // Learn the first block's statistics, then forget its matches and parse it again.
            val scratch = SequenceStore(end - start)
            store.reps.copyInto(scratch.reps)
            parseBlock(scratch, start, end)
            tree = BinaryTree(data, params, bounds)
        }
        parseBlock(store, start, end)
    }

    private fun setRep(at: Int, from: IntArray) { from.copyInto(rep, 3 * at, 0, 3) }

    private fun parseBlock(store: SequenceStore, start: Int, end: Int) {
        optLdm.start(ldm, end - start)
        rescale(start, end)
        val ilimit = end - 8
        var anchor = start
        var ip = start + if (start == 0) 1 else 0
        val reps = store.reps
        val ml = matchLengths
        val mv = matchValues
        while (ip < ilimit) {
            var cur: Int
            var lastPos: Int
            var lastLitlen: Int
            var lastMlen: Int
            var lastOff: Int
            val literals = ip - anchor
            val count = optLdm.process(ml, mv, tree.allMatches(ip, end, reps, literals == 0, minMatch, ml, mv), ip - start, end - ip)
            if (count == 0) { ip++; continue }
            setRep(0, reps)
            mlen[0] = 0; off[0] = 0; litlen[0] = literals
            price[0] = llPrice(literals)
            if (ml[count - 1] > sufficient) {
                lastLitlen = literals; lastMlen = ml[count - 1]; lastOff = mv[count - 1]
                cur = 0
                lastPos = lastLitlen + lastMlen
            } else {
                val literalsPrice = price[0] + llPrice(0)
                for (pos in 1 until minMatch) price[pos] = MAX_PRICE
                var pos = minMatch
                for (m in 0 until count) {
                    val value = mv[m]
                    while (pos <= ml[m]) {
                        price[pos] = literalsPrice + matchPrice(value, pos)
                        mlen[pos] = pos; off[pos] = value; litlen[pos] = literals
                        pos++
                    }
                }
                lastPos = pos - 1
                cur = 1
                var shortcut = false
                lastLitlen = 0; lastMlen = 0; lastOff = 0
                while (cur <= lastPos) {
                    val inr = ip + cur
                    val ll = if (mlen[cur - 1] == 0) litlen[cur - 1] + 1 else 1
                    val p = price[cur - 1] + literalPrice(inr - 1) + llPrice(ll) - llPrice(ll - 1)
                    if (p <= price[cur]) { mlen[cur] = 0; off[cur] = 0; litlen[cur] = ll; price[cur] = p }
                    if (mlen[cur] != 0) {
                        val prev = cur - mlen[cur]
                        rep.copyInto(repScratch, 0, 3 * prev, 3 * prev + 3)
                        updateReps(repScratch, off[cur], litlen[cur] == 0)
                        setRep(cur, repScratch)
                    } else rep.copyInto(rep, 3 * cur, 3 * (cur - 1), 3 * cur)
                    if (inr > ilimit) { cur++; continue }
                    if (cur == lastPos) break
                    if (!ultra && price[cur + 1] <= price[cur] + 128) { cur++; continue }
                    val ll0 = mlen[cur] != 0
                    val curLitlen = if (mlen[cur] == 0) litlen[cur] else 0
                    val basePrice = price[cur] + llPrice(0)
                    rep.copyInto(repScratch, 0, 3 * cur, 3 * cur + 3)
                    val n = optLdm.process(ml, mv, tree.allMatches(inr, end, repScratch, ll0, minMatch, ml, mv), inr - start, end - inr)
                    if (n == 0) { cur++; continue }
                    val maxML = ml[n - 1]
                    if (maxML > sufficient || cur + maxML >= OPT_NUM) {
                        lastMlen = maxML; lastOff = mv[n - 1]; lastLitlen = curLitlen
                        cur -= if (mlen[cur] == 0) litlen[cur] else 0
                        lastPos = cur + lastLitlen + lastMlen
                        if (cur < 0) cur = 0
                        shortcut = true
                        break
                    }
                    for (m in 0 until n) {
                        val value = mv[m]
                        val startML = if (m > 0) ml[m - 1] + 1 else minMatch
                        for (length in ml[m] downTo startML) {
                            val at = cur + length
                            val p2 = basePrice + matchPrice(value, length)
                            if (at > lastPos || p2 < price[at]) {
                                while (lastPos < at) { price[lastPos + 1] = MAX_PRICE; lastPos++ }
                                mlen[at] = length; off[at] = value; litlen[at] = curLitlen; price[at] = p2
                            } else if (!ultra) break
                        }
                    }
                    cur++
                }
                if (!shortcut) {
                    lastLitlen = litlen[lastPos]; lastMlen = mlen[lastPos]; lastOff = off[lastPos]
                    val total = lastLitlen + lastMlen
                    cur = if (lastPos > total) lastPos - total else 0
                }
            }
            // Walk back from the last sequence and store the path.
            val storeEnd = cur + 1
            var storeStart = storeEnd
            var seqPos = cur
            litlen[storeEnd] = lastLitlen; mlen[storeEnd] = lastMlen; off[storeEnd] = lastOff
            while (seqPos > 0) {
                val back = litlen[seqPos] + mlen[seqPos]
                storeStart--
                litlen[storeStart] = litlen[seqPos]; mlen[storeStart] = mlen[seqPos]; off[storeStart] = off[seqPos]
                seqPos = if (seqPos > back) seqPos - back else 0
            }
            for (s in storeStart..storeEnd) {
                val l = litlen[s]
                val m = mlen[s]
                if (m == 0) { ip = anchor + l; continue }
                updateStats(l, anchor, off[s], m)
                store.addValue(data, anchor, l, off[s], m)
                anchor += l + m
                ip = anchor
            }
            setBasePrices()
        }
        store.addLast(data, anchor, end)
    }
}
