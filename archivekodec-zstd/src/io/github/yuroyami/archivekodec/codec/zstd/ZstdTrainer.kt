/*
 * Ported from zstd 1.5.5 (lib/dictBuilder: fastcover.c, cover.c, zdict.c; lib/compress: huf_compress.c).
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

import io.github.yuroyami.archivekodec.checksum.XxHash64
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * `zstd --train`: ZDICT_optimizeTrainFromBuffer_fastCover with the CLI's parameters (d = 8,
 * f = 20, steps = 4, split point 75%, accel 1, no shrinking), then ZDICT_finalizeDictionary.
 * Every step uses integer arithmetic, so each platform trains the same dictionary.
 */
internal object ZstdTrainer {
    /** zstd's ZDICT_DICTSIZE_MIN. */
    private const val MIN_CAPACITY = 256

    /** dibio.c's SAMPLESIZE_MAX: the CLI loads at most this much of each sample. */
    private const val SAMPLE_MAX = 128 * 1024
    private const val D = 8
    private const val F = 20
    private const val MIN_K = 50
    private const val MAX_K = 2000
    private const val STEPS = 4

    /** The trained dictionary, at most [capacity] bytes, its entropy tables measured at [level]. */
    fun train(samples: List<ByteArray>, capacity: Int, level: Int = 3): ByteArray {
        require(capacity >= MIN_CAPACITY) { "zstd: a dictionary needs a capacity of at least $MIN_CAPACITY bytes, not $capacity" }
        val sizes = IntArray(samples.size) { minOf(samples[it].size, SAMPLE_MAX) }
        var totalLong = 0L
        for (s in sizes) totalLong += s
        require(totalLong < Int.MAX_VALUE - 8) { "zstd: $totalLong bytes of samples are more than a dictionary trains on" }
        val total = totalLong.toInt()
        val buffer = ByteArray(total)
        val offsets = IntArray(samples.size + 1)
        for (i in samples.indices) {
            samples[i].copyInto(buffer, offsets[i], 0, sizes[i])
            offsets[i + 1] = offsets[i] + sizes[i]
        }
        // FASTCOVER_ctx_init: the first 75% of the samples train, the rest test.
        val nbSamples = samples.size
        val nbTrain = nbSamples * 3 / 4
        val nbTest = nbSamples - nbTrain
        require(total >= D) { "zstd: the samples hold $total bytes, fewer than $D" }
        require(nbTrain >= 5) { "zstd: training needs at least 5 training samples (75% of $nbSamples)" }
        require(nbTest >= 1) { "zstd: training needs at least one test sample" }
        val trainSize = offsets[nbTrain]
        val nbDmers = trainSize - D + 1
        require(nbDmers > 0) { "zstd: the training samples hold $trainSize bytes, fewer than $D" }

        val freqs = IntArray(1 shl F)
        for (i in 0 until nbTrain) {
            var start = offsets[i]
            val end = offsets[i + 1]
            while (start + D <= end) { freqs[hash(buffer, start)]++; start++ }
        }

        // ZDICT_optimizeTrainFromBuffer_fastCover: k from 50 to 2000 in 4 steps, keeping the
        // dictionary whose test samples compress smallest.
        val stepSize = maxOf((MAX_K - MIN_K) / STEPS, 1)
        val segmentFreqs = IntArray(1 shl F)
        var best: ByteArray? = null
        var bestSize = Long.MAX_VALUE
        var k = MIN_K
        while (k <= MAX_K) {
            if (k <= capacity) {
                val dict = ByteArray(capacity)
                val tail = buildDictionary(buffer, nbDmers, freqs.copyOf(), segmentFreqs, dict, k)
                val finalized = finalize(dict.copyOfRange(tail, capacity), capacity, buffer, offsets, nbTrain, level)
                // COVER_checkTotalCompressedSize: the dictionary and the test samples compressed with it.
                val dictionary = ZstdDictionary.of(finalized)
                var size = finalized.size.toLong()
                for (i in nbTrain until nbSamples) {
                    size += ZstdEncoder.compress(buffer.copyOfRange(offsets[i], offsets[i + 1]), level, false, dictionary).size
                }
                if (size < bestSize) { bestSize = size; best = finalized }
            }
            k += stepSize
        }
        return best!!
    }

    /** ZSTD_hash8Ptr into F bits: FASTCOVER_hashPtrToIndex for d = 8. */
    private fun hash(data: ByteArray, at: Int): Int = hashAt(data, at, F, 8)

    /** FASTCOVER_buildDictionary: segments from each epoch in turn, written from the back of [dict]; returns where the content starts. */
    private fun buildDictionary(samples: ByteArray, nbDmers: Int, freqs: IntArray, segmentFreqs: IntArray, dict: ByteArray, k: Int): Int {
        var tail = dict.size
        // COVER_computeEpochs with one pass.
        val minEpochSize = k * 10
        var epochCount = maxOf(1, dict.size / k)
        var epochSize = nbDmers / epochCount
        if (epochSize < minEpochSize) {
            epochSize = minOf(minEpochSize, nbDmers)
            epochCount = nbDmers / epochSize
        }
        var zeroScoreRun = 0
        var epoch = 0
        while (tail > 0) {
            val epochBegin = epoch * epochSize
            val epochEnd = epochBegin + epochSize
            epoch = (epoch + 1) % epochCount
            val segment = selectSegment(samples, freqs, segmentFreqs, epochBegin, epochEnd, k)
            if (segment.score == 0L) {
                if (++zeroScoreRun >= 10) break
                continue
            }
            zeroScoreRun = 0
            val segmentSize = minOf(segment.end - segment.begin + D - 1, tail)
            if (segmentSize < D) break
            tail -= segmentSize
            samples.copyInto(dict, tail, segment.begin, segment.begin + segmentSize)
        }
        return tail
    }

    /** COVER_segment_t: the d-mers at [begin] until [end], and the frequencies they add up to. */
    private class Segment(val begin: Int, val end: Int, val score: Long)

    /**
     * FASTCOVER_selectSegment: the window of k bytes in [[begin], [end]) whose distinct d-mer
     * hashes are the most frequent; zeroes the frequencies it covers.
     */
    private fun selectSegment(samples: ByteArray, freqs: IntArray, segmentFreqs: IntArray, begin: Int, end: Int, k: Int): Segment {
        val dmersInK = k - D + 1
        var bestBegin = 0
        var bestEnd = 0
        var bestScore = 0L
        var activeBegin = begin
        var activeEnd = begin
        var activeScore = 0L
        while (activeEnd < end) {
            val idx = hash(samples, activeEnd)
            if (segmentFreqs[idx] == 0) activeScore += freqs[idx].toLong() and 0xFFFFFFFFL
            activeEnd++
            segmentFreqs[idx]++
            if (activeEnd - activeBegin == dmersInK + 1) {
                val delIndex = hash(samples, activeBegin)
                segmentFreqs[delIndex]--
                if (segmentFreqs[delIndex] == 0) activeScore -= freqs[delIndex].toLong() and 0xFFFFFFFFL
                activeBegin++
            }
            if (activeScore > bestScore) { bestBegin = activeBegin; bestEnd = activeEnd; bestScore = activeScore }
        }
        while (activeBegin < end) { segmentFreqs[hash(samples, activeBegin)]--; activeBegin++ }
        for (pos in bestBegin until bestEnd) freqs[hash(samples, pos)] = 0
        return Segment(bestBegin, bestEnd, bestScore)
    }

    /**
     * ZDICT_finalizeDictionary: the magic number, an ID from the content's hash, entropy tables
     * from compressing the first [nbSamples] samples with [content], the repeat offsets, and the
     * content, cut or padded to fit [capacity].
     */
    fun finalize(content: ByteArray, capacity: Int, samples: ByteArray, offsets: IntArray, nbSamples: Int, level: Int): ByteArray {
        val header = ByteArrayBuilder(256)
        fun le32(v: Int) { for (i in 0 until 4) header.append((v ushr (8 * i)).toByte()) }
        le32(ZSTD_DICTIONARY_MAGIC)
        val random = XxHash64.hash(content, 0, content.size).toULong()
        le32(((random % ((1UL shl 31) - 32768UL)) + 32768UL).toInt())
        analyzeEntropy(header, content, samples, offsets, nbSamples, level)
        val headerSize = header.size
        var contentSize = content.size
        if (headerSize + contentSize > capacity) contentSize = capacity - headerSize
        // The content must be at least as long as the largest repeat offset, 8: pad it in front.
        val padding = if (contentSize < 8) 8 - contentSize else 0
        require(headerSize + padding + contentSize <= capacity) { "zstd: a capacity of $capacity bytes cannot hold the dictionary's tables" }
        val out = ByteArray(headerSize + padding + contentSize)
        header.takeByteArray().copyInto(out)
        content.copyInto(out, headerSize + padding, 0, contentSize)
        return out
    }

    /** ZDICT_analyzeEntropy: the Huffman and FSE tables of the samples compressed with [content], and the default repeat offsets. */
    private fun analyzeEntropy(out: ByteArrayBuilder, content: ByteArray, samples: ByteArray, offsets: IntArray, nbSamples: Int, level: Int) {
        val offcodeMax = highBit(content.size + 128 * 1024)
        val literals = IntArray(256) { 1 }
        val offsetCodes = IntArray(32)
        for (u in 0..offcodeMax) offsetCodes[u] = 1
        val matchLengthCodes = IntArray(53) { 1 }
        val literalLengthCodes = IntArray(36) { 1 }
        val total = offsets[nbSamples].toLong()
        val average = total / maxOf(nbSamples, 1)
        val params = ZstdParams.forStatistics(level, average, content.size)
        for (i in 0 until nbSamples) {
            val sample = samples.copyOfRange(offsets[i], offsets[i + 1])
            ZstdEncoder.countStatistics(content, sample, params, literals, offsetCodes, matchLengthCodes, literalLengthCodes)
        }

        var lengths = huffmanLengths(literals, 11)
        if (lengths.max() == 8) {
            // ZDICT_flatLit: incompressible literals become a mostly flat distribution that still compresses.
            for (u in 1 until 256) literals[u] = 2
            literals[0] = 4
            literals[253] = 1
            literals[254] = 1
            lengths = huffmanLengths(literals, 11)
        }
        val code = HuffmanCode.fromLengths(lengths, lengths.max())
        out.append(code.description() ?: throw IllegalStateException("zstd: the literals' Huffman table has no description"))

        fun table(counts: IntArray, maxSymbol: Int, log: Int) {
            var sum = 0
            for (u in 0..maxSymbol) sum += counts[u]
            writeNCount(out, normalizeCounts(counts, maxSymbol, sum, log, true), log)
        }
        table(offsetCodes, offcodeMax, 8)
        table(matchLengthCodes, 52, 9)
        table(literalLengthCodes, 35, 9)
        for (rep in intArrayOf(1, 4, 8)) for (i in 0 until 4) out.append((rep ushr (8 * i)).toByte())
    }

    /**
     * HUF_buildCTable_wksp's code lengths for [counts] (all 256 bytes), limited to [maxBits]:
     * zstd's bucket sort, its tree and HUF_setMaxHeight, so that ties fall as zstd's do.
     */
    fun huffmanLengths(counts: IntArray, maxBits: Int): IntArray {
        val maxSymbol = 255
        // huffNode[-1] is a barrier entry: node i lives at index i + 1.
        val nodeCount = LongArray(2 * 256 + 1)
        val nodeByte = IntArray(2 * 256 + 1)
        val nodeParent = IntArray(2 * 256 + 1)
        val nodeBits = IntArray(2 * 256 + 1)
        fun c(i: Int) = nodeCount[i + 1]

        // HUF_sort: buckets by count, with log2 buckets for large counts, each sorted descending.
        val tableSize = 192
        val logBucketsBegin = tableSize - 1 - 32 - 1
        val distinctCutoff = logBucketsBegin + highBit(logBucketsBegin)
        fun index(count: Int): Int = if (count < distinctCutoff) count else highBit(count) + logBucketsBegin
        val base = IntArray(tableSize)
        val curr = IntArray(tableSize)
        for (n in 0..maxSymbol) base[index(counts[n])]++
        for (n in tableSize - 1 downTo 1) { base[n - 1] += base[n]; curr[n - 1] = base[n - 1] }
        for (n in 0..maxSymbol) {
            val pos = curr[index(counts[n]) + 1]++
            nodeCount[pos + 1] = counts[n].toLong() and 0xFFFFFFFFL
            nodeByte[pos + 1] = n
        }
        fun swap(a: Int, b: Int) {
            val tc = nodeCount[a + 1]; nodeCount[a + 1] = nodeCount[b + 1]; nodeCount[b + 1] = tc
            val tb = nodeByte[a + 1]; nodeByte[a + 1] = nodeByte[b + 1]; nodeByte[b + 1] = tb
        }
        fun insertionSort(low: Int, high: Int) {
            for (i in low + 1..high) {
                val keyCount = nodeCount[i + 1]
                val keyByte = nodeByte[i + 1]
                var j = i - 1
                while (j >= low && nodeCount[j + 1] < keyCount) {
                    nodeCount[j + 2] = nodeCount[j + 1]; nodeByte[j + 2] = nodeByte[j + 1]
                    j--
                }
                nodeCount[j + 2] = keyCount; nodeByte[j + 2] = keyByte
            }
        }
        fun quickSort(lowIn: Int, highIn: Int) {
            var low = lowIn
            var high = highIn
            if (high - low < 8) { insertionSort(low, high); return }
            while (low < high) {
                // HUF_quickSortPartition: the rightmost element as the pivot.
                val pivot = nodeCount[high + 1]
                var i = low - 1
                for (j in low until high) if (nodeCount[j + 1] > pivot) { i++; swap(i, j) }
                swap(i + 1, high)
                val idx = i + 1
                if (idx - low < high - idx) { quickSort(low, idx - 1); low = idx + 1 } else { quickSort(idx + 1, high); high = idx - 1 }
            }
        }
        for (n in distinctCutoff until tableSize - 1) {
            val bucketSize = curr[n] - base[n]
            if (bucketSize > 1) quickSort(base[n], base[n] + bucketSize - 1)
        }

        // HUF_buildTree.
        val startNode = 256
        var nonNullRank = maxSymbol
        while (c(nonNullRank) == 0L) nonNullRank--
        var lowS = nonNullRank
        val nodeRoot = startNode + lowS - 1
        var lowN = startNode
        var nodeNb = startNode
        nodeCount[nodeNb + 1] = c(lowS) + c(lowS - 1)
        nodeParent[lowS + 1] = nodeNb; nodeParent[lowS] = nodeNb
        nodeNb++; lowS -= 2
        for (n in nodeNb..nodeRoot) nodeCount[n + 1] = 1L shl 30
        nodeCount[0] = 1L shl 31
        while (nodeNb <= nodeRoot) {
            val n1 = if (c(lowS) < c(lowN)) lowS-- else lowN++
            val n2 = if (c(lowS) < c(lowN)) lowS-- else lowN++
            nodeCount[nodeNb + 1] = c(n1) + c(n2)
            nodeParent[n1 + 1] = nodeNb; nodeParent[n2 + 1] = nodeNb
            nodeNb++
        }
        nodeBits[nodeRoot + 1] = 0
        for (n in nodeRoot - 1 downTo startNode) nodeBits[n + 1] = nodeBits[nodeParent[n + 1] + 1] + 1
        for (n in 0..nonNullRank) nodeBits[n + 1] = nodeBits[nodeParent[n + 1] + 1] + 1

        // HUF_setMaxHeight.
        val largestBits = nodeBits[nonNullRank + 1]
        if (largestBits > maxBits) {
            var totalCost = 0
            val baseCost = 1 shl (largestBits - maxBits)
            var n = nonNullRank
            while (nodeBits[n + 1] > maxBits) {
                totalCost += baseCost - (1 shl (largestBits - nodeBits[n + 1]))
                nodeBits[n + 1] = maxBits
                n--
            }
            while (nodeBits[n + 1] == maxBits) n--
            totalCost = totalCost ushr (largestBits - maxBits)
            val noSymbol = -1
            val rankLast = IntArray(12 + 2) { noSymbol }
            var currentNbBits = maxBits
            for (pos in n downTo 0) {
                if (nodeBits[pos + 1] >= currentNbBits) continue
                currentNbBits = nodeBits[pos + 1]
                rankLast[maxBits - currentNbBits] = pos
            }
            while (totalCost > 0) {
                var nBitsToDecrease = highBit(totalCost) + 1
                while (nBitsToDecrease > 1) {
                    val highPos = rankLast[nBitsToDecrease]
                    val lowPos = rankLast[nBitsToDecrease - 1]
                    if (highPos == noSymbol) { nBitsToDecrease--; continue }
                    if (lowPos == noSymbol) break
                    val highTotal = c(highPos)
                    val lowTotal = 2 * c(lowPos)
                    if (highTotal <= lowTotal) break
                    nBitsToDecrease--
                }
                while (nBitsToDecrease <= 12 && rankLast[nBitsToDecrease] == noSymbol) nBitsToDecrease++
                totalCost -= 1 shl (nBitsToDecrease - 1)
                nodeBits[rankLast[nBitsToDecrease] + 1]++
                if (rankLast[nBitsToDecrease - 1] == noSymbol) rankLast[nBitsToDecrease - 1] = rankLast[nBitsToDecrease]
                if (rankLast[nBitsToDecrease] == 0) {
                    rankLast[nBitsToDecrease] = noSymbol
                } else {
                    rankLast[nBitsToDecrease]--
                    if (nodeBits[rankLast[nBitsToDecrease] + 1] != maxBits - nBitsToDecrease) rankLast[nBitsToDecrease] = noSymbol
                }
            }
            while (totalCost < 0) {
                if (rankLast[1] == noSymbol) {
                    while (nodeBits[n + 1] == maxBits) n--
                    nodeBits[n + 2]--
                    rankLast[1] = n + 1
                    totalCost++
                    continue
                }
                nodeBits[rankLast[1] + 2]--
                rankLast[1]++
                totalCost++
            }
        }
        val lengths = IntArray(256)
        for (n in 0..nonNullRank) lengths[nodeByte[n + 1]] = nodeBits[n + 1]
        return lengths
    }
}
