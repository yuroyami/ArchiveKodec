/*
 * Ported from Zopfli (deflate.c, blocksplitter.c, katajainen.c, tree.c).
 *
 * Copyright 2011 Google Inc. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 *
 * Changed from the original: translated to Kotlin; output may end with a sync flush instead of
 * a final block, and the input may follow a dictionary.
 */

package io.github.yuroyami.archivekodec.codec.deflate

private const val ZOPFLI_MASTER_BLOCK_SIZE = 1_000_000
private const val BLOCK_SPLITTING_MAX = 15

/**
 * Encode `data[start, data.size)` with Zopfli (ZopfliDeflate, dynamic blocks, block splitting,
 * [iterations] squeezes per block, master blocks of 1,000,000 bytes); `data[0, start)` is a
 * dictionary. Matches reach at most [window] - 1 bytes back. With [final] false the stream ends
 * with a sync flush instead of a final block.
 */
internal fun zopfliDeflate(data: ByteArray, start: Int, iterations: Int, window: Int, final: Boolean): ByteArray {
    val out = DeflateBitWriter(data.size - start + 64)
    val z = ZopfliEncoder(data, iterations, window, out)
    var i = start
    do {
        val masterFinal = i.toLong() + ZOPFLI_MASTER_BLOCK_SIZE >= data.size
        val size = if (masterFinal) data.size - i else ZOPFLI_MASTER_BLOCK_SIZE
        if (size > 0 || final) z.deflatePart(final && masterFinal, i, i + size)
        i += size
    } while (i < data.size)
    if (!final) out.writeStored(data, data.size, data.size, final = false)
    return out.toByteArray()
}

/** `ZopfliLengthLimitedCodeLengths`: Katajainen, Moffat and Turpin's boundary package-merge, ported from Zopfli. */
internal fun zopfliLengthLimitedCodeLengths(frequencies: IntArray, n: Int, maxBits: Int, bitLengths: IntArray) {
    for (i in 0 until n) bitLengths[i] = 0
    var numSymbols = 0
    val leafKeys = LongArray(n)
    for (i in 0 until n) if (frequencies[i] != 0) leafKeys[numSymbols++] = (frequencies[i].toLong() shl 9) or i.toLong()
    if (numSymbols == 0) return
    if (numSymbols == 1) {
        bitLengths[(leafKeys[0] and 511).toInt()] = 1
        return
    }
    if (numSymbols == 2) {
        bitLengths[(leafKeys[0] and 511).toInt()]++
        bitLengths[(leafKeys[1] and 511).toInt()]++
        return
    }
    leafKeys.sort(0, numSymbols)
    PackageMerge(leafKeys, numSymbols, if (numSymbols - 1 < maxBits) numSymbols - 1 else maxBits).run(bitLengths)
}

/** Zopfli's chains of `Node`s in katajainen.c, as parallel arrays indexed by node; -1 is a null tail. */
private class PackageMerge(leafKeys: LongArray, private val numSymbols: Int, private val maxBits: Int) {
    private val leafWeight = LongArray(numSymbols) { leafKeys[it] ushr 9 }
    private val leafSymbol = IntArray(numSymbols) { (leafKeys[it] and 511).toInt() }
    private val weight = LongArray(maxBits * 2 * numSymbols)
    private val tail = IntArray(maxBits * 2 * numSymbols)
    private val count = IntArray(maxBits * 2 * numSymbols)
    private var next = 0

    /** `lists[i][0]` at `2 * i` and `lists[i][1]` at `2 * i + 1`. */
    private val lists = IntArray(maxBits * 2)

    /** `InitNode`. */
    private fun initNode(w: Long, c: Int, t: Int, node: Int) {
        weight[node] = w
        count[node] = c
        tail[node] = t
    }

    /** `BoundaryPM`. */
    private fun boundaryPm(index: Int) {
        val lastCount = count[lists[2 * index + 1]]
        if (index == 0 && lastCount >= numSymbols) return
        val newChain = next++
        val oldChain = lists[2 * index + 1]
        lists[2 * index] = oldChain
        lists[2 * index + 1] = newChain
        if (index == 0) {
            initNode(leafWeight[lastCount], lastCount + 1, -1, newChain)
        } else {
            val sum = weight[lists[2 * (index - 1)]] + weight[lists[2 * (index - 1) + 1]]
            if (lastCount < numSymbols && sum > leafWeight[lastCount]) {
                initNode(leafWeight[lastCount], lastCount + 1, tail[oldChain], newChain)
            } else {
                initNode(sum, lastCount, lists[2 * (index - 1) + 1], newChain)
                boundaryPm(index - 1)
                boundaryPm(index - 1)
            }
        }
    }

    /** `InitLists`, the package-merge runs, `BoundaryPMFinal` and `ExtractBitLengths`. */
    fun run(bitLengths: IntArray) {
        val node0 = next++
        val node1 = next++
        initNode(leafWeight[0], 1, -1, node0)
        initNode(leafWeight[1], 2, -1, node1)
        for (i in 0 until maxBits) {
            lists[2 * i] = node0
            lists[2 * i + 1] = node1
        }
        val runs = 2 * numSymbols - 4
        for (i in 0 until runs - 1) boundaryPm(maxBits - 1)

        val index = maxBits - 1
        val lastCount = count[lists[2 * index + 1]]
        val sum = weight[lists[2 * (index - 1)]] + weight[lists[2 * (index - 1) + 1]]
        if (lastCount < numSymbols && sum > leafWeight[lastCount]) {
            val newChain = next
            val oldChain = tail[lists[2 * index + 1]]
            lists[2 * index + 1] = newChain
            count[newChain] = lastCount + 1
            tail[newChain] = oldChain
        } else {
            tail[lists[2 * index + 1]] = lists[2 * (index - 1) + 1]
        }

        val counts = IntArray(16)
        var end = 16
        var node = lists[2 * index + 1]
        while (node != -1) {
            counts[--end] = count[node]
            node = tail[node]
        }
        var ptr = 15
        var value = 1
        var v = counts[15]
        while (ptr >= end) {
            while (v > counts[ptr - 1]) {
                bitLengths[leafSymbol[v - 1]] = value
                v--
            }
            ptr--
            value++
        }
    }
}

/** `ZopfliLengthsToSymbols`: canonical codes from code lengths, most significant bit first. */
internal fun zopfliLengthsToSymbols(lengths: IntArray, n: Int, maxBits: Int, symbols: IntArray) {
    val blCount = IntArray(maxBits + 1)
    val nextCode = IntArray(maxBits + 1)
    for (i in 0 until n) symbols[i] = 0
    for (i in 0 until n) blCount[lengths[i]]++
    var code = 0
    blCount[0] = 0
    for (bits in 1..maxBits) {
        code = (code + blCount[bits - 1]) shl 1
        nextCode[bits] = code
    }
    for (i in 0 until n) {
        val len = lengths[i]
        if (len != 0) symbols[i] = nextCode[len]++
    }
}

private val CL_ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)

/** `PatchDistanceCodesForBuggyDecoders`: at least two distance codes. */
private fun patchDistanceCodes(dLengths: IntArray) {
    var numDistCodes = 0
    for (i in 0 until 30) {
        if (dLengths[i] != 0) numDistCodes++
        if (numDistCodes >= 2) return
    }
    if (numDistCodes == 0) {
        dLengths[0] = 1
        dLengths[1] = 1
    } else if (numDistCodes == 1) {
        dLengths[if (dLengths[0] != 0) 1 else 0] = 1
    }
}

/** `EncodeTree`: the bits of the dynamic tree header with the given run-length codes; written to [out] when it is not null. */
private fun encodeTree(llLengths: IntArray, dLengths: IntArray, use16: Boolean, use17: Boolean, use18: Boolean, out: DeflateBitWriter?): Long {
    var hlit = 29
    var hdist = 29
    val clCounts = IntArray(19)
    val clcl = IntArray(19)
    val clSymbols = IntArray(19)
    val sizeOnly = out == null
    var rle: IntArray? = null
    var rleBits: IntArray? = null
    var rleSize = 0
    if (!sizeOnly) {
        rle = IntArray(ZOPFLI_NUM_LL + ZOPFLI_NUM_D)
        rleBits = IntArray(ZOPFLI_NUM_LL + ZOPFLI_NUM_D)
    }
    /** Append a run-length symbol and its extra bits when writing. */
    fun emit(symbol: Int, bits: Int) {
        if (rle != null) {
            rle[rleSize] = symbol
            rleBits!![rleSize] = bits
            rleSize++
        }
    }
    while (hlit > 0 && llLengths[257 + hlit - 1] == 0) hlit--
    while (hdist > 0 && dLengths[1 + hdist - 1] == 0) hdist--
    val hlit2 = hlit + 257
    val lldTotal = hlit2 + hdist + 1
    var i = 0
    while (i < lldTotal) {
        val symbol = if (i < hlit2) llLengths[i] else dLengths[i - hlit2]
        var count = 1
        if (use16 || (symbol == 0 && (use17 || use18))) {
            var j = i + 1
            while (j < lldTotal && symbol == (if (j < hlit2) llLengths[j] else dLengths[j - hlit2])) {
                count++
                j++
            }
        }
        i += count - 1
        if (symbol == 0 && count >= 3) {
            if (use18) {
                while (count >= 11) {
                    val count2 = if (count > 138) 138 else count
                    emit(18, count2 - 11)
                    clCounts[18]++
                    count -= count2
                }
            }
            if (use17) {
                while (count >= 3) {
                    val count2 = if (count > 10) 10 else count
                    emit(17, count2 - 3)
                    clCounts[17]++
                    count -= count2
                }
            }
        }
        if (use16 && count >= 4) {
            count--
            clCounts[symbol]++
            emit(symbol, 0)
            while (count >= 3) {
                val count2 = if (count > 6) 6 else count
                emit(16, count2 - 3)
                clCounts[16]++
                count -= count2
            }
        }
        clCounts[symbol] += count
        while (count > 0) {
            emit(symbol, 0)
            count--
        }
        i++
    }
    zopfliLengthLimitedCodeLengths(clCounts, 19, 7, clcl)
    if (!sizeOnly) zopfliLengthsToSymbols(clcl, 19, 7, clSymbols)
    var hclen = 15
    while (hclen > 0 && clCounts[CL_ORDER[hclen + 4 - 1]] == 0) hclen--
    if (out != null) {
        out.writeBits(hlit, 5)
        out.writeBits(hdist, 5)
        out.writeBits(hclen, 4)
        for (k in 0 until hclen + 4) out.writeBits(clcl[CL_ORDER[k]], 3)
        for (k in 0 until rleSize) {
            val sym = rle!![k]
            out.writeHuffman(clSymbols[sym], clcl[sym])
            when (sym) {
                16 -> out.writeBits(rleBits!![k], 2)
                17 -> out.writeBits(rleBits!![k], 3)
                18 -> out.writeBits(rleBits!![k], 7)
            }
        }
    }
    var result = 14L
    result += (hclen + 4) * 3
    for (k in 0 until 19) result += clcl[k].toLong() * clCounts[k]
    result += clCounts[16] * 2L
    result += clCounts[17] * 3L
    result += clCounts[18] * 7L
    return result
}

/** `CalculateTreeSize`: the smallest tree header over the eight run-length code choices. */
private fun calculateTreeSize(llLengths: IntArray, dLengths: IntArray): Long {
    var result = 0L
    for (i in 0 until 8) {
        val size = encodeTree(llLengths, dLengths, i and 1 != 0, i and 2 != 0, i and 4 != 0, null)
        if (result == 0L || size < result) result = size
    }
    return result
}

/** `AddDynamicTree`. */
private fun addDynamicTree(llLengths: IntArray, dLengths: IntArray, out: DeflateBitWriter) {
    var best = 0
    var bestSize = 0L
    for (i in 0 until 8) {
        val size = encodeTree(llLengths, dLengths, i and 1 != 0, i and 2 != 0, i and 4 != 0, null)
        if (bestSize == 0L || size < bestSize) {
            bestSize = size
            best = i
        }
    }
    encodeTree(llLengths, dLengths, best and 1 != 0, best and 2 != 0, best and 4 != 0, out)
}

/** `GetFixedTree`. */
private fun fixedTree(llLengths: IntArray, dLengths: IntArray) {
    for (i in 0 until 144) llLengths[i] = 8
    for (i in 144 until 256) llLengths[i] = 9
    for (i in 256 until 280) llLengths[i] = 7
    for (i in 280 until 288) llLengths[i] = 8
    for (i in 0 until 32) dLengths[i] = 5
}

/** `CalculateBlockSymbolSizeSmall`. */
private fun blockSymbolSizeSmall(llLengths: IntArray, dLengths: IntArray, lz77: ZopfliLz77Store, lstart: Int, lend: Int): Long {
    var result = 0L
    for (i in lstart until lend) {
        if (lz77.dists[i] == 0) {
            result += llLengths[lz77.litlens[i]]
        } else {
            val ls = zopfliLengthSymbol(lz77.litlens[i])
            val ds = zopfliDistSymbol(lz77.dists[i])
            result += llLengths[ls] + dLengths[ds] + zopfliLengthSymbolExtraBits(ls) + zopfliDistSymbolExtraBits(ds)
        }
    }
    return result + llLengths[256]
}

/** `CalculateBlockSymbolSizeGivenCounts`. */
private fun blockSymbolSizeGivenCounts(
    llCounts: IntArray, dCounts: IntArray, llLengths: IntArray, dLengths: IntArray, lz77: ZopfliLz77Store, lstart: Int, lend: Int,
): Long {
    if (lstart + ZOPFLI_NUM_LL * 3 > lend) return blockSymbolSizeSmall(llLengths, dLengths, lz77, lstart, lend)
    var result = 0L
    for (i in 0 until 256) result += llLengths[i].toLong() * llCounts[i]
    for (i in 257 until 286) result += (llLengths[i] + zopfliLengthSymbolExtraBits(i)).toLong() * llCounts[i]
    for (i in 0 until 30) result += (dLengths[i] + zopfliDistSymbolExtraBits(i)).toLong() * dCounts[i]
    return result + llLengths[256]
}

/** `CalculateBlockSymbolSize`. */
private fun blockSymbolSize(llLengths: IntArray, dLengths: IntArray, lz77: ZopfliLz77Store, lstart: Int, lend: Int): Long {
    if (lstart + ZOPFLI_NUM_LL * 3 > lend) return blockSymbolSizeSmall(llLengths, dLengths, lz77, lstart, lend)
    val ll = IntArray(ZOPFLI_NUM_LL)
    val d = IntArray(ZOPFLI_NUM_D)
    lz77.histogram(lstart, lend, ll, d)
    return blockSymbolSizeGivenCounts(ll, d, llLengths, dLengths, lz77, lstart, lend)
}

/** `OptimizeHuffmanForRle`: smooth [counts] so the tree's run-length coding gets cheaper. */
private fun optimizeHuffmanForRle(lengthIn: Int, counts: IntArray) {
    var length = lengthIn
    while (length >= 0) {
        if (length == 0) return
        if (counts[length - 1] != 0) break
        --length
    }
    val goodForRle = BooleanArray(length)
    var symbol = counts[0]
    var stride = 0
    for (i in 0 until length + 1) {
        if (i == length || counts[i] != symbol) {
            if ((symbol == 0 && stride >= 5) || (symbol != 0 && stride >= 7)) {
                for (k in 0 until stride) goodForRle[i - k - 1] = true
            }
            stride = 1
            if (i != length) symbol = counts[i]
        } else {
            ++stride
        }
    }
    stride = 0
    var limit = counts[0].toLong()
    var sum = 0L
    for (i in 0 until length + 1) {
        if (i == length || goodForRle[i] || kotlin.math.abs(counts[i] - limit) >= 4) {
            if (stride >= 4 || (stride >= 3 && sum == 0L)) {
                var count = ((sum + stride / 2) / stride).toInt()
                if (count < 1) count = 1
                if (sum == 0L) count = 0
                for (k in 0 until stride) counts[i - k - 1] = count
            }
            stride = 0
            sum = 0
            limit = when {
                i < length - 3 -> (counts[i].toLong() + counts[i + 1] + counts[i + 2] + counts[i + 3] + 2) / 4
                i < length -> counts[i].toLong()
                else -> 0
            }
        }
        ++stride
        if (i != length) sum += counts[i]
    }
}

/** `TryOptimizeHuffmanForRle`: keep the RLE-smoothed lengths if they make tree and data smaller; returns their size. */
private fun tryOptimizeHuffmanForRle(
    lz77: ZopfliLz77Store, lstart: Int, lend: Int, llCounts: IntArray, dCounts: IntArray, llLengths: IntArray, dLengths: IntArray,
): Double {
    val treeSize = calculateTreeSize(llLengths, dLengths).toDouble()
    val dataSize = blockSymbolSizeGivenCounts(llCounts, dCounts, llLengths, dLengths, lz77, lstart, lend).toDouble()
    val llCounts2 = llCounts.copyOf()
    val dCounts2 = dCounts.copyOf()
    optimizeHuffmanForRle(ZOPFLI_NUM_LL, llCounts2)
    optimizeHuffmanForRle(ZOPFLI_NUM_D, dCounts2)
    val llLengths2 = IntArray(ZOPFLI_NUM_LL)
    val dLengths2 = IntArray(ZOPFLI_NUM_D)
    zopfliLengthLimitedCodeLengths(llCounts2, ZOPFLI_NUM_LL, 15, llLengths2)
    zopfliLengthLimitedCodeLengths(dCounts2, ZOPFLI_NUM_D, 15, dLengths2)
    patchDistanceCodes(dLengths2)
    val treeSize2 = calculateTreeSize(llLengths2, dLengths2).toDouble()
    val dataSize2 = blockSymbolSizeGivenCounts(llCounts, dCounts, llLengths2, dLengths2, lz77, lstart, lend).toDouble()
    if (treeSize2 + dataSize2 < treeSize + dataSize) {
        llLengths2.copyInto(llLengths)
        dLengths2.copyInto(dLengths)
        return treeSize2 + dataSize2
    }
    return treeSize + dataSize
}

/** `GetDynamicLengths`: code lengths for a dynamic block; returns tree and data bits without the 3-bit header. */
private fun dynamicLengths(lz77: ZopfliLz77Store, lstart: Int, lend: Int, llLengths: IntArray, dLengths: IntArray): Double {
    val llCounts = IntArray(ZOPFLI_NUM_LL)
    val dCounts = IntArray(ZOPFLI_NUM_D)
    lz77.histogram(lstart, lend, llCounts, dCounts)
    llCounts[256] = 1
    zopfliLengthLimitedCodeLengths(llCounts, ZOPFLI_NUM_LL, 15, llLengths)
    zopfliLengthLimitedCodeLengths(dCounts, ZOPFLI_NUM_D, 15, dLengths)
    patchDistanceCodes(dLengths)
    return tryOptimizeHuffmanForRle(lz77, lstart, lend, llCounts, dCounts, llLengths, dLengths)
}

/** `ZopfliCalculateBlockSize`: bits of entries [lstart, lend) as a block of type [btype]. */
internal fun zopfliCalculateBlockSize(lz77: ZopfliLz77Store, lstart: Int, lend: Int, btype: Int): Double {
    if (btype == 0) {
        val length = lz77.byteRange(lstart, lend).toLong()
        val rem = length % 65535
        val blocks = length / 65535 + (if (rem != 0L) 1 else 0)
        return (blocks * 5 * 8 + length * 8).toDouble()
    }
    val llLengths = IntArray(ZOPFLI_NUM_LL)
    val dLengths = IntArray(ZOPFLI_NUM_D)
    var result = 3.0
    if (btype == 1) {
        fixedTree(llLengths, dLengths)
        result += blockSymbolSize(llLengths, dLengths, lz77, lstart, lend)
    } else {
        result += dynamicLengths(lz77, lstart, lend, llLengths, dLengths)
    }
    return result
}

/** `ZopfliCalculateBlockSizeAutoType`. */
private fun calculateBlockSizeAutoType(lz77: ZopfliLz77Store, lstart: Int, lend: Int): Double {
    val uncompressedCost = zopfliCalculateBlockSize(lz77, lstart, lend, 0)
    val fixedCost = if (lz77.size > 1000) uncompressedCost else zopfliCalculateBlockSize(lz77, lstart, lend, 1)
    val dynCost = zopfliCalculateBlockSize(lz77, lstart, lend, 2)
    return if (uncompressedCost < fixedCost && uncompressedCost < dynCost) uncompressedCost
    else if (fixedCost < dynCost) fixedCost else dynCost
}

/** `FindMinimum` over `[start, end)` of the split cost at each entry; returns the index and sets [smallest]. */
private class MinimumFinder(private val lz77: ZopfliLz77Store, private val lstart: Int, private val lend: Int) {
    var smallest = 0.0

    /** `SplitCost`: the cost of the two blocks either side of entry [i]. */
    private fun splitCost(i: Int): Double = calculateBlockSizeAutoType(lz77, lstart, i) + calculateBlockSizeAutoType(lz77, i, lend)

    /** `FindMinimum`: exhaustive below 1024 entries, else a nine-point narrowing search. */
    fun find(startIn: Int, endIn: Int): Int {
        var start = startIn
        var end = endIn
        if (end - start < 1024) {
            var best = ZOPFLI_LARGE_FLOAT
            var result = start
            for (i in start until end) {
                val v = splitCost(i)
                if (v < best) {
                    best = v
                    result = i
                }
            }
            smallest = best
            return result
        }
        val num = 9
        val p = IntArray(num)
        val vp = DoubleArray(num)
        var lastBest = ZOPFLI_LARGE_FLOAT
        var pos = start
        while (true) {
            if (end - start <= num) break
            for (i in 0 until num) {
                p[i] = start + (i + 1) * ((end - start) / (num + 1))
                vp[i] = splitCost(p[i])
            }
            var bestI = 0
            var best = vp[0]
            for (i in 1 until num) {
                if (vp[i] < best) {
                    best = vp[i]
                    bestI = i
                }
            }
            if (best > lastBest) break
            start = if (bestI == 0) start else p[bestI - 1]
            end = if (bestI == num - 1) end else p[bestI + 1]
            pos = p[bestI]
            lastBest = best
        }
        smallest = lastBest
        return pos
    }
}

/** Sorted, growable list of split points (`AddSorted` and the `size_t*` arrays of blocksplitter.c). */
private class SplitPoints {
    var points = IntArray(8)
    var size = 0

    /** Append [value]. */
    fun add(value: Int) {
        if (size == points.size) points = points.copyOf(size * 2)
        points[size++] = value
    }

    /** `AddSorted`. */
    fun addSorted(value: Int) {
        add(value)
        for (i in 0 until size - 1) {
            if (points[i] > value) {
                for (j in size - 1 downTo i + 1) points[j] = points[j - 1]
                points[i] = value
                break
            }
        }
    }
}

/** `ZopfliBlockSplitLZ77`: split points, as entry indices, that lower the estimated cost. */
private fun blockSplitLz77(lz77: ZopfliLz77Store, maxBlocks: Int, splitPoints: SplitPoints) {
    if (lz77.size < 10) return
    val done = BooleanArray(lz77.size)
    var lstart = 0
    var lend = lz77.size
    var numBlocks = 1
    while (true) {
        if (maxBlocks > 0 && numBlocks >= maxBlocks) break
        val finder = MinimumFinder(lz77, lstart, lend)
        val llpos = finder.find(lstart + 1, lend)
        val splitCost = finder.smallest
        val origCost = calculateBlockSizeAutoType(lz77, lstart, lend)
        if (splitCost > origCost || llpos == lstart + 1 || llpos == lend) {
            done[lstart] = true
        } else {
            splitPoints.addSorted(llpos)
            numBlocks++
        }
        // FindLargestSplittableBlock.
        var longest = 0
        var found = false
        for (i in 0..splitPoints.size) {
            val start = if (i == 0) 0 else splitPoints.points[i - 1]
            val end = if (i == splitPoints.size) lz77.size - 1 else splitPoints.points[i]
            if (!done[start] && end - start > longest) {
                lstart = start
                lend = end
                found = true
                longest = end - start
            }
        }
        if (!found) break
        if (lend - lstart < 10) break
    }
}

/** Zopfli's deflate.c driver over one input: block splitting, squeezing and block output. */
private class ZopfliEncoder(private val data: ByteArray, private val iterations: Int, private val window: Int, private val out: DeflateBitWriter) {

    /** `ZopfliBlockSplit`: split points, as input positions, from a greedy LZ77 of `data[instart, inend)`. */
    private fun blockSplit(instart: Int, inend: Int, maxBlocks: Int, splitPoints: SplitPoints) {
        val store = ZopfliLz77Store(data)
        val s = ZopfliBlockState(instart, inend, false, window)
        zopfliLz77Greedy(s, data, instart, inend, store, ZopfliHash())
        val lz77Points = SplitPoints()
        blockSplitLz77(store, maxBlocks, lz77Points)
        var pos = instart
        if (lz77Points.size > 0) {
            for (i in 0 until store.size) {
                val length = if (store.dists[i] == 0) 1 else store.litlens[i]
                if (lz77Points.points[splitPoints.size] == i) {
                    splitPoints.add(pos)
                    if (splitPoints.size == lz77Points.size) break
                }
                pos += length
            }
        }
    }

    /** `AddLZ77Data`. */
    private fun addLz77Data(lz77: ZopfliLz77Store, lstart: Int, lend: Int, llSymbols: IntArray, llLengths: IntArray, dSymbols: IntArray, dLengths: IntArray) {
        for (i in lstart until lend) {
            val dist = lz77.dists[i]
            val litlen = lz77.litlens[i]
            if (dist == 0) {
                out.writeHuffman(llSymbols[litlen], llLengths[litlen])
            } else {
                val lls = zopfliLengthSymbol(litlen)
                val ds = zopfliDistSymbol(dist)
                out.writeHuffman(llSymbols[lls], llLengths[lls])
                out.writeBits(zopfliLengthExtraBitsValue(litlen), zopfliLengthExtraBits(litlen))
                out.writeHuffman(dSymbols[ds], dLengths[ds])
                out.writeBits(zopfliDistExtraBitsValue(dist), zopfliDistExtraBits(dist))
            }
        }
    }

    /** `AddLZ77Block`: write entries [lstart, lend) as a block of type [btype]. */
    private fun addLz77Block(btype: Int, final: Boolean, lz77: ZopfliLz77Store, lstart: Int, lend: Int) {
        if (btype == 0) {
            val length = lz77.byteRange(lstart, lend)
            val pos = if (lstart == lend) 0 else lz77.pos[lstart]
            out.writeStored(lz77.data, pos, pos + length, final)
            return
        }
        out.writeBits(if (final) 1 else 0, 1)
        out.writeBits(btype and 1, 1)
        out.writeBits((btype and 2) shr 1, 1)
        val llLengths = IntArray(ZOPFLI_NUM_LL)
        val dLengths = IntArray(ZOPFLI_NUM_D)
        if (btype == 1) {
            fixedTree(llLengths, dLengths)
        } else {
            dynamicLengths(lz77, lstart, lend, llLengths, dLengths)
            addDynamicTree(llLengths, dLengths, out)
        }
        val llSymbols = IntArray(ZOPFLI_NUM_LL)
        val dSymbols = IntArray(ZOPFLI_NUM_D)
        zopfliLengthsToSymbols(llLengths, ZOPFLI_NUM_LL, 15, llSymbols)
        zopfliLengthsToSymbols(dLengths, ZOPFLI_NUM_D, 15, dSymbols)
        addLz77Data(lz77, lstart, lend, llSymbols, llLengths, dSymbols, dLengths)
        out.writeHuffman(llSymbols[256], llLengths[256])
    }

    /** `AddLZ77BlockAutoType`: write the entries as the smallest of stored, fixed (re-squeezed for it) and dynamic. */
    private fun addLz77BlockAutoType(final: Boolean, lz77: ZopfliLz77Store, lstart: Int, lend: Int) {
        val uncompressedCost = zopfliCalculateBlockSize(lz77, lstart, lend, 0)
        var fixedCost = zopfliCalculateBlockSize(lz77, lstart, lend, 1)
        val dynCost = zopfliCalculateBlockSize(lz77, lstart, lend, 2)
        val expensiveFixed = lz77.size < 1000 || fixedCost <= dynCost * 1.1
        if (lstart == lend) {
            out.writeBits(if (final) 1 else 0, 1)
            out.writeBits(1, 2)
            out.writeBits(0, 7)
            return
        }
        val fixedStore = ZopfliLz77Store(lz77.data)
        if (expensiveFixed) {
            val instart = lz77.pos[lstart]
            val inend = instart + lz77.byteRange(lstart, lend)
            val s = ZopfliBlockState(instart, inend, true, window)
            zopfliLz77OptimalFixed(s, lz77.data, instart, inend, fixedStore)
            fixedCost = zopfliCalculateBlockSize(fixedStore, 0, fixedStore.size, 1)
        }
        if (uncompressedCost < fixedCost && uncompressedCost < dynCost) {
            addLz77Block(0, final, lz77, lstart, lend)
        } else if (fixedCost < dynCost) {
            if (expensiveFixed) addLz77Block(1, final, fixedStore, 0, fixedStore.size)
            else addLz77Block(1, final, lz77, lstart, lend)
        } else {
            addLz77Block(2, final, lz77, lstart, lend)
        }
    }

    /** `ZopfliDeflatePart` with btype 2 and block splitting: `data[instart, inend)`, earlier bytes as the dictionary. */
    fun deflatePart(final: Boolean, instart: Int, inend: Int) {
        val splitPointsUncompressed = SplitPoints()
        blockSplit(instart, inend, BLOCK_SPLITTING_MAX, splitPointsUncompressed)
        var npoints = splitPointsUncompressed.size
        var splitPoints = IntArray(npoints)
        var totalCost = 0.0
        val lz77 = ZopfliLz77Store(data)
        for (i in 0..npoints) {
            val start = if (i == 0) instart else splitPointsUncompressed.points[i - 1]
            val end = if (i == npoints) inend else splitPointsUncompressed.points[i]
            val s = ZopfliBlockState(start, end, true, window)
            val store = ZopfliLz77Store(data)
            zopfliLz77Optimal(s, data, start, end, iterations, store)
            totalCost += calculateBlockSizeAutoType(store, 0, store.size)
            lz77.appendFrom(store)
            if (i < npoints) splitPoints[i] = lz77.size
        }
        if (npoints > 1) {
            val splitPoints2 = SplitPoints()
            blockSplitLz77(lz77, BLOCK_SPLITTING_MAX, splitPoints2)
            var totalCost2 = 0.0
            for (i in 0..splitPoints2.size) {
                val start = if (i == 0) 0 else splitPoints2.points[i - 1]
                val end = if (i == splitPoints2.size) lz77.size else splitPoints2.points[i]
                totalCost2 += calculateBlockSizeAutoType(lz77, start, end)
            }
            if (totalCost2 < totalCost) {
                splitPoints = splitPoints2.points
                npoints = splitPoints2.size
            }
        }
        for (i in 0..npoints) {
            val start = if (i == 0) 0 else splitPoints[i - 1]
            val end = if (i == npoints) lz77.size else splitPoints[i]
            addLz77BlockAutoType(i == npoints && final, lz77, start, end)
        }
    }
}
