/*
 * Ported from libdeflate (deflate_compress.c, bt_matchfinder.h, matchfinder_common.h).
 *
 * Copyright 2016 Eric Biggers
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software
 * and associated documentation files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use, copy, modify, merge, publish,
 * distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or
 * substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING
 * BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package io.github.yuroyami.archivekodec.codec.deflate

/**
 * Encode `data[start, data.size)` at level 10, 11 or 12 with libdeflate's near-optimal parser,
 * ported from libdeflate (MIT); `data[0, start)` is a dictionary the input may match into.
 * With [final] false the stream ends with a sync flush instead of a final block.
 */
internal fun nearOptimalDeflate(data: ByteArray, start: Int, level: Int, windowBits: Int, final: Boolean): ByteArray {
    val writer = DeflateBitWriter(data.size - start + 64)
    val inputLength = data.size - start
    if (inputLength <= 55 - level * 4) {
        // libdeflate_deflate_compress's passthrough for tiny inputs.
        if (inputLength > 0 || final) writer.writeStored(data, start, data.size, final)
    } else {
        NearOptimalDeflater(data, start, level, 1 shl windowBits, writer, final).compress()
    }
    if (!final) writer.writeStored(data, data.size, data.size, final = false)
    return writer.toByteArray()
}

/** libdeflate's length-limited canonical Huffman code builder (`deflate_make_huffman_code`), ported from libdeflate (MIT). */
internal object LibdeflateHuffman {
    private const val NUM_SYMBOL_BITS = 10
    private const val SYMBOL_MASK = (1 shl NUM_SYMBOL_BITS) - 1
    private const val FREQ_MASK = SYMBOL_MASK.inv()

    /**
     * Build a code over [numSyms] symbols with codewords of at most [maxLen] bits: [lens] gets
     * each length, [codewords] each bit-reversed codeword (it is also the work array).
     */
    fun makeCode(numSyms: Int, maxLen: Int, freqs: IntArray, lens: IntArray, codewords: IntArray) {
        val a = codewords
        val used = sortSymbols(numSyms, freqs, lens, a)
        if (used < 2) {
            val sym = if (used != 0) a[0] and SYMBOL_MASK else 0
            val nonzero = if (sym != 0) sym else 1
            codewords[0] = 0
            lens[0] = 1
            codewords[nonzero] = 1
            lens[nonzero] = 1
            return
        }
        buildTree(a, used)
        val lenCounts = IntArray(16)
        computeLengthCounts(a, used - 2, lenCounts, maxLen)
        genCodewords(a, lens, lenCounts, maxLen, numSyms)
    }

    /** `heapify_subtree` on the 1-based heap `a[base + 1 .. base + length]`. */
    private fun heapifySubtree(a: IntArray, base: Int, length: Int, subtree: Int) {
        val v = a[base + subtree]
        var parent = subtree
        while (true) {
            var child = parent * 2
            if (child > length) break
            if (child < length && a[base + child + 1] > a[base + child]) child++
            if (v >= a[base + child]) break
            a[base + parent] = a[base + child]
            parent = child
        }
        a[base + parent] = v
    }

    /** Heapsort `a[from, from + length)`, libdeflate's `heap_sort`. */
    private fun heapSort(a: IntArray, from: Int, length: Int) {
        val base = from - 1
        var n = length
        var subtree = n / 2
        while (subtree >= 1) {
            heapifySubtree(a, base, n, subtree)
            subtree--
        }
        while (n >= 2) {
            val tmp = a[base + n]
            a[base + n] = a[base + 1]
            a[base + 1] = tmp
            n--
            heapifySubtree(a, base, n, 1)
        }
    }

    /** `sort_symbols`: used symbols sorted by frequency then symbol, packed as `sym | freq << 10`; returns their number. */
    private fun sortSymbols(numSyms: Int, freqs: IntArray, lens: IntArray, out: IntArray): Int {
        val numCounters = numSyms
        val counters = IntArray(numCounters)
        for (sym in 0 until numSyms) counters[minOf(freqs[sym], numCounters - 1)]++
        var numUsed = 0
        for (i in 1 until numCounters) {
            val count = counters[i]
            counters[i] = numUsed
            numUsed += count
        }
        for (sym in 0 until numSyms) {
            val freq = freqs[sym]
            if (freq != 0) {
                out[counters[minOf(freq, numCounters - 1)]++] = sym or (freq shl NUM_SYMBOL_BITS)
            } else {
                lens[sym] = 0
            }
        }
        heapSort(out, counters[numCounters - 2], counters[numCounters - 1] - counters[numCounters - 2])
        return numUsed
    }

    /** `build_tree`: the non-leaf nodes of the Huffman tree, built in place. */
    private fun buildTree(a: IntArray, symCount: Int) {
        val lastIdx = symCount - 1
        var i = 0
        var b = 0
        var e = 0
        do {
            val newFreq: Int
            if (i + 1 <= lastIdx && (b == e || (a[i + 1] and FREQ_MASK) <= (a[b] and FREQ_MASK))) {
                newFreq = (a[i] and FREQ_MASK) + (a[i + 1] and FREQ_MASK)
                i += 2
            } else if (b + 2 <= e && (i > lastIdx || (a[b + 1] and FREQ_MASK) < (a[i] and FREQ_MASK))) {
                newFreq = (a[b] and FREQ_MASK) + (a[b + 1] and FREQ_MASK)
                a[b] = (e shl NUM_SYMBOL_BITS) or (a[b] and SYMBOL_MASK)
                a[b + 1] = (e shl NUM_SYMBOL_BITS) or (a[b + 1] and SYMBOL_MASK)
                b += 2
            } else {
                newFreq = (a[i] and FREQ_MASK) + (a[b] and FREQ_MASK)
                a[b] = (e shl NUM_SYMBOL_BITS) or (a[b] and SYMBOL_MASK)
                i++
                b++
            }
            a[e] = newFreq or (a[e] and SYMBOL_MASK)
        } while (++e < lastIdx)
    }

    /** `compute_length_counts`: codewords per length from the tree, capped at [maxLen]. */
    private fun computeLengthCounts(a: IntArray, rootIdx: Int, lenCounts: IntArray, maxLen: Int) {
        for (len in 0..maxLen) lenCounts[len] = 0
        lenCounts[1] = 2
        a[rootIdx] = a[rootIdx] and SYMBOL_MASK
        for (node in rootIdx - 1 downTo 0) {
            val parent = a[node] ushr NUM_SYMBOL_BITS
            val parentDepth = a[parent] ushr NUM_SYMBOL_BITS
            var depth = parentDepth + 1
            a[node] = (a[node] and SYMBOL_MASK) or (depth shl NUM_SYMBOL_BITS)
            if (depth >= maxLen) {
                depth = maxLen
                do {
                    depth--
                } while (lenCounts[depth] == 0)
            }
            lenCounts[depth]--
            lenCounts[depth + 1] += 2
        }
    }

    /** `gen_codewords`: lengths by frequency order, then canonical bit-reversed codewords. */
    private fun genCodewords(a: IntArray, lens: IntArray, lenCounts: IntArray, maxLen: Int, numSyms: Int) {
        var i = 0
        for (len in maxLen downTo 1) {
            var count = lenCounts[len]
            while (count-- > 0) lens[a[i++] and SYMBOL_MASK] = len
        }
        val next = IntArray(16)
        for (len in 2..maxLen) next[len] = (next[len - 1] + lenCounts[len - 1]) shl 1
        for (sym in 0 until numSyms) {
            val len = lens[sym]
            a[sym] = DeflateBitWriter.reverseBits(next[len]++, len)
        }
    }
}

/** A litlen and an offset Huffman code: lengths and bit-reversed codewords, libdeflate's `deflate_codes`. */
private class DeflateCodes {
    val litlenLens = IntArray(NUM_LITLEN_SYMS)
    val litlenCodewords = IntArray(NUM_LITLEN_SYMS)
    val offsetLens = IntArray(NUM_OFFSET_SYMS)
    val offsetCodewords = IntArray(NUM_OFFSET_SYMS)

    /** Build both codes from frequencies, libdeflate's `deflate_make_huffman_codes`. */
    fun make(litlenFreqs: IntArray, offsetFreqs: IntArray) {
        LibdeflateHuffman.makeCode(NUM_LITLEN_SYMS, MAX_LITLEN_CODEWORD_LEN, litlenFreqs, litlenLens, litlenCodewords)
        LibdeflateHuffman.makeCode(NUM_OFFSET_SYMS, 15, offsetFreqs, offsetLens, offsetCodewords)
    }
}

private const val NUM_LITLEN_SYMS = 288
private const val NUM_OFFSET_SYMS = 32
private const val NUM_PRECODE_SYMS = 19
private const val MAX_LITLEN_CODEWORD_LEN = 14
private const val MIN_MATCH_LEN = 3
private const val MAX_MATCH_LEN = 258
private const val END_OF_BLOCK = 256
private const val FIRST_LEN_SYM = 257
private const val MIN_BLOCK_LENGTH = 5000
private const val SOFT_MAX_BLOCK_LENGTH = 300_000
private const val BIT_COST = 16
private const val LITERAL_NOSTAT_BITS = 13
private const val LENGTH_NOSTAT_BITS = 13
private const val OFFSET_NOSTAT_BITS = 10
private const val MATCH_CACHE_LENGTH = SOFT_MAX_BLOCK_LENGTH * 5
private const val MAX_MATCHES_PER_POS = MAX_MATCH_LEN - MIN_MATCH_LEN + 1
private const val MAX_BLOCK_LENGTH = SOFT_MAX_BLOCK_LENGTH + MIN_BLOCK_LENGTH - 1
private const val OPTIMUM_OFFSET_SHIFT = 9
private const val OPTIMUM_LEN_MASK = (1 shl OPTIMUM_OFFSET_SHIFT) - 1
private const val NUM_LITERAL_OBSERVATION_TYPES = 8
private const val NUM_OBSERVATION_TYPES = 10
private const val NUM_OBSERVATIONS_PER_BLOCK_CHECK = 512
private const val HASH3_ORDER = 16
private const val HASH4_ORDER = 16
private const val MF_WINDOW = 32768
private const val REQUIRED_NBYTES = 5
private const val INITVAL = Int.MIN_VALUE / 2
/** A cost no path can reach, for nodes past the end of the block. */
private const val UNREACHABLE = 0x40000000

private val LENGTH_SLOT_BASE = intArrayOf(
    3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31,
    35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258,
)
private val EXTRA_LENGTH_BITS = intArrayOf(
    0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2,
    3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
)
private val OFFSET_SLOT_BASE = intArrayOf(
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193,
    257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
)
private val EXTRA_OFFSET_BITS = intArrayOf(
    0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6,
    7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13,
)
private val PRECODE_LENS_PERMUTATION = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)
private val EXTRA_PRECODE_BITS = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 3, 7)

/** Length to length slot, libdeflate's `deflate_length_slot`. */
private val LENGTH_SLOT = IntArray(MAX_MATCH_LEN + 1).also { t ->
    for (slot in 0 until 29) {
        val end = if (slot == 28) 259 else LENGTH_SLOT_BASE[slot + 1]
        for (len in LENGTH_SLOT_BASE[slot] until end) t[len] = slot
    }
}

/** Offset to offset slot for every offset, libdeflate's `offset_slot_full`. */
private val OFFSET_SLOT_FULL = IntArray(32769).also { t ->
    for (slot in OFFSET_SLOT_BASE.indices) {
        val base = OFFSET_SLOT_BASE[slot]
        for (offset in base until base + (1 shl EXTRA_OFFSET_BITS[slot])) if (offset <= 32768) t[offset] = slot
    }
}

/** libdeflate's `default_litlen_costs`: per match probability, the literal cost by distinct literals used, then the length symbol cost. */
private val DEFAULT_LIT_COSTS: Array<IntArray> = arrayOf(
    intArrayOf(
        6, 6, 22, 32, 38, 43, 48, 51, 54, 57, 59, 61, 64, 65, 67, 69, 70, 72, 73, 74, 75, 76, 77, 79, 80, 80, 81, 82,
        83, 84, 85, 85, 86, 87, 88, 88, 89, 89, 90, 91, 91, 92, 92, 93, 93, 94, 95, 95, 96, 96, 96, 97, 97, 98, 98,
        99, 99, 99, 100, 100, 101, 101, 101, 102, 102, 102, 103, 103, 104, 104, 104, 105, 105, 105, 105, 106, 106,
        106, 107, 107, 107, 108, 108, 108, 108, 109, 109, 109, 109, 110, 110, 110, 111, 111, 111, 111, 112, 112, 112,
        112, 112, 113, 113, 113, 113, 114, 114, 114, 114, 114, 115, 115, 115, 115, 115, 116, 116, 116, 116, 116, 117,
        117, 117, 117, 117, 118, 118, 118, 118, 118, 118, 119, 119, 119, 119, 119, 120, 120, 120, 120, 120, 120, 121,
        121, 121, 121, 121, 121, 121, 122, 122, 122, 122, 122, 122, 123, 123, 123, 123, 123, 123, 123, 124, 124, 124,
        124, 124, 124, 124, 125, 125, 125, 125, 125, 125, 125, 125, 126, 126, 126, 126, 126, 126, 126, 127, 127, 127,
        127, 127, 127, 127, 127, 128, 128, 128, 128, 128, 128, 128, 128, 128, 129, 129, 129, 129, 129, 129, 129, 129,
        129, 130, 130, 130, 130, 130, 130, 130, 130, 130, 131, 131, 131, 131, 131, 131, 131, 131, 131, 131, 132, 132,
        132, 132, 132, 132, 132, 132, 132, 132, 133, 133, 133, 133, 133, 133, 133, 133, 133, 133, 134, 134, 134, 134,
        134, 134, 134, 134, 134,
    ),
    intArrayOf(
        16, 16, 32, 41, 48, 53, 57, 60, 64, 66, 69, 71, 73, 75, 76, 78, 80, 81, 82, 83, 85, 86, 87, 88, 89, 90, 91,
        92, 92, 93, 94, 95, 96, 96, 97, 98, 98, 99, 99, 100, 101, 101, 102, 102, 103, 103, 104, 104, 105, 105, 106,
        106, 107, 107, 108, 108, 108, 109, 109, 110, 110, 110, 111, 111, 112, 112, 112, 113, 113, 113, 114, 114, 114,
        115, 115, 115, 115, 116, 116, 116, 117, 117, 117, 118, 118, 118, 118, 119, 119, 119, 119, 120, 120, 120, 120,
        121, 121, 121, 121, 122, 122, 122, 122, 122, 123, 123, 123, 123, 124, 124, 124, 124, 124, 125, 125, 125, 125,
        125, 126, 126, 126, 126, 126, 127, 127, 127, 127, 127, 128, 128, 128, 128, 128, 128, 129, 129, 129, 129, 129,
        129, 130, 130, 130, 130, 130, 130, 131, 131, 131, 131, 131, 131, 131, 132, 132, 132, 132, 132, 132, 133, 133,
        133, 133, 133, 133, 133, 134, 134, 134, 134, 134, 134, 134, 134, 135, 135, 135, 135, 135, 135, 135, 135, 136,
        136, 136, 136, 136, 136, 136, 136, 137, 137, 137, 137, 137, 137, 137, 137, 138, 138, 138, 138, 138, 138, 138,
        138, 138, 139, 139, 139, 139, 139, 139, 139, 139, 139, 140, 140, 140, 140, 140, 140, 140, 140, 140, 141, 141,
        141, 141, 141, 141, 141, 141, 141, 141, 142, 142, 142, 142, 142, 142, 142, 142, 142, 142, 142, 143, 143, 143,
        143, 143, 143, 143, 143, 143, 143, 144,
    ),
    intArrayOf(
        32, 32, 48, 57, 64, 69, 73, 76, 80, 82, 85, 87, 89, 91, 92, 94, 96, 97, 98, 99, 101, 102, 103, 104, 105, 106,
        107, 108, 108, 109, 110, 111, 112, 112, 113, 114, 114, 115, 115, 116, 117, 117, 118, 118, 119, 119, 120, 120,
        121, 121, 122, 122, 123, 123, 124, 124, 124, 125, 125, 126, 126, 126, 127, 127, 128, 128, 128, 129, 129, 129,
        130, 130, 130, 131, 131, 131, 131, 132, 132, 132, 133, 133, 133, 134, 134, 134, 134, 135, 135, 135, 135, 136,
        136, 136, 136, 137, 137, 137, 137, 138, 138, 138, 138, 138, 139, 139, 139, 139, 140, 140, 140, 140, 140, 141,
        141, 141, 141, 141, 142, 142, 142, 142, 142, 143, 143, 143, 143, 143, 144, 144, 144, 144, 144, 144, 145, 145,
        145, 145, 145, 145, 146, 146, 146, 146, 146, 146, 147, 147, 147, 147, 147, 147, 147, 148, 148, 148, 148, 148,
        148, 149, 149, 149, 149, 149, 149, 149, 150, 150, 150, 150, 150, 150, 150, 150, 151, 151, 151, 151, 151, 151,
        151, 151, 152, 152, 152, 152, 152, 152, 152, 152, 153, 153, 153, 153, 153, 153, 153, 153, 154, 154, 154, 154,
        154, 154, 154, 154, 154, 155, 155, 155, 155, 155, 155, 155, 155, 155, 156, 156, 156, 156, 156, 156, 156, 156,
        156, 157, 157, 157, 157, 157, 157, 157, 157, 157, 157, 158, 158, 158, 158, 158, 158, 158, 158, 158, 158, 158,
        159, 159, 159, 159, 159, 159, 159, 159, 159, 159, 160,
    ),
)
private val DEFAULT_LEN_SYM_COSTS = intArrayOf(109, 93, 84)

/** libdeflate's `choose_min_match_len` table: distinct literals used to minimum match length (3 beyond it). */
private val MIN_LENS = intArrayOf(
    9, 9, 9, 9, 9, 9, 8, 8, 7, 7, 6, 6, 6, 6, 6, 6,
    5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5,
    5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 4, 4, 4,
    4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
    4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
)

/** The fixed Huffman codes as libdeflate builds them (`deflate_init_static_codes`). */
private val STATIC_CODES = DeflateCodes().also { codes ->
    val litlen = IntArray(NUM_LITLEN_SYMS) { i ->
        when {
            i < 144 -> 1 shl (9 - 8)
            i < 256 -> 1 shl (9 - 9)
            i < 280 -> 1 shl (9 - 7)
            else -> 1 shl (9 - 8)
        }
    }
    codes.make(litlen, IntArray(NUM_OFFSET_SYMS) { 1 })
}

/**
 * libdeflate's `deflate_compress_near_optimal` with its binary-tree match finder, per-block
 * match cache, block-split statistics and iterated minimum-cost path, ported from libdeflate (MIT).
 */
private class NearOptimalDeflater(
    private val data: ByteArray,
    private val start: Int,
    level: Int,
    private val windowSize: Int,
    private val os: DeflateBitWriter,
    private val final: Boolean,
) {
    private val maxSearchDepth: Int
    private val niceMatchLength: Int
    private val maxOptimPasses: Int
    private val minImprovementToContinue: Int
    private val minBitsToUseNonfinalPath: Int
    private val maxLenToOptimizeStaticBlock: Int

    init {
        when (level) {
            10 -> { maxSearchDepth = 35; niceMatchLength = 75; maxOptimPasses = 2; minImprovementToContinue = 32; minBitsToUseNonfinalPath = 32; maxLenToOptimizeStaticBlock = 0 }
            11 -> { maxSearchDepth = 100; niceMatchLength = 150; maxOptimPasses = 4; minImprovementToContinue = 16; minBitsToUseNonfinalPath = 16; maxLenToOptimizeStaticBlock = 1000 }
            else -> { maxSearchDepth = 300; niceMatchLength = 258; maxOptimPasses = 10; minImprovementToContinue = 1; minBitsToUseNonfinalPath = 1; maxLenToOptimizeStaticBlock = 10000 }
        }
    }

    private val inputLength = data.size - start

    // Binary-tree match finder over absolute positions; slots older than the window read as out of range.
    private val hash3Tab = IntArray(2 shl HASH3_ORDER).also { it.fill(INITVAL) }
    private val hash4Tab = IntArray(1 shl HASH4_ORDER).also { it.fill(INITVAL) }
    private val childTab = IntArray(2 * MF_WINDOW).also { it.fill(INITVAL) }
    private var nextHash3 = 0
    private var nextHash4 = 0

    // Match cache: each entry is length | offset << 16; after a position's matches comes a header
    // whose length is the number of matches and whose offset is the literal.
    private val matchCache = IntArray(minOf(MATCH_CACHE_LENGTH.toLong(), (inputLength + 1L) * (MAX_MATCHES_PER_POS + 1)).toInt() + MAX_MATCHES_PER_POS + MAX_MATCH_LEN)

    private val nodeCount = minOf(MAX_BLOCK_LENGTH, inputLength) + 1
    private val costToEnd = IntArray(nodeCount)
    private val item = IntArray(nodeCount)

    private val literalCost = IntArray(256)
    private val lengthCost = IntArray(MAX_MATCH_LEN + 1)
    private val offsetSlotCost = IntArray(NUM_OFFSET_SYMS)
    private val savedLiteralCost = IntArray(256)
    private val savedLengthCost = IntArray(MAX_MATCH_LEN + 1)
    private val savedOffsetSlotCost = IntArray(NUM_OFFSET_SYMS)

    private val litlenFreqs = IntArray(NUM_LITLEN_SYMS)
    private val offsetFreqs = IntArray(NUM_OFFSET_SYMS)
    private val codes = DeflateCodes()

    // Block split statistics.
    private val newObservations = IntArray(NUM_OBSERVATION_TYPES)
    private val observations = IntArray(NUM_OBSERVATION_TYPES)
    private var numNewObservations = 0
    private var numObservations = 0
    private val prevObservations = IntArray(NUM_OBSERVATION_TYPES)
    private var prevNumObservations = 0
    private val newMatchLenFreqs = IntArray(MAX_MATCH_LEN + 1)
    private val matchLenFreqs = IntArray(MAX_MATCH_LEN + 1)

    // Precode scratch, libdeflate's `c->o.precode`.
    private val precodeFreqs = IntArray(NUM_PRECODE_SYMS)
    private val precodeLens = IntArray(NUM_PRECODE_SYMS)
    private val precodeCodewords = IntArray(NUM_PRECODE_SYMS)
    private val precodeItems = IntArray(NUM_LITLEN_SYMS + NUM_OFFSET_SYMS)
    private val allLens = IntArray(NUM_LITLEN_SYMS + NUM_OFFSET_SYMS)
    private var numLitlenSyms = 0
    private var numOffsetSyms = 0
    private var numExplicitLens = 0
    private var numPrecodeItems = 0

    private var maxLen = MAX_MATCH_LEN
    private var niceLen = minOf(niceMatchLength, MAX_MATCH_LEN)

    /** The byte at [i], unsigned. */
    private fun u8(i: Int): Int = data[i].toInt() and 0xFF
    /** `get_unaligned_le32` at [i]. */
    private fun le32(i: Int): Int = u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16) or (u8(i + 3) shl 24)
    /** `load_u24_unaligned` at [i], little-endian. */
    private fun le24(i: Int): Int = u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16)
    /** `lz_hash`: the top [bits] bits of [seq] times a large odd constant. */
    private fun lzHash(seq: Int, bits: Int): Int = (seq * 0x1E35A7BD) ushr (32 - bits)

    /** `adjust_max_and_nice_len`: shrink the match limits near the end of the input. */
    private fun adjustMaxAndNiceLen(remaining: Int) {
        if (remaining < MAX_MATCH_LEN) {
            maxLen = remaining
            niceLen = minOf(niceLen, maxLen)
        }
    }

    /**
     * `bt_matchfinder_advance_one_byte`: insert [cur] into the trees and, with [record], write its
     * matches (increasing length) to the cache from [cachePos]; returns the cache position after them.
     */
    private fun advanceOneByte(cur: Int, maxLen: Int, niceLen: Int, record: Boolean, cachePos: Int): Int {
        var out = cachePos
        var depthRemaining = maxSearchDepth
        val cutoff = cur - windowSize
        var bestLen = 3
        val nextSeq = le32(cur + 1)
        val hash3 = nextHash3
        val hash4 = nextHash4
        nextHash3 = lzHash(nextSeq and 0xFFFFFF, HASH3_ORDER)
        nextHash4 = lzHash(nextSeq, HASH4_ORDER)

        var curNode = hash3Tab[2 * hash3]
        hash3Tab[2 * hash3] = cur
        val curNode2 = hash3Tab[2 * hash3 + 1]
        hash3Tab[2 * hash3 + 1] = curNode
        if (record && curNode > cutoff) {
            val seq3 = le24(cur)
            if (seq3 == le24(curNode)) {
                matchCache[out++] = 3 or ((cur - curNode) shl 16)
            } else if (curNode2 > cutoff && seq3 == le24(curNode2)) {
                matchCache[out++] = 3 or ((cur - curNode2) shl 16)
            }
        }

        curNode = hash4Tab[hash4]
        hash4Tab[hash4] = cur
        var pendingLt = 2 * (cur and (MF_WINDOW - 1))
        var pendingGt = pendingLt + 1
        if (curNode <= cutoff) {
            childTab[pendingLt] = INITVAL
            childTab[pendingGt] = INITVAL
            return out
        }
        var bestLtLen = 0
        var bestGtLen = 0
        var len = 0
        while (true) {
            if (data[curNode + len] == data[cur + len]) {
                len++
                while (len < maxLen && data[curNode + len] == data[cur + len]) len++
                if (!record || len > bestLen) {
                    if (record) {
                        bestLen = len
                        matchCache[out++] = len or ((cur - curNode) shl 16)
                    }
                    if (len >= niceLen) {
                        val node = 2 * (curNode and (MF_WINDOW - 1))
                        childTab[pendingLt] = childTab[node]
                        childTab[pendingGt] = childTab[node + 1]
                        return out
                    }
                }
            }
            val node = 2 * (curNode and (MF_WINDOW - 1))
            if (u8(curNode + len) < u8(cur + len)) {
                childTab[pendingLt] = curNode
                pendingLt = node + 1
                curNode = childTab[pendingLt]
                bestLtLen = len
                if (bestGtLen < len) len = bestGtLen
            } else {
                childTab[pendingGt] = curNode
                pendingGt = node
                curNode = childTab[pendingGt]
                bestGtLen = len
                if (bestLtLen < len) len = bestLtLen
            }
            if (curNode <= cutoff || --depthRemaining == 0) {
                childTab[pendingLt] = INITVAL
                childTab[pendingGt] = INITVAL
                return out
            }
        }
    }

    /* Block split statistics. */

    private fun initStats() {
        newObservations.fill(0)
        observations.fill(0)
        numNewObservations = 0
        numObservations = 0
        newMatchLenFreqs.fill(0)
        matchLenFreqs.fill(0)
    }

    /** `observe_literal`: count a literal by its top two and lowest bits. */
    private fun observeLiteral(lit: Int) {
        newObservations[((lit ushr 5) and 0x6) or (lit and 1)]++
        numNewObservations++
    }

    /** `observe_match`: count a match as short or long (9 bytes or more). */
    private fun observeMatch(length: Int) {
        newObservations[NUM_LITERAL_OBSERVATION_TYPES + (if (length >= 9) 1 else 0)]++
        numNewObservations++
    }

    /** `merge_new_observations`. */
    private fun mergeNewObservations() {
        for (i in 0 until NUM_OBSERVATION_TYPES) {
            observations[i] += newObservations[i]
            newObservations[i] = 0
        }
        numObservations += numNewObservations
        numNewObservations = 0
    }

    /** `do_end_block_check`, in libdeflate's 32-bit unsigned arithmetic. */
    private fun doEndBlockCheck(blockLength: Int): Boolean {
        if (numObservations > 0) {
            var totalDelta = 0L
            for (i in 0 until NUM_OBSERVATION_TYPES) {
                val expected = (observations[i].toLong() * numNewObservations) and 0xFFFFFFFFL
                val actual = (newObservations[i].toLong() * numObservations) and 0xFFFFFFFFL
                totalDelta += if (actual > expected) actual - expected else expected - actual
            }
            totalDelta = totalDelta and 0xFFFFFFFFL
            val numItems = numObservations + numNewObservations
            var cutoff = ((numNewObservations.toLong() * 200 / 512) * numObservations) and 0xFFFFFFFFL
            if (blockLength < 10000 && numItems < 8192) cutoff = (cutoff + cutoff * (8192 - numItems) / 8192) and 0xFFFFFFFFL
            if (((totalDelta + (blockLength / 4096).toLong() * numObservations) and 0xFFFFFFFFL) >= cutoff) return true
        }
        mergeNewObservations()
        return false
    }

    /** `ready_to_check_block`: 512 new observations and at least 5,000 bytes on both sides. */
    private fun readyToCheckBlock(blockBegin: Int, inNext: Int, inEnd: Int): Boolean =
        numNewObservations >= NUM_OBSERVATIONS_PER_BLOCK_CHECK && inNext - blockBegin >= MIN_BLOCK_LENGTH && inEnd - inNext >= MIN_BLOCK_LENGTH

    /** `deflate_near_optimal_merge_stats`. */
    private fun mergeStats() {
        mergeNewObservations()
        for (i in 0..MAX_MATCH_LEN) {
            matchLenFreqs[i] += newMatchLenFreqs[i]
            newMatchLenFreqs[i] = 0
        }
    }

    /** `deflate_near_optimal_save_stats`: keep the finished block's observations for [adjustCosts]. */
    private fun saveStats() {
        observations.copyInto(prevObservations)
        prevNumObservations = numObservations
    }

    /** `deflate_near_optimal_clear_old_stats`. */
    private fun clearOldStats() {
        observations.fill(0)
        numObservations = 0
        matchLenFreqs.fill(0)
    }

    /** `choose_min_match_len`: a longer minimum match when few distinct literals are used. */
    private fun chooseMinMatchLen(numUsedLiterals: Int, maxSearchDepth: Int): Int {
        if (numUsedLiterals >= MIN_LENS.size) return 3
        var minLen = MIN_LENS[numUsedLiterals]
        if (maxSearchDepth < 16) {
            minLen = when {
                maxSearchDepth < 5 -> minOf(minLen, 4)
                maxSearchDepth < 10 -> minOf(minLen, 5)
                else -> minOf(minLen, 7)
            }
        }
        return minLen
    }

    /** `calculate_min_match_len` over the first 4 KiB of the block. */
    private fun calculateMinMatchLen(from: Int, length: Int): Int {
        if (length < 512) return MIN_MATCH_LEN
        val used = BooleanArray(256)
        for (i in from until from + minOf(length, 4096)) used[u8(i)] = true
        var n = 0
        for (u in used) if (u) n++
        return chooseMinMatchLen(n, maxSearchDepth)
    }

    /* Huffman header and costs. */

    /** `deflate_compute_precode_items` over `allLens[0, numLens)`. */
    private fun computePrecodeItems(numLens: Int): Int {
        precodeFreqs.fill(0)
        var items = 0
        var runStart = 0
        do {
            val len = allLens[runStart]
            var runEnd = runStart
            do {
                runEnd++
            } while (runEnd != numLens && len == allLens[runEnd])
            if (len == 0) {
                while (runEnd - runStart >= 11) {
                    val extra = minOf(runEnd - runStart - 11, 0x7F)
                    precodeFreqs[18]++
                    precodeItems[items++] = 18 or (extra shl 5)
                    runStart += 11 + extra
                }
                if (runEnd - runStart >= 3) {
                    val extra = minOf(runEnd - runStart - 3, 0x7)
                    precodeFreqs[17]++
                    precodeItems[items++] = 17 or (extra shl 5)
                    runStart += 3 + extra
                }
            } else if (runEnd - runStart >= 4) {
                precodeFreqs[len]++
                precodeItems[items++] = len
                runStart++
                do {
                    val extra = minOf(runEnd - runStart - 3, 0x3)
                    precodeFreqs[16]++
                    precodeItems[items++] = 16 or (extra shl 5)
                    runStart += 3 + extra
                } while (runEnd - runStart >= 3)
            }
            while (runStart != runEnd) {
                precodeFreqs[len]++
                precodeItems[items++] = len
                runStart++
            }
        } while (runStart != numLens)
        return items
    }

    /** `deflate_precompute_huffman_header` for [codes]. */
    private fun precomputeHuffmanHeader() {
        numLitlenSyms = NUM_LITLEN_SYMS
        while (numLitlenSyms > 257 && codes.litlenLens[numLitlenSyms - 1] == 0) numLitlenSyms--
        numOffsetSyms = NUM_OFFSET_SYMS
        while (numOffsetSyms > 1 && codes.offsetLens[numOffsetSyms - 1] == 0) numOffsetSyms--
        codes.litlenLens.copyInto(allLens, 0, 0, numLitlenSyms)
        codes.offsetLens.copyInto(allLens, numLitlenSyms, 0, numOffsetSyms)
        numPrecodeItems = computePrecodeItems(numLitlenSyms + numOffsetSyms)
        LibdeflateHuffman.makeCode(NUM_PRECODE_SYMS, 7, precodeFreqs, precodeLens, precodeCodewords)
        numExplicitLens = NUM_PRECODE_SYMS
        while (numExplicitLens > 4 && precodeLens[PRECODE_LENS_PERMUTATION[numExplicitLens - 1]] == 0) numExplicitLens--
    }

    /** `deflate_compute_true_cost`: bits of a dynamic block for the current frequencies and codes. */
    private fun computeTrueCost(): Long {
        var cost = 0L
        precomputeHuffmanHeader()
        for (i in numLitlenSyms until NUM_LITLEN_SYMS) codes.litlenLens[i] = 0
        cost += 5 + 5 + 4 + 3 * numExplicitLens
        for (sym in 0 until NUM_PRECODE_SYMS) cost += precodeFreqs[sym].toLong() * (precodeLens[sym] + EXTRA_PRECODE_BITS[sym])
        for (sym in 0 until FIRST_LEN_SYM) cost += litlenFreqs[sym].toLong() * codes.litlenLens[sym]
        for (slot in 0 until 29) {
            val sym = FIRST_LEN_SYM + slot
            cost += litlenFreqs[sym].toLong() * (codes.litlenLens[sym] + EXTRA_LENGTH_BITS[slot])
        }
        for (sym in 0 until 30) cost += offsetFreqs[sym].toLong() * (codes.offsetLens[sym] + EXTRA_OFFSET_BITS[sym])
        return cost
    }

    /** `deflate_reset_symbol_frequencies`. */
    private fun resetFreqs() {
        litlenFreqs.fill(0)
        offsetFreqs.fill(0)
    }

    /** `deflate_choose_all_literals`: frequencies and codes for a literals-only block. */
    private fun chooseAllLiterals(blockBegin: Int, blockLength: Int) {
        resetFreqs()
        for (i in blockBegin until blockBegin + blockLength) litlenFreqs[u8(i)]++
        litlenFreqs[END_OF_BLOCK]++
        codes.make(litlenFreqs, offsetFreqs)
    }

    /** `deflate_set_costs_from_codes`. */
    private fun setCostsFromCodes(litlenLens: IntArray, offsetLens: IntArray) {
        for (i in 0 until 256) literalCost[i] = (if (litlenLens[i] != 0) litlenLens[i] else LITERAL_NOSTAT_BITS) * BIT_COST
        for (i in MIN_MATCH_LEN..MAX_MATCH_LEN) {
            val slot = LENGTH_SLOT[i]
            val sym = FIRST_LEN_SYM + slot
            val bits = (if (litlenLens[sym] != 0) litlenLens[sym] else LENGTH_NOSTAT_BITS) + EXTRA_LENGTH_BITS[slot]
            lengthCost[i] = bits * BIT_COST
        }
        for (i in 0 until 30) {
            val bits = (if (offsetLens[i] != 0) offsetLens[i] else OFFSET_NOSTAT_BITS) + EXTRA_OFFSET_BITS[i]
            offsetSlotCost[i] = bits * BIT_COST
        }
    }

    /** Copy the cost model to the saved one (`costs_saved = costs`). */
    private fun saveCosts() {
        literalCost.copyInto(savedLiteralCost)
        lengthCost.copyInto(savedLengthCost)
        offsetSlotCost.copyInto(savedOffsetSlotCost)
    }

    /** Copy the saved cost model back (`costs = costs_saved`). */
    private fun restoreCosts() {
        savedLiteralCost.copyInto(literalCost)
        savedLengthCost.copyInto(lengthCost)
        savedOffsetSlotCost.copyInto(offsetSlotCost)
    }

    private var defaultLitCost = 0
    private var defaultLenSymCost = 0

    /** `deflate_choose_default_litlen_costs`. */
    private fun chooseDefaultLitlenCosts(blockBegin: Int, blockLength: Int) {
        var numUsedLiterals = 0
        var literalFreq = blockLength.toLong()
        for (i in 0 until 256) litlenFreqs[i] = 0
        val cutoff = literalFreq ushr 11
        for (i in blockBegin until blockBegin + blockLength) litlenFreqs[u8(i)]++
        for (i in 0 until 256) if (litlenFreqs[i] > cutoff) numUsedLiterals++
        if (numUsedLiterals == 0) numUsedLiterals = 1
        var matchFreq = 0L
        for (i in chooseMinMatchLen(numUsedLiterals, maxSearchDepth)..MAX_MATCH_LEN) {
            matchFreq += matchLenFreqs[i]
            literalFreq -= i.toLong() * matchLenFreqs[i]
        }
        if (literalFreq < 0) literalFreq = 0
        val i = when {
            matchFreq > literalFreq -> 2
            matchFreq * 4 > literalFreq -> 1
            else -> 0
        }
        defaultLitCost = DEFAULT_LIT_COSTS[i][numUsedLiterals]
        defaultLenSymCost = DEFAULT_LEN_SYM_COSTS[i]
    }

    /** `deflate_default_length_cost`. */
    private fun defaultLengthCost(len: Int): Int = defaultLenSymCost + EXTRA_LENGTH_BITS[LENGTH_SLOT[len]] * BIT_COST

    /** `deflate_default_offset_slot_cost`: every offset symbol taken as equally likely, about 4.9 bits. */
    private fun defaultOffsetSlotCost(slot: Int): Int = 4 * BIT_COST + (907 * BIT_COST) / 1000 + EXTRA_OFFSET_BITS[slot] * BIT_COST

    /** `deflate_set_default_costs`. */
    private fun setDefaultCosts() {
        for (i in 0 until 256) literalCost[i] = defaultLitCost
        for (i in MIN_MATCH_LEN..MAX_MATCH_LEN) lengthCost[i] = defaultLengthCost(i)
        for (i in 0 until 30) offsetSlotCost[i] = defaultOffsetSlotCost(i)
    }

    /** `deflate_adjust_cost`: mix [cost] with [default], weighted by [change] from 0 (keep) to 3 (mostly default). */
    private fun adjustCost(cost: Int, default: Int, change: Int): Int = when (change) {
        0 -> (default + 3 * cost) / 4
        1 -> (default + cost) / 2
        2 -> (5 * default + 3 * cost) / 8
        else -> (3 * default + cost) / 4
    }

    /** `deflate_adjust_costs_impl`. */
    private fun adjustCostsImpl(change: Int) {
        for (i in 0 until 256) literalCost[i] = adjustCost(literalCost[i], defaultLitCost, change)
        for (i in MIN_MATCH_LEN..MAX_MATCH_LEN) lengthCost[i] = adjustCost(lengthCost[i], defaultLengthCost(i), change)
        for (i in 0 until 30) offsetSlotCost[i] = adjustCost(offsetSlotCost[i], defaultOffsetSlotCost(i), change)
    }

    /** `deflate_adjust_costs`: mix the previous block's costs with the defaults by how much the statistics changed. */
    private fun adjustCosts() {
        var totalDelta = 0L
        for (i in 0 until NUM_OBSERVATION_TYPES) {
            val prev = prevObservations[i].toLong() * numObservations
            val cur = observations[i].toLong() * prevNumObservations
            totalDelta += if (prev > cur) prev - cur else cur - prev
        }
        val cutoff = prevNumObservations.toLong() * numObservations * 200 / 512
        when {
            totalDelta > 3 * cutoff -> setDefaultCosts()
            4 * totalDelta > 9 * cutoff -> adjustCostsImpl(3)
            2 * totalDelta > 3 * cutoff -> adjustCostsImpl(2)
            2 * totalDelta > cutoff -> adjustCostsImpl(1)
            else -> adjustCostsImpl(0)
        }
    }

    /** `deflate_set_initial_costs`: defaults for the first block, else mixed with the previous block's costs. */
    private fun setInitialCosts(blockBegin: Int, blockLength: Int, isFirstBlock: Boolean) {
        chooseDefaultLitlenCosts(blockBegin, blockLength)
        if (isFirstBlock) setDefaultCosts() else adjustCosts()
    }

    /** `deflate_find_min_cost_path` over the cache entries ending at [cacheEnd], then the path's frequencies and codes. */
    private fun findMinCostPath(blockLength: Int, cacheEnd: Int) {
        var cache = cacheEnd
        var node = blockLength
        costToEnd[node] = 0
        do {
            node--
            cache--
            val header = matchCache[cache]
            val numMatches = header and 0xFFFF
            val literal = header ushr 16
            var best = literalCost[literal] + costToEnd[node + 1]
            var bestItem = (literal shl OPTIMUM_OFFSET_SHIFT) or 1
            if (numMatches != 0) {
                var m = cache - numMatches
                var len = MIN_MATCH_LEN
                do {
                    val match = matchCache[m]
                    val offset = match ushr 16
                    val matchLength = match and 0xFFFF
                    val offsetCost = offsetSlotCost[OFFSET_SLOT_FULL[offset]]
                    do {
                        val cost = offsetCost + lengthCost[len] + costToEnd[node + len]
                        if (cost < best) {
                            best = cost
                            bestItem = len or (offset shl OPTIMUM_OFFSET_SHIFT)
                        }
                    } while (++len <= matchLength)
                } while (++m != cache)
                cache -= numMatches
            }
            costToEnd[node] = best
            item[node] = bestItem
        } while (node != 0)

        resetFreqs()
        var i = 0
        while (i != blockLength) {
            val length = item[i] and OPTIMUM_LEN_MASK
            val offset = item[i] ushr OPTIMUM_OFFSET_SHIFT
            if (length == 1) {
                litlenFreqs[offset]++
            } else {
                litlenFreqs[FIRST_LEN_SYM + LENGTH_SLOT[length]]++
                offsetFreqs[OFFSET_SLOT_FULL[offset]]++
            }
            i += length
        }
        litlenFreqs[END_OF_BLOCK]++
        codes.make(litlenFreqs, offsetFreqs)
    }

    /** `deflate_optimize_and_flush_block`; returns whether only literals were used. */
    private fun optimizeAndFlushBlock(blockBegin: Int, blockLength: Int, cacheEnd: Int, isFirstBlock: Boolean, isFinalBlock: Boolean): Boolean {
        var numPassesRemaining = maxOptimPasses
        var bestTrueCost = 0xFFFFFFFFL
        var trueCost: Long
        var staticCost = 0xFFFFFFFFL

        chooseAllLiterals(blockBegin, blockLength)
        val onlyLitsCost = computeTrueCost()

        for (i in blockLength..minOf(blockLength - 1 + MAX_MATCH_LEN, nodeCount - 1)) costToEnd[i] = UNREACHABLE

        if (blockLength <= maxLenToOptimizeStaticBlock) {
            saveCosts()
            setCostsFromCodes(STATIC_CODES.litlenLens, STATIC_CODES.offsetLens)
            findMinCostPath(blockLength, cacheEnd)
            staticCost = (costToEnd[0] / BIT_COST).toLong() + 7
            restoreCosts()
        }

        setInitialCosts(blockBegin, blockLength, isFirstBlock)

        do {
            findMinCostPath(blockLength, cacheEnd)
            trueCost = computeTrueCost()
            if (trueCost + minImprovementToContinue > bestTrueCost) break
            bestTrueCost = trueCost
            saveCosts()
            setCostsFromCodes(codes.litlenLens, codes.offsetLens)
        } while (--numPassesRemaining != 0)

        var onlyLiterals = false
        if (minOf(onlyLitsCost, staticCost) < bestTrueCost) {
            if (onlyLitsCost < staticCost) {
                chooseAllLiterals(blockBegin, blockLength)
                setCostsFromCodes(codes.litlenLens, codes.offsetLens)
                onlyLiterals = true
            } else {
                setCostsFromCodes(STATIC_CODES.litlenLens, STATIC_CODES.offsetLens)
                findMinCostPath(blockLength, cacheEnd)
            }
        } else if (trueCost >= bestTrueCost + minBitsToUseNonfinalPath) {
            restoreCosts()
            findMinCostPath(blockLength, cacheEnd)
            setCostsFromCodes(codes.litlenLens, codes.offsetLens)
        }
        flushBlock(blockBegin, blockLength, onlyLiterals, isFinalBlock)
        return onlyLiterals
    }

    /** `deflate_flush_block`: write the block as the cheapest of dynamic, static and stored. */
    private fun flushBlock(blockBegin: Int, blockLength: Int, onlyLiterals: Boolean, isFinalBlock: Boolean) {
        var dynamicCost = 3L
        var staticCost = 3L
        var uncompressedCost = 3L
        precomputeHuffmanHeader()
        dynamicCost += 5 + 5 + 4 + 3 * numExplicitLens
        for (sym in 0 until NUM_PRECODE_SYMS) dynamicCost += precodeFreqs[sym].toLong() * (EXTRA_PRECODE_BITS[sym] + precodeLens[sym])
        for (sym in 0 until 144) {
            dynamicCost += litlenFreqs[sym].toLong() * codes.litlenLens[sym]
            staticCost += litlenFreqs[sym].toLong() * 8
        }
        for (sym in 144 until 256) {
            dynamicCost += litlenFreqs[sym].toLong() * codes.litlenLens[sym]
            staticCost += litlenFreqs[sym].toLong() * 9
        }
        dynamicCost += codes.litlenLens[END_OF_BLOCK]
        staticCost += 7
        for (slot in 0 until 29) {
            val sym = FIRST_LEN_SYM + slot
            val extra = EXTRA_LENGTH_BITS[slot]
            dynamicCost += litlenFreqs[sym].toLong() * (extra + codes.litlenLens[sym])
            staticCost += litlenFreqs[sym].toLong() * (extra + STATIC_CODES.litlenLens[sym])
        }
        for (sym in 0 until 30) {
            val extra = EXTRA_OFFSET_BITS[sym]
            dynamicCost += offsetFreqs[sym].toLong() * (extra + codes.offsetLens[sym])
            staticCost += offsetFreqs[sym].toLong() * (extra + 5)
        }
        uncompressedCost += ((-(os.bitCount + 3)) and 7) + 32 + 40L * ((blockLength + 65534) / 65535 - 1) + 8L * blockLength

        val bestCost = minOf(dynamicCost, minOf(staticCost, uncompressedCost))
        if (bestCost == uncompressedCost) {
            os.writeStored(data, blockBegin, blockBegin + blockLength, isFinalBlock)
            return
        }
        val use: DeflateCodes
        if (bestCost == staticCost) {
            use = STATIC_CODES
            os.writeBits(if (isFinalBlock) 1 else 0, 1)
            os.writeBits(1, 2)
        } else {
            use = codes
            os.writeBits(if (isFinalBlock) 1 else 0, 1)
            os.writeBits(2, 2)
            os.writeBits(numLitlenSyms - 257, 5)
            os.writeBits(numOffsetSyms - 1, 5)
            os.writeBits(numExplicitLens - 4, 4)
            for (i in 0 until numExplicitLens) os.writeBits(precodeLens[PRECODE_LENS_PERMUTATION[i]], 3)
            for (i in 0 until numPrecodeItems) {
                val precodeItem = precodeItems[i]
                val sym = precodeItem and 0x1F
                os.writeBits(precodeCodewords[sym], precodeLens[sym])
                os.writeBits(precodeItem ushr 5, EXTRA_PRECODE_BITS[sym])
            }
        }
        if (onlyLiterals) {
            for (i in blockBegin until blockBegin + blockLength) {
                val lit = u8(i)
                os.writeBits(use.litlenCodewords[lit], use.litlenLens[lit])
            }
        } else {
            var i = 0
            while (i != blockLength) {
                val length = item[i] and OPTIMUM_LEN_MASK
                val offset = item[i] ushr OPTIMUM_OFFSET_SHIFT
                if (length == 1) {
                    os.writeBits(use.litlenCodewords[offset], use.litlenLens[offset])
                } else {
                    val slot = LENGTH_SLOT[length]
                    val sym = FIRST_LEN_SYM + slot
                    os.writeBits(use.litlenCodewords[sym], use.litlenLens[sym])
                    os.writeBits(length - LENGTH_SLOT_BASE[slot], EXTRA_LENGTH_BITS[slot])
                    val offsetSlot = OFFSET_SLOT_FULL[offset]
                    os.writeBits(use.offsetCodewords[offsetSlot], use.offsetLens[offsetSlot])
                    os.writeBits(offset - OFFSET_SLOT_BASE[offsetSlot], EXTRA_OFFSET_BITS[offsetSlot])
                }
                i += length
            }
        }
        os.writeBits(use.litlenCodewords[END_OF_BLOCK], use.litlenLens[END_OF_BLOCK])
    }

    /** Run the match finder over the dictionary without recording matches, so the input can match into it. */
    private fun primeDictionary() {
        for (p in 0 until start) {
            adjustMaxAndNiceLen(data.size - p)
            if (maxLen >= REQUIRED_NBYTES) advanceOneByte(p, niceLen, niceLen, false, 0)
        }
    }

    /** `deflate_compress_near_optimal` over the whole input. */
    fun compress() {
        val inEnd = data.size
        var inNext = start
        var blockBegin = start
        var cachePos = 0
        var prevBlockUsedOnlyLiterals = false
        primeDictionary()
        initStats()
        do {
            val maxBlockEnd = if (inEnd - blockBegin < SOFT_MAX_BLOCK_LENGTH + MIN_BLOCK_LENGTH) inEnd else blockBegin + SOFT_MAX_BLOCK_LENGTH
            var prevEndBlockCheck = -1
            var changeDetected = false
            var nextObservation = inNext
            val minLen = if (prevBlockUsedOnlyLiterals) MAX_MATCH_LEN + 1 else calculateMinMatchLen(blockBegin, maxBlockEnd - blockBegin)
            while (true) {
                val matchesStart = cachePos
                var bestLen = 0
                adjustMaxAndNiceLen(inEnd - inNext)
                if (maxLen >= REQUIRED_NBYTES) {
                    cachePos = advanceOneByte(inNext, maxLen, niceLen, true, matchesStart)
                    if (cachePos > matchesStart) bestLen = matchCache[cachePos - 1] and 0xFFFF
                }
                if (inNext >= nextObservation) {
                    if (bestLen >= minLen) {
                        observeMatch(bestLen)
                        nextObservation = inNext + bestLen
                        newMatchLenFreqs[bestLen]++
                    } else {
                        observeLiteral(u8(inNext))
                        nextObservation = inNext + 1
                    }
                }
                matchCache[cachePos] = (cachePos - matchesStart) or (u8(inNext) shl 16)
                inNext++
                cachePos++
                if (bestLen >= MIN_MATCH_LEN && bestLen >= niceLen) {
                    bestLen--
                    do {
                        adjustMaxAndNiceLen(inEnd - inNext)
                        if (maxLen >= REQUIRED_NBYTES) advanceOneByte(inNext, niceLen, niceLen, false, 0)
                        matchCache[cachePos] = u8(inNext) shl 16
                        inNext++
                        cachePos++
                    } while (--bestLen != 0)
                }
                if (inNext >= maxBlockEnd) break
                if (cachePos >= MATCH_CACHE_LENGTH) break
                if (!readyToCheckBlock(blockBegin, inNext, inEnd)) continue
                if (doEndBlockCheck(inNext - blockBegin)) {
                    changeDetected = true
                    break
                }
                mergeStats()
                prevEndBlockCheck = inNext
            }
            if (changeDetected && prevEndBlockCheck != -1) {
                val origCachePos = cachePos
                val blockEnd = prevEndBlockCheck
                val blockLength = blockEnd - blockBegin
                var rewind = inNext - blockEnd
                do {
                    cachePos--
                    cachePos -= matchCache[cachePos] and 0xFFFF
                } while (--rewind != 0)
                val rewound = origCachePos - cachePos
                prevBlockUsedOnlyLiterals = optimizeAndFlushBlock(blockBegin, blockLength, cachePos, blockBegin == start, false)
                matchCache.copyInto(matchCache, 0, cachePos, origCachePos)
                cachePos = rewound
                saveStats()
                clearOldStats()
                blockBegin = blockEnd
            } else {
                val blockLength = inNext - blockBegin
                mergeStats()
                prevBlockUsedOnlyLiterals = optimizeAndFlushBlock(blockBegin, blockLength, cachePos, blockBegin == start, final && inNext == inEnd)
                cachePos = 0
                saveStats()
                initStats()
                blockBegin = inNext
            }
        } while (inNext != inEnd)
    }
}
