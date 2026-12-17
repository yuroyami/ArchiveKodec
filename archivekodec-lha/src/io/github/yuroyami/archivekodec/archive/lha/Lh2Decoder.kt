/*
 * The -lh2- decoder is ported from compcol 0.8.3 (https://github.com/KarpelesLab/compcol,
 * src/lha/dynamic_huff.rs), itself written clean-room from a functional description of the format.
 *
 * MIT License
 *
 * Copyright (c) 2026 Karpeles Lab Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
 * associated documentation files (the "Software"), to deal in the Software without restriction,
 * including without limitation the rights to use, copy, modify, merge, publish, distribute,
 * sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or
 * substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
 * NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT
 * OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package io.github.yuroyami.archivekodec.archive.lha

import io.github.yuroyami.archivekodec.base.ArchiveFormatException

/**
 * `-lh2-`: LZSS over an 8 KiB window, with two adaptive Huffman trees and no tables in the stream.
 * The literal and length tree has 286 symbols: bytes, lengths 3 to 31, and an escape followed by 8
 * raw bits (length 32 + x). The position tree codes `distance - 1 shr 6`, then 6 raw bits follow;
 * it starts with one symbol and gains symbol k once more than 64 k bytes have been output.
 */
internal class Lh2 : LhaMethod {
    /**
     * An adaptive Huffman tree in an array of slots, slot 0 the root. A slot holds a leaf
     * ([LEAF] or a symbol) or the even slot e of its children (e on bit 0, e - 1 on bit 1).
     * Weights do not increase with the slot number, apart from the root.
     */
    private class Tree(symbols: Int) {
        var slots = 0
        val weight = IntArray(2 * symbols - 1)
        val content = IntArray(2 * symbols - 1)
        val parent = IntArray(2 * symbols - 1)
        val leaf = IntArray(symbols)

        fun set(slot: Int, c: Int) {
            content[slot] = c
            if (c and LEAF != 0) {
                leaf[c and LEAF.inv()] = slot
            } else {
                parent[c] = slot
                parent[c - 1] = slot
            }
        }

        fun increment(from: Int) {
            var x = from
            while (x != 0) {
                val w = weight[x]
                var y = x
                while (y > 1 && weight[y - 1] == w) y--
                if (y != x) {
                    val cx = content[x]
                    val cy = content[y]
                    set(x, cy)
                    set(y, cx)
                }
                weight[y]++
                x = parent[y]
            }
        }

        /** Rebuild with every leaf weight halved (rounding up), keeping the leaves' slot order. */
        fun rescale() {
            val leafContent = IntArray(slots)
            val leafWeight = IntArray(slots)
            var n = 0
            for (x in 0 until slots) {
                if (content[x] and LEAF != 0) {
                    leafContent[n] = content[x]
                    leafWeight[n] = (weight[x] + 1) / 2
                    n++
                }
            }
            var wc = slots
            var pc = slots - 1
            while (wc > 0) {
                while (wc > 0 && wc >= pc) {
                    if (n == 0) return
                    n--
                    wc--
                    weight[wc] = leafWeight[n]
                    set(wc, leafContent[n])
                }
                if (wc == 0) break
                val s = weight[pc - 1] + weight[pc]
                while (n > 0 && leafWeight[n - 1] <= s) {
                    n--
                    wc--
                    weight[wc] = leafWeight[n]
                    set(wc, leafContent[n])
                }
                if (wc == 0 || pc < 1) corrupt("-lh2- tree rebuild failed")
                wc--
                weight[wc] = s
                set(wc, pc)
                pc -= 2
            }
        }

        fun read(input: LhaInput): Int {
            var x = 0
            repeat(slots + 1) {
                val c = content[x]
                if (c and LEAF != 0) return c and LEAF.inv()
                x = c - input.bit()
            }
            corrupt("-lh2- code tree has a cycle")
        }
    }

    private val chars = Tree(NC).apply {
        slots = 2 * NC - 1
        for (slot in NC - 1 until slots) {
            weight[slot] = 1
            set(slot, LEAF or (slots - 1 - slot))
        }
        for (j in NC - 2 downTo 0) {
            weight[j] = weight[2 * j + 1] + weight[2 * j + 2]
            set(j, 2 * j + 2)
        }
    }

    private val positions = Tree(NP).apply {
        slots = 1
        weight[0] = 1
        set(0, LEAF)
    }
    private var positionSymbols = 1
    private var positionUpdates = 0

    private fun readChar(input: LhaInput): Int {
        val sym = chars.read(input)
        if (chars.weight[0] == MAX_FREQ) chars.rescale()
        chars.weight[0]++
        chars.increment(chars.leaf[sym])
        return sym
    }

    private fun updatePosition(sym: Int) {
        val t = positions
        if (positionUpdates == MAX_FREQ) {
            t.rescale()
            positionUpdates = t.weight[0]
            t.weight[0] = SENTINEL
        }
        t.increment(t.leaf[sym])
        positionUpdates++
    }

    /** Make symbol k available once more than 64 k bytes have been output. */
    private fun grow(produced: Long) {
        val t = positions
        while (positionSymbols < NP && produced > 64L * positionSymbols) {
            val z = t.slots - 1
            val old = t.content[z]
            t.weight[z + 1] = t.weight[z]
            t.set(z + 1, old)
            t.weight[z + 2] = 0
            t.set(z + 2, LEAF or positionSymbols)
            t.set(z, z + 2)
            if (z == 0) t.weight[0] = SENTINEL
            t.slots += 2
            positionSymbols++
            updatePosition(positionSymbols - 1)
        }
    }

    override fun decode(input: LhaInput, out: LhaOutput) {
        while (!out.done) {
            val c = readChar(input)
            if (c < 256) {
                out.put(c)
                continue
            }
            val length = if (c == ESCAPE) 32 + input.read(8) else c - 253
            grow(out.produced)
            val high = positions.read(input)
            updatePosition(high)
            val position = (high shl 6) or input.read(6)
            out.copyFrom(out.pos - position - 1, length)
        }
    }

    companion object {
        const val RING = 1 shl 13
        private const val NC = 286
        private const val ESCAPE = NC - 1
        private const val NP = RING shr 6
        private const val MAX_FREQ = 0x8000
        private const val SENTINEL = 0xFFFF
        private const val LEAF = 0x8000

        private fun corrupt(message: String): Nothing = throw ArchiveFormatException("LHA: $message")
    }
}
