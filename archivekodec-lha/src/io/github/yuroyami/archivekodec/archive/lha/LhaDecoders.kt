/*
 * The LHA decoders are ported from Lhasa (https://github.com/fragglet/lhasa: lib/lh_new_decoder.c,
 * lh1_decoder.c, lz5_decoder.c, lzs_decoder.c, pm1_decoder.c, pm2_decoder.c, pma_common.c,
 * tree_decode.c, bit_stream_reader.c, crc16.c).
 *
 * Copyright (c) 2011, 2012, Simon Howard
 *
 * Permission to use, copy, modify, and/or distribute this software for any purpose with or
 * without fee is hereby granted, provided that the above copyright notice and this permission
 * notice appear in all copies.
 *
 * THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES WITH REGARD TO THIS
 * SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE
 * AUTHOR BE LIABLE FOR ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
 * WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT,
 * NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR
 * PERFORMANCE OF THIS SOFTWARE.
 */
package io.github.yuroyami.archivekodec.archive.lha

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource

private fun corrupt(message: String): Nothing = throw ArchiveFormatException("LHA: $message")

/** CRC-16 as LHA computes it: the ARC polynomial 0xA001, reflected, starting at zero. */
internal object LhaCrc16 {
    private val TABLE = IntArray(256) { n ->
        var c = n
        repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xA001 else c ushr 1 }
        c
    }

    fun update(crc: Int, data: ByteArray, offset: Int, length: Int): Int {
        var c = crc
        for (i in offset until offset + length) c = (c ushr 8) xor TABLE[(c xor data[i].toInt()) and 0xFF]
        return c
    }
}

/**
 * Reads a member's compressed bytes. LHA encoders may stop a few bits short of the last code's
 * lookahead, so up to [SLACK] zero bytes are supplied past the end before reading fails; with
 * [endless], as PMarc's `-pm1-` needs (some archives read past their data), zero bytes never end,
 * and the member's size bounds the decode.
 */
internal class LhaInput(private val source: ByteSource, private val endless: Boolean = false) {
    private val buffer = ByteArray(16 * 1024)
    private var position = 0
    private var end = 0
    private var padding = 0

    fun byte(): Int {
        if (position == end) {
            val n = source.read(buffer, 0, buffer.size)
            if (n <= 0) {
                if (!endless && ++padding > SLACK) corrupt("compressed data is truncated")
                return 0
            }
            position = 0
            end = n
        }
        return buffer[position++].toInt() and 0xFF
    }

    /** A byte, or -1 at the end of the data, for the byte-oriented LArc decoder. */
    fun byteOrEnd(): Int {
        if (position == end) {
            val n = source.read(buffer, 0, buffer.size)
            if (n <= 0) return -1
            position = 0
            end = n
        }
        return buffer[position++].toInt() and 0xFF
    }

    // Most significant bit first, as every LHA bit stream is.
    private var bits = 0L
    private var count = 0

    fun peek(n: Int): Int {
        while (count < n) {
            bits = (bits shl 8) or byte().toLong()
            count += 8
        }
        return ((bits ushr (count - n)) and ((1L shl n) - 1)).toInt()
    }

    fun read(n: Int): Int {
        if (n == 0) return 0
        val v = peek(n)
        count -= n
        bits = bits and ((1L shl count) - 1)
        return v
    }

    fun bit(): Int = read(1)

    private companion object {
        const val SLACK = 8
    }
}

/**
 * The decoded output: a ring of past bytes for matches, and a sink that takes exactly the
 * member's size. [put] and [copyFrom] stop silently once that size is reached.
 */
internal class LhaOutput(ringSize: Int, private val sink: ByteSink, private val size: Long, initial: (ByteArray) -> Unit, start: Int) {
    val ring = ByteArray(ringSize).also(initial)
    private val mask = ringSize - 1
    var pos = start
        private set
    var produced = 0L
        private set
    var crc = 0
        private set
    private val pending = ByteArray(32 * 1024)
    private var filled = 0

    val done: Boolean get() = produced >= size

    fun put(b: Int) {
        if (produced >= size) return
        ring[pos] = b.toByte()
        pos = (pos + 1) and mask
        pending[filled++] = b.toByte()
        produced++
        if (filled == pending.size) flush()
    }

    /** Copy [count] bytes starting at ring index [start]. */
    fun copyFrom(start: Int, count: Int) {
        var from = start and mask
        repeat(count) {
            put(ring[from].toInt())
            from = (from + 1) and mask
        }
    }

    fun flush() {
        if (filled > 0) {
            crc = LhaCrc16.update(crc, pending, 0, filled)
            sink.write(pending, 0, filled)
            filled = 0
        }
    }
}

/** A tree of codes in an array, as Lhasa builds it: a node holds a child index, or a leaf flag and a code. */
internal class LhaTree(size: Int) {
    val tree = IntArray(size) { LEAF }

    fun single(code: Int) {
        tree.fill(LEAF)
        tree[0] = code or LEAF
    }

    /** Build from [lengths] (0 for unused), shortest codes first, each length in code order. */
    fun build(lengths: IntArray, count: Int) {
        tree.fill(LEAF)
        var allocated = 1
        var next = 0
        var length = 0
        do {
            // One level deeper: every queued slot becomes a node with two child slots.
            val newNodes = (allocated - next) * 2
            if (allocated + newNodes <= tree.size) {
                val end = allocated
                while (next < end) {
                    tree[next] = allocated
                    allocated += 2
                    next++
                }
            }
            length++
            var remaining = false
            for (i in 0 until count) {
                if (lengths[i] == length) {
                    if (next < allocated) tree[next++] = i or LEAF
                } else if (lengths[i] > length) {
                    remaining = true
                }
            }
        } while (remaining)
    }

    fun read(input: LhaInput): Int {
        var code = tree[0]
        while (code and LEAF == 0) {
            val index = code + input.bit()
            if (index >= tree.size) corrupt("code tree is malformed")
            code = tree[index]
        }
        return code and LEAF.inv()
    }

    companion object {
        const val LEAF = 1 shl 30
    }
}

/** A decoder for one compression method; [decode] writes the whole member to [out]. */
internal interface LhaMethod {
    fun decode(input: LhaInput, out: LhaOutput)
}

/**
 * `-lh4-` to `-lh7-`, `-lhx-` and LHARK's `-lk7-`: blocks of static Huffman codes (a code-length
 * code, a literal and length code, an offset code) over an LZ77 window.
 */
internal class LhNew(private val offsetBits: Int, private val numCodes: Int, private val lhark: Boolean) : LhaMethod {
    private val maxTemp = (1 shl TEMP_BITS) - 1
    private val maxOffset = (1 shl offsetBits) - 1
    private val temp = LhaTree(maxTemp * 2)
    private val codes = LhaTree(numCodes * 2)
    private val offsets = LhaTree(maxOffset * 2)
    private val lengths = IntArray(maxOf(numCodes, maxTemp, maxOffset) + 4)

    private fun lengthValue(input: LhaInput): Int {
        var len = input.read(3)
        if (len == 7) {
            while (input.bit() != 0) {
                if (++len > 32) corrupt("code length is too long")
            }
        }
        return len
    }

    private fun readTemp(input: LhaInput) {
        var n = input.read(TEMP_BITS)
        if (n == 0) return temp.single(input.read(TEMP_BITS))
        if (n > maxTemp) n = maxTemp
        lengths.fill(0)
        var i = 0
        while (i < n) {
            lengths[i] = lengthValue(input)
            if (i == 2) {
                val skip = input.read(2)
                repeat(skip) { lengths[++i] = 0 }
            }
            i++
        }
        temp.build(lengths, n)
    }

    private fun readCodes(input: LhaInput) {
        var n = input.read(9)
        if (n == 0) return codes.single(input.read(9))
        if (n > numCodes) n = numCodes
        lengths.fill(0)
        var i = 0
        while (i < n) {
            val code = temp.read(input)
            if (code <= 2) {
                val skip = when (code) {
                    0 -> 1
                    1 -> input.read(4) + 3
                    else -> input.read(9) + 20
                }
                var j = 0
                while (j < skip && i < n) { lengths[i++] = 0; j++ }
            } else {
                lengths[i++] = code - 2
            }
        }
        codes.build(lengths, n)
    }

    private fun readOffsets(input: LhaInput) {
        var n = input.read(offsetBits)
        if (n == 0) return offsets.single(input.read(offsetBits))
        if (n > maxOffset) n = maxOffset
        lengths.fill(0)
        for (i in 0 until n) lengths[i] = lengthValue(input)
        offsets.build(lengths, n)
    }

    private fun offset(input: LhaInput): Int {
        val bits = offsets.read(input)
        if (bits <= 1) return bits
        if (lhark) {
            if (bits < 4) return bits
            val low = (bits - 2) / 2
            return ((2 + bits % 2) shl low) + input.read(low)
        }
        return input.read(bits - 1) + (1 shl (bits - 1))
    }

    override fun decode(input: LhaInput, out: LhaOutput) {
        var remaining = 0
        while (!out.done) {
            while (remaining == 0) {
                remaining = input.read(16)
                readTemp(input)
                readCodes(input)
                readOffsets(input)
            }
            remaining--
            val code = codes.read(input)
            if (code < 256) {
                out.put(code)
                continue
            }
            val count = if (lhark) {
                when {
                    code < 264 -> code - 256 + 3
                    code < 288 -> {
                        val low = (code - 260) / 4
                        ((4 + code % 4) shl low) + input.read(low) + 3
                    }
                    else -> 514
                }
            } else {
                code - 256 + 3
            }
            val distance = offset(input)
            out.copyFrom(out.pos - distance - 1, count)
        }
    }

    private companion object {
        const val TEMP_BITS = 5
    }
}

/** `-lh1-`: adaptive Huffman codes (LZHUF) over a 4 KiB window, with a fixed table for the high offset bits. */
internal class Lh1 : LhaMethod {
    private val leaf = BooleanArray(NODES)
    private val child = IntArray(NODES)
    private val parent = IntArray(NODES)
    private val freq = IntArray(NODES)
    private val group = IntArray(NODES)
    private val leafNodes = IntArray(CODES)
    private val groups = IntArray(NODES)
    private var numGroups = 0
    private val leader = IntArray(NODES)
    private val offsetLookup = IntArray(256)
    private val offsetLengths = IntArray(64)

    private fun allocGroup(): Int = groups[numGroups++]

    private fun freeGroup(g: Int) {
        groups[--numGroups] = g
    }

    private fun initGroups() {
        for (i in 0 until NODES) groups[i] = i
        numGroups = 0
    }

    init {
        initGroups()
        var node = NODES - 1
        val leafGroup = allocGroup()
        for (i in 0 until CODES) {
            leaf[node] = true
            child[node] = i
            freq[node] = 1
            group[node] = leafGroup
            leader[leafGroup] = node
            leafNodes[i] = node
            node--
        }
        var c = NODES - 1
        while (node >= 0) {
            leaf[node] = false
            child[node] = c
            parent[c] = node
            parent[c - 1] = node
            freq[node] = freq[c] + freq[c - 1]
            group[node] = if (freq[node] == freq[node + 1]) group[node + 1] else allocGroup()
            leader[group[node]] = node
            node--
            c -= 2
        }
        var code = 0
        var offset = 0
        for (i in FDIST.indices) {
            val len = i + 3
            val step = 1 shl (8 - len)
            repeat(FDIST[i]) {
                for (k in 0 until step) offsetLookup[code or k] = offset
                offsetLengths[offset] = len
                code += step
                offset++
            }
        }
    }

    private fun makeLeader(nodeIndex: Int): Int {
        val leaderIndex = leader[group[nodeIndex]]
        if (leaderIndex == nodeIndex) return nodeIndex
        val tLeaf = leaf[leaderIndex]; leaf[leaderIndex] = leaf[nodeIndex]; leaf[nodeIndex] = tLeaf
        val tChild = child[leaderIndex]; child[leaderIndex] = child[nodeIndex]; child[nodeIndex] = tChild
        relink(nodeIndex)
        relink(leaderIndex)
        return leaderIndex
    }

    private fun relink(n: Int) {
        if (leaf[n]) {
            leafNodes[child[n]] = n
        } else {
            parent[child[n]] = n
            parent[child[n] - 1] = n
        }
    }

    private fun incrementNode(n: Int) {
        freq[n]++
        if (n < NODES - 1 && group[n] == group[n + 1]) {
            leader[group[n]]++
            if (freq[n] == freq[n - 1]) group[n] = group[n - 1]
            else {
                group[n] = allocGroup()
                leader[group[n]] = n
            }
        } else if (freq[n] == freq[n - 1]) {
            freeGroup(group[n])
            group[n] = group[n - 1]
        }
    }

    private fun reconstruct() {
        // Gather the leaves, halving their counts, at the front.
        var w = 0
        for (i in 0 until NODES) {
            if (leaf[i]) {
                leaf[w] = true
                child[w] = child[i]
                freq[w] = (freq[i] + 1) / 2
                w++
            }
        }
        var l = CODES - 1
        var c = NODES - 1
        var i = NODES - 1
        while (i >= 0) {
            while (c - i < 2) {
                copyLeaf(l, i)
                i--
                l--
            }
            val f = freq[c] + freq[c - 1]
            while (l >= 0 && f >= freq[l]) {
                copyLeaf(l, i)
                i--
                l--
            }
            leaf[i] = false
            freq[i] = f
            child[i] = c
            parent[c] = i
            parent[c - 1] = i
            i--
            c -= 2
        }
        initGroups()
        var g = allocGroup()
        group[0] = g
        leader[g] = 0
        for (k in 1 until NODES) {
            if (freq[k] == freq[k - 1]) group[k] = group[k - 1]
            else {
                g = allocGroup()
                group[k] = g
                leader[g] = k
            }
        }
    }

    private fun copyLeaf(from: Int, to: Int) {
        leaf[to] = leaf[from]
        child[to] = child[from]
        freq[to] = freq[from]
        leafNodes[child[from]] = to
    }

    private fun readCode(input: LhaInput): Int {
        var n = 0
        while (!leaf[n]) n = child[n] - input.bit()
        val code = child[n]
        if (freq[0] >= REORDER_LIMIT) reconstruct()
        freq[0]++
        var node = leafNodes[code]
        while (node != 0) {
            node = makeLeader(node)
            incrementNode(node)
            node = parent[node]
        }
        return code
    }

    override fun decode(input: LhaInput, out: LhaOutput) {
        while (!out.done) {
            val code = readCode(input)
            if (code < 256) {
                out.put(code)
            } else {
                val high = offsetLookup[input.peek(8)]
                input.read(offsetLengths[high])
                val offset = (high shl 6) or input.read(6)
                out.copyFrom(out.pos - offset - 1, code - 256 + 3)
            }
        }
    }

    private companion object {
        const val CODES = 314
        const val NODES = CODES * 2 - 1
        const val REORDER_LIMIT = 32 * 1024
        val FDIST = intArrayOf(1, 3, 8, 12, 24, 16)
    }
}

/** LArc's `-lz5-`: flag bytes, then literals or 12-bit absolute ring positions with 4-bit lengths. */
internal object Lz5 : LhaMethod {
    fun fill(ring: ByteArray) {
        var p = 0
        for (i in 0 until 256) repeat(13) { ring[p++] = i.toByte() }
        for (i in 0 until 256) ring[p++] = i.toByte()
        for (i in 0 until 256) ring[p++] = (255 - i).toByte()
        repeat(128) { ring[p++] = 0 }
        repeat(110) { ring[p++] = ' '.code.toByte() }
        repeat(18) { ring[p++] = 0 }
    }

    override fun decode(input: LhaInput, out: LhaOutput) {
        while (!out.done) {
            val flags = input.byteOrEnd()
            if (flags < 0) corrupt("compressed data is truncated")
            for (bit in 0 until 8) {
                if (out.done) break
                if (flags and (1 shl bit) != 0) {
                    val b = input.byteOrEnd()
                    if (b < 0) corrupt("compressed data is truncated")
                    out.put(b)
                } else {
                    val c0 = input.byteOrEnd()
                    val c1 = input.byteOrEnd()
                    if (c0 < 0 || c1 < 0) corrupt("compressed data is truncated")
                    out.copyFrom(((c1 and 0xF0) shl 4) or c0, (c1 and 0x0F) + 3)
                }
            }
        }
    }
}

/** LArc's `-lzs-`: a flag bit, then a literal byte or an 11-bit ring position and a 4-bit length. */
internal object Lzs : LhaMethod {
    override fun decode(input: LhaInput, out: LhaOutput) {
        while (!out.done) {
            if (input.bit() != 0) {
                out.put(input.read(8))
            } else {
                val position = input.read(11)
                val length = input.read(4)
                out.copyFrom(position, length + 2)
            }
        }
    }
}

/**
 * PMarc's history of byte values (Lhasa's `pma_common.c`): a ring linked list of the 256 byte
 * values, the last output at its head. A literal is coded as the number of steps back from the
 * head, so recent bytes take short codes; each output byte moves to the head.
 */
internal class PmHistory {
    private val prev = IntArray(256) { (it + 1) and 0xFF }
    private val next = IntArray(256) { (it - 1) and 0xFF }
    private var head = 0x20

    init {
        // The chain starts in groups: printable ASCII nearest the head, then controls, then the rest.
        prev[0x7F] = 0x00; next[0x00] = 0x7F
        prev[0x1F] = 0xA0; next[0xA0] = 0x1F
        prev[0xDF] = 0x80; next[0x80] = 0xDF
        prev[0x9F] = 0xE0; next[0xE0] = 0x9F
        prev[0xFF] = 0x20; next[0x20] = 0xFF
    }

    /** The byte [count] steps back from the head, walking the shorter way round. */
    fun find(count: Int): Int {
        var code = head
        if (count < 128) repeat(count) { code = prev[code] } else repeat(256 - count) { code = next[code] }
        return code
    }

    /** Move [b] to the head. */
    fun update(b: Int) {
        if (head == b) return
        // Unhook b, then hook it in after the old head.
        prev[next[b]] = prev[b]
        next[prev[b]] = next[b]
        prev[b] = head
        next[b] = next[head]
        prev[next[head]] = b
        next[head] = b
        head = b
    }

    companion object {
        /** A value of `bits` bits added to `offset`, the pair chosen by an already decoded index. */
        fun variable(input: LhaInput, table: IntArray, index: Int): Int {
            if (index < 0 || 2 * index + 1 >= table.size) corrupt("PMarc code index $index is out of range")
            return table[2 * index] + input.read(table[2 * index + 1])
        }
    }
}

/**
 * PMarc's `-pm1-` (Lhasa's `pm1_decoder.c`): runs of literals coded through [PmHistory] with
 * one of 32 fixed trees named at the start, and copies from a 16 KiB history whose distance
 * codes widen as the output grows. The stream may be read past its end, as zeros.
 */
internal class Pm1 : LhaMethod {
    private val history = PmHistory()
    private var position = 0L
    private var tree = 0

    override fun decode(input: LhaInput, out: LhaOutput) {
        tree = input.read(5) * 5
        while (!out.done) {
            if (input.bit() == 0) copy(input, out) else block(input, out)
        }
    }

    private fun output(out: LhaOutput, b: Int) {
        out.put(b)
        history.update(b)
        position++
    }

    /** A bit once the output reaches [threshold] bytes, before that [otherwise]. */
    private fun bitAfter(input: LhaInput, threshold: Int, otherwise: Int): Int = if (position >= threshold) input.bit() else otherwise

    private fun copyRange(input: LhaInput): Int {
        if (input.bit() == 0) {
            if (bitAfter(input, 576, 0) != 0) return 4
            return bitAfter(input, 64, 0)
        }
        if (bitAfter(input, 64, 1) == 0) return 3
        return if (bitAfter(input, 2624, 1) != 0) 2 else 5
    }

    private fun copyCount(input: LhaInput): Int {
        var x = input.read(2)
        if (x < 3) return x + 3
        x = input.read(3)
        return when {
            x < 5 -> x + 6
            x == 5 -> input.read(2) + 11
            x == 6 -> input.read(3) + 15
            else -> {
                x = input.read(6)
                when {
                    x < 62 -> x + 23
                    x == 62 -> input.read(5) + 85
                    else -> input.read(7) + 117
                }
            }
        }
    }

    private fun copy(input: LhaInput, out: LhaOutput) {
        var range = copyRange(input)
        val count = if (range < 2) 2 else copyCount(input)
        // Early in the output some distances cannot occur yet, so their codes are shorter.
        when (range) {
            3 -> if (position < 320) range = 6
            4 -> range = when {
                position < 832 -> 7
                position < 1088 -> 8
                position < 1600 -> 9
                else -> 4
            }
            5 -> range = when {
                position < 2880 -> 10
                position < 3136 -> 11
                position < 3648 -> 12
                position < 4672 -> 13
                position < 6720 -> 14
                else -> 5
            }
        }
        val distance = PmHistory.variable(input, COPY_RANGES, range)
        if (distance >= position) corrupt("-pm1- copy reaches $distance bytes back, before the start of the output")
        var from = out.pos + RING - distance - 1
        repeat(count) {
            if (out.done) return
            output(out, out.ring[from and (RING - 1)].toInt() and 0xFF)
            from++
        }
    }

    private fun decodeIndex(input: LhaInput): Int {
        var p = tree
        if (TREES[p].toInt() == 0) return 0
        repeat(8) {
            val node = TREES[p].toInt() and 0xFF
            val child = if (input.bit() == 0) node ushr 4 else node and 0x0F
            if (child >= 10) return child - 10
            if (child == 0 || p + child >= TREES.size) corrupt("-pm1- literal tree is malformed")
            p += child
        }
        corrupt("-pm1- literal tree is malformed")
    }

    private fun blockCount(input: LhaInput): Int {
        var x = input.read(2)
        if (x < 3) return x + 1
        x = input.read(3)
        if (x < 7) return x + 4
        x = input.read(4)
        return when {
            x < 14 -> x + 11
            x == 14 -> input.read(6) + 25
            else -> input.read(7) + 89
        }
    }

    private fun block(input: LhaInput, out: LhaOutput) {
        val length = blockCount(input)
        for (i in 0 until length) {
            if (out.done) return
            val index = decodeIndex(input)
            output(out, history.find(PmHistory.variable(input, BYTE_RANGES, index)))
        }
        // A block shorter than the longest is always followed by a copy.
        if (length != MAX_BLOCK && !out.done) copy(input, out)
    }

    companion object {
        const val RING = 16384
        private const val MAX_BLOCK = 216

        /** Offset and bit count pairs for copy distances; entries 6 to 14 are early forms of 3 to 5. */
        private val COPY_RANGES = intArrayOf(
            0, 6, 64, 8, 0, 6, 64, 9, 576, 11, 2624, 13,
            64, 8,
            576, 8, 576, 9, 576, 10,
            2624, 8, 2624, 9, 2624, 10, 2624, 11, 2624, 12,
        )
        private val BYTE_RANGES = intArrayOf(0, 4, 16, 4, 32, 5, 64, 6, 128, 6, 192, 6)

        /**
         * The 32 literal index trees, five bytes each: each nibble of a node is a leaf (10 to 15
         * for indices 0 to 5) or how far on its child node lies. Entry 17 is broken in PMarc too.
         */
        private val TREES = byteArrayOf(
            0x12, 0x2d, 0xef.toByte(), 0x1c, 0xab.toByte(),
            0x12, 0x23, 0xde.toByte(), 0xab.toByte(), 0xcf.toByte(),
            0x12, 0x2c, 0xd2.toByte(), 0xab.toByte(), 0xef.toByte(),
            0x12, 0xa2.toByte(), 0xd2.toByte(), 0xbc.toByte(), 0xef.toByte(),
            0x12, 0xa2.toByte(), 0xc2.toByte(), 0xbd.toByte(), 0xef.toByte(),
            0x12, 0xa2.toByte(), 0xcd.toByte(), 0xb1.toByte(), 0xef.toByte(),
            0x12, 0xab.toByte(), 0x12, 0xcd.toByte(), 0xef.toByte(),
            0x12, 0xab.toByte(), 0x1d, 0xc1.toByte(), 0xef.toByte(),
            0x12, 0xab.toByte(), 0xc1.toByte(), 0xd1.toByte(), 0xef.toByte(),
            0xa1.toByte(), 0x12, 0x2c, 0xde.toByte(), 0xbf.toByte(),
            0xa1.toByte(), 0x1d, 0x1c, 0xb1.toByte(), 0xef.toByte(),
            0xa1.toByte(), 0x12, 0x2d, 0xef.toByte(), 0xbc.toByte(),
            0xa1.toByte(), 0x12, 0xb2.toByte(), 0xde.toByte(), 0xcf.toByte(),
            0xa1.toByte(), 0x12, 0xbc.toByte(), 0xd1.toByte(), 0xef.toByte(),
            0xa1.toByte(), 0x1c, 0xb1.toByte(), 0xd1.toByte(), 0xef.toByte(),
            0xa1.toByte(), 0xb1.toByte(), 0x12, 0xcd.toByte(), 0xef.toByte(),
            0xa1.toByte(), 0xb1.toByte(), 0xc1.toByte(), 0xd1.toByte(), 0xef.toByte(),
            0x12, 0x1c, 0xde.toByte(), 0xab.toByte(), 0,
            0x12, 0xa2.toByte(), 0xcd.toByte(), 0xbe.toByte(), 0,
            0x12, 0xab.toByte(), 0xc1.toByte(), 0xde.toByte(), 0,
            0xa1.toByte(), 0x1d, 0x1c, 0xbe.toByte(), 0,
            0xa1.toByte(), 0x12, 0xbc.toByte(), 0xde.toByte(), 0,
            0xa1.toByte(), 0x1c, 0xb1.toByte(), 0xde.toByte(), 0,
            0xa1.toByte(), 0xb1.toByte(), 0xc1.toByte(), 0xde.toByte(), 0,
            0x1d, 0x1c, 0xab.toByte(), 0, 0,
            0x1c, 0xa1.toByte(), 0xbd.toByte(), 0, 0,
            0x12, 0xab.toByte(), 0xcd.toByte(), 0, 0,
            0xa1.toByte(), 0x1c, 0xbd.toByte(), 0, 0,
            0xa1.toByte(), 0xb1.toByte(), 0xcd.toByte(), 0, 0,
            0xa1.toByte(), 0xbc.toByte(), 0, 0, 0,
            0xab.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0,
        )
    }
}

/**
 * PMarc's `-pm2-` (Lhasa's `pm2_decoder.c`): a code tree of literal history indices and copy
 * lengths, an offset tree, both rebuilt from the stream after 1, 2, 4 and 8 KiB and then every
 * 4 KiB when the stream says so, over an 8 KiB history that starts as spaces.
 */
internal class Pm2 : LhaMethod {
    private val history = PmHistory()
    private val codeTree = LhaTree(65)
    private val offsetTree = LhaTree(17)
    private var needOffsetTree = false
    private var state = UNBUILT
    private var remaining = 0

    override fun decode(input: LhaInput, out: LhaOutput) {
        // The first bit of the stream is not used.
        input.bit()
        rebuild(input)
        while (!out.done) {
            val code = codeTree.read(input)
            if (code < 8) {
                output(input, out, history.find(PmHistory.variable(input, HISTORY, code)))
                continue
            }
            val copy = code - 8
            val count = if (copy < 15) copy + 2 else PmHistory.variable(input, COPY, copy - 15)
            val offset = when {
                copy == 0 -> input.read(6)
                copy < 20 -> {
                    val value = offsetTree.read(input)
                    if (value == 0) input.read(6) else (1 shl (value + 5)) + input.read(value + 5)
                }
                else -> 0
            }
            var from = out.pos + RING - 1 - offset
            repeat(count) {
                if (out.done) return
                output(input, out, out.ring[from and (RING - 1)].toInt() and 0xFF)
                from++
            }
        }
    }

    private fun output(input: LhaInput, out: LhaOutput, b: Int) {
        out.put(b)
        history.update(b)
        // A rebuild due right after the last byte reads nothing that is still needed, and may lie past the data.
        if (--remaining == 0 && !out.done) rebuild(input)
    }

    private fun rebuild(input: LhaInput) {
        when (state) {
            UNBUILT -> { readCodeTree(input); readOffsetTree(input, 5); state = BUILD1; remaining = 1024 }
            BUILD1 -> { readOffsetTree(input, 6); state = BUILD2; remaining = 1024 }
            BUILD2 -> { readOffsetTree(input, 7); state = BUILD3; remaining = 2048 }
            BUILD3 -> {
                if (input.bit() == 1) readCodeTree(input)
                readOffsetTree(input, 8)
                state = CONTINUING
                remaining = 4096
            }
            else -> {
                if (input.bit() == 1) {
                    readCodeTree(input)
                    readOffsetTree(input, 8)
                }
                remaining = 4096
            }
        }
    }

    private fun readCodeTree(input: LhaInput) {
        val count = input.read(5)
        val minLength = input.read(3)
        // More than 29 codes would index past the copy table (GHSA-j2m3-h278-rrg9).
        if (count > 29) corrupt("-pm2- code tree has $count codes, above 29")
        needOffsetTree = count >= 10 && !(count == 29 && minLength == 0)
        if (minLength == 0) {
            if (count == 0) corrupt("-pm2- code tree is empty")
            codeTree.single(count - 1)
            return
        }
        val lengthBits = input.read(3)
        val lengths = IntArray(count)
        for (i in 0 until count) {
            val value = input.read(lengthBits)
            lengths[i] = if (value == 0) 0 else minLength + value - 1
        }
        codeTree.build(lengths, count)
    }

    private fun readOffsetTree(input: LhaInput, count: Int) {
        if (!needOffsetTree) return
        val lengths = IntArray(count)
        var codes = 0
        var single = 0
        for (i in 0 until count) {
            lengths[i] = input.read(3)
            if (lengths[i] != 0) { single = i; codes++ }
        }
        if (codes == 1) offsetTree.single(single) else offsetTree.build(lengths, count)
    }

    companion object {
        const val RING = 8192
        private const val UNBUILT = 0
        private const val BUILD1 = 1
        private const val BUILD2 = 2
        private const val BUILD3 = 3
        private const val CONTINUING = 4

        /** Offset and bit count pairs for literal history indices and for long copy lengths. */
        private val HISTORY = intArrayOf(0, 3, 8, 3, 16, 4, 32, 5, 64, 5, 96, 5, 128, 6, 192, 6)
        private val COPY = intArrayOf(17, 3, 25, 3, 33, 5, 65, 6, 129, 7, 256, 0)
    }
}
