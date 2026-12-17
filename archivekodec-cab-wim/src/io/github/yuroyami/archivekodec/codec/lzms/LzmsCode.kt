/*
 * The code-length construction in [LzmsCode.lengthsFromFrequencies] is ported from
 * make_canonical_huffman_code() in wimlib 1.14.4's src/compress_common.c, which carries this
 * notice:
 *
 * Copyright 2022 Eric Biggers
 *
 * Permission is hereby granted, free of charge, to any person
 * obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following
 * conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
 * HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
 * WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
 * FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR
 * OTHER DEALINGS IN THE SOFTWARE.
 */
package io.github.yuroyami.archivekodec.codec.lzms

/**
 * One of LZMS's five adaptive Huffman codes. Every symbol starts at frequency 1; each decoded
 * symbol counts, and every [rebuildEvery] symbols the code is rebuilt from the counts, which
 * are then halved (plus one). LZMS requires the exact code the classic priority-queue
 * construction gives when ties go to leaves, in canonical form, so the lengths come from
 * wimlib's MIT-licensed construction; the decode tables are this file's own.
 */
internal class LzmsCode(private val symbols: Int, private val rebuildEvery: Int) {
    private val frequencies = IntArray(symbols)
    private val lengths = IntArray(maxOf(symbols, 2))
    private var untilRebuild = 0

    /** Codes of at most [TABLE_BITS] bits: `symbol shl 4 or length`, or -1 for a longer code. */
    private val table = IntArray(1 shl TABLE_BITS)
    private val countOfLength = IntArray(MAX_LENGTH + 1)
    private val firstCode = IntArray(MAX_LENGTH + 1)
    private val firstIndex = IntArray(MAX_LENGTH + 1)
    private val sorted = IntArray(maxOf(symbols, 1))
    private val work = IntArray(maxOf(symbols, 1))

    fun reset() {
        frequencies.fill(1)
        build()
    }

    /** Decode a symbol from [bits], count it, and rebuild the code when its turn comes. */
    fun decode(bits: LzmsBackwardBits): Int {
        bits.ensure(MAX_LENGTH)
        val entry = table[bits.peek(TABLE_BITS)]
        val symbol: Int
        if (entry >= 0) {
            bits.skip(entry and 15)
            symbol = entry ushr 4
        } else {
            symbol = decodeLong(bits)
        }
        frequencies[symbol]++
        if (--untilRebuild == 0) {
            build()
            for (i in 0 until symbols) frequencies[i] = (frequencies[i] ushr 1) + 1
        }
        return symbol
    }

    private fun decodeLong(bits: LzmsBackwardBits): Int {
        for (length in TABLE_BITS + 1..MAX_LENGTH) {
            val index = bits.peek(length) - firstCode[length]
            if (index in 0 until countOfLength[length]) {
                bits.skip(length)
                return sorted[firstIndex[length] + index]
            }
        }
        throw LzmsException("invalid Huffman code")
    }

    private fun build() {
        untilRebuild = rebuildEvery
        lengths.fill(0)
        when (symbols) {
            0 -> {}
            1 -> lengths[0] = 1 // the code is incomplete: codeword 1 decodes to nothing
            else -> lengthsFromFrequencies()
        }
        countOfLength.fill(0)
        for (s in 0 until symbols) countOfLength[lengths[s]]++
        countOfLength[0] = 0
        var code = 0
        var index = 0
        for (length in 1..MAX_LENGTH) {
            code = (code + countOfLength[length - 1]) shl 1
            firstCode[length] = code
            firstIndex[length] = index
            index += countOfLength[length]
        }
        val next = firstIndex.copyOf()
        for (s in 0 until symbols) if (lengths[s] != 0) sorted[next[lengths[s]]++] = s
        table.fill(-1)
        val nextCode = firstCode.copyOf()
        for (s in 0 until symbols) {
            val length = lengths[s]
            if (length == 0 || length > TABLE_BITS) continue
            val codeword = nextCode[length]++
            val start = codeword shl (TABLE_BITS - length)
            table.fill((s shl 4) or length, start, start + (1 shl (TABLE_BITS - length)))
        }
    }

    /**
     * Canonical code lengths from [frequencies] (all nonzero, at least two symbols), as wimlib's
     * make_canonical_huffman_code() computes them: symbols sorted by frequency then value, the
     * tree built with two queues preferring leaves on ties, and depths limited to [MAX_LENGTH].
     */
    private fun lengthsFromFrequencies() {
        val a = work
        val n = symbols
        for (s in 0 until n) a[s] = (frequencies[s] shl SYMBOL_BITS) or s
        a.sort(0, n)
        // build_tree(): parents of the non-leaf nodes, written over the sorted leaves.
        val last = n - 1
        var i = 0
        var b = 0
        var e = 0
        do {
            val newFrequency: Int
            if (i + 1 <= last && (b == e || (a[i + 1] and FREQ_MASK) <= (a[b] and FREQ_MASK))) {
                newFrequency = (a[i] and FREQ_MASK) + (a[i + 1] and FREQ_MASK)
                i += 2
            } else if (b + 2 <= e && (i > last || (a[b + 1] and FREQ_MASK) < (a[i] and FREQ_MASK))) {
                newFrequency = (a[b] and FREQ_MASK) + (a[b + 1] and FREQ_MASK)
                a[b] = (e shl SYMBOL_BITS) or (a[b] and SYMBOL_MASK)
                a[b + 1] = (e shl SYMBOL_BITS) or (a[b + 1] and SYMBOL_MASK)
                b += 2
            } else {
                newFrequency = (a[i] and FREQ_MASK) + (a[b] and FREQ_MASK)
                a[b] = (e shl SYMBOL_BITS) or (a[b] and SYMBOL_MASK)
                i++
                b++
            }
            a[e] = newFrequency or (a[e] and SYMBOL_MASK)
        } while (++e < last)
        // compute_length_counts()
        val counts = IntArray(MAX_LENGTH + 1)
        counts[1] = 2
        val root = n - 2
        a[root] = a[root] and SYMBOL_MASK
        for (node in root - 1 downTo 0) {
            val parent = a[node] ushr SYMBOL_BITS
            val depth = (a[parent] ushr SYMBOL_BITS) + 1
            a[node] = (a[node] and SYMBOL_MASK) or (depth shl SYMBOL_BITS)
            var length = depth
            if (length >= MAX_LENGTH) {
                length = MAX_LENGTH
                do length-- while (counts[length] == 0)
            }
            counts[length]--
            counts[length + 1] += 2
        }
        // gen_codewords(): longest lengths to the least frequent symbols.
        var at = 0
        for (length in MAX_LENGTH downTo 1) {
            repeat(counts[length]) { lengths[a[at++] and SYMBOL_MASK] = length }
        }
    }

    companion object {
        const val MAX_LENGTH = 15
        private const val TABLE_BITS = 10
        private const val SYMBOL_BITS = 10
        private const val SYMBOL_MASK = (1 shl SYMBOL_BITS) - 1
        private const val FREQ_MASK = SYMBOL_MASK.inv()
    }
}
