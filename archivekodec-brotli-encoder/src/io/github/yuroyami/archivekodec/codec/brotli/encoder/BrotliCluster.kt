/*
 * Ported from brotli 1.1.0 (c/enc: bit_cost.c, cluster.c, cluster_inc.h).
 *
 * Copyright 2013 Google Inc. All Rights Reserved.
 * Copyright (c) 2009, 2010, 2013-2016 by the Brotli Authors.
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
package io.github.yuroyami.archivekodec.codec.brotli.encoder

import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants
import io.github.yuroyami.archivekodec.codec.brotli.BrotliFastLog

/** Estimated bits to store a histogram's code and data: bit_cost.c's `BrotliPopulationCost*`. */
internal object BrotliBitCost {
    private const val ONE_SYMBOL_HISTOGRAM_COST = 12.0
    private const val TWO_SYMBOL_HISTOGRAM_COST = 20.0
    private const val THREE_SYMBOL_HISTOGRAM_COST = 28.0
    private const val FOUR_SYMBOL_HISTOGRAM_COST = 37.0

    /** `BrotliPopulationCost` of [histogram] over its whole alphabet. */
    fun populationCost(histogram: BrotliHistogram, depthHisto: IntArray): Double {
        val data = histogram.data
        val dataSize = histogram.dataSize
        if (histogram.totalCount == 0L) return ONE_SYMBOL_HISTOGRAM_COST
        var count = 0
        var s0 = 0
        var s1 = 0
        var s2 = 0
        var s3 = 0
        for (i in 0 until dataSize) {
            if (data[i] > 0) {
                when (count) {
                    0 -> s0 = i
                    1 -> s1 = i
                    2 -> s2 = i
                    3 -> s3 = i
                }
                ++count
                if (count > 4) break
            }
        }
        if (count == 1) return ONE_SYMBOL_HISTOGRAM_COST
        if (count == 2) return TWO_SYMBOL_HISTOGRAM_COST + histogram.totalCount.toDouble()
        if (count == 3) {
            val h0 = data[s0].toLong()
            val h1 = data[s1].toLong()
            val h2 = data[s2].toLong()
            val histomax = maxOf(h0, maxOf(h1, h2))
            return THREE_SYMBOL_HISTOGRAM_COST + ((2 * (h0 + h1 + h2) - histomax) and 0xFFFFFFFFL).toDouble()
        }
        if (count == 4) {
            val histo = longArrayOf(data[s0].toLong(), data[s1].toLong(), data[s2].toLong(), data[s3].toLong())
            for (i in 0 until 4) {
                for (j in i + 1 until 4) {
                    if (histo[j] > histo[i]) {
                        val t = histo[j]
                        histo[j] = histo[i]
                        histo[i] = t
                    }
                }
            }
            val h23 = histo[2] + histo[3]
            val histomax = maxOf(h23, histo[0])
            return FOUR_SYMBOL_HISTOGRAM_COST + ((3 * h23 + 2 * (histo[0] + histo[1]) - histomax) and 0xFFFFFFFFL).toDouble()
        }
        var bits = 0.0
        var maxDepth = 1
        depthHisto.fill(0, 0, BrotliConstants.CODE_LENGTH_CODES)
        val log2total = BrotliFastLog.fastLog2(histogram.totalCount)
        var i = 0
        while (i < dataSize) {
            if (data[i] > 0) {
                val log2p = log2total - BrotliFastLog.fastLog2(data[i])
                var depth = (log2p + 0.5).toInt()
                bits += data[i].toDouble() * log2p
                if (depth > 15) depth = 15
                if (depth > maxDepth) maxDepth = depth
                ++depthHisto[depth]
                ++i
            } else {
                var reps = 1
                var k = i + 1
                while (k < dataSize && data[k] == 0) {
                    ++reps
                    ++k
                }
                i += reps
                if (i == dataSize) break
                if (reps < 3) {
                    depthHisto[0] += reps
                } else {
                    reps -= 2
                    while (reps > 0) {
                        ++depthHisto[BrotliConstants.REPEAT_ZERO_CODE_LENGTH]
                        bits += 3.0
                        reps = reps ushr 3
                    }
                }
            }
        }
        bits += (18 + 2 * maxDepth).toDouble()
        bits += BrotliFastLog.bitsEntropy(depthHisto, 0, BrotliConstants.CODE_LENGTH_CODES)
        return bits
    }
}

/**
 * Greedy merging of histograms by bit-cost savings: cluster.c and cluster_inc.h, for any of
 * the three histogram kinds ([newHistogram] makes an empty one of the right alphabet).
 */
internal class BrotliCluster(private val newHistogram: () -> BrotliHistogram) {
    private val depthHisto = IntArray(BrotliConstants.CODE_LENGTH_CODES)

    /** Pairs queue of `HistogramPair`s, the best at index 0. */
    class Pairs(capacity: Int) {
        var idx1 = IntArray(capacity)
        var idx2 = IntArray(capacity)
        var costCombo = DoubleArray(capacity)
        var costDiff = DoubleArray(capacity)

        /** Make room for [n] pairs. */
        fun ensureCapacity(n: Int) {
            if (n <= idx1.size) return
            val c = maxOf(n, idx1.size * 2)
            idx1 = idx1.copyOf(c)
            idx2 = idx2.copyOf(c)
            costCombo = costCombo.copyOf(c)
            costDiff = costDiff.copyOf(c)
        }

        /** Copy pair [from] to [to]. */
        fun copy(to: Int, from: Int) {
            idx1[to] = idx1[from]
            idx2[to] = idx2[from]
            costCombo[to] = costCombo[from]
            costDiff[to] = costDiff[from]
        }

        /** Store a pair at [i]. */
        fun set(i: Int, a: Int, b: Int, combo: Double, diff: Double) {
            idx1[i] = a
            idx2[i] = b
            costCombo[i] = combo
            costDiff[i] = diff
        }

        /** `HistogramPairIsLess(pairs[i], (diff, a, b))`: whether pair [i] is worse. */
        fun isLess(i: Int, diff: Double, a: Int, b: Int): Boolean {
            if (costDiff[i] != diff) return costDiff[i] > diff
            return (idx2[i] - idx1[i]) > (b - a)
        }
    }

    /** `BrotliPopulationCost`. */
    fun populationCost(h: BrotliHistogram): Double = BrotliBitCost.populationCost(h, depthHisto)

    /** `ClusterCostDiff`. */
    private fun clusterCostDiff(sizeA: Long, sizeB: Long): Double {
        val sizeC = sizeA + sizeB
        return sizeA.toDouble() * BrotliFastLog.fastLog2(sizeA) + sizeB.toDouble() * BrotliFastLog.fastLog2(sizeB) -
            sizeC.toDouble() * BrotliFastLog.fastLog2(sizeC)
    }

    /** Queue the merge of [idx1In] and [idx2In] if it pays: `BrotliCompareAndPushToQueue`. Returns the new pair count. */
    fun compareAndPushToQueue(
        out: Array<out BrotliHistogram>, tmp: BrotliHistogram, clusterSize: IntArray, idx1In: Int, idx2In: Int,
        maxNumPairs: Int, pairs: Pairs, numPairsIn: Int,
    ): Int {
        var numPairs = numPairsIn
        var isGoodPair = false
        if (idx1In == idx2In) return numPairs
        var idx1 = idx1In
        var idx2 = idx2In
        if ((idx2.toLong() and 0xFFFFFFFFL) < (idx1.toLong() and 0xFFFFFFFFL)) {
            val t = idx2
            idx2 = idx1
            idx1 = t
        }
        var costCombo = 0.0
        var costDiff = 0.5 * clusterCostDiff(clusterSize[idx1].toLong() and 0xFFFFFFFFL, clusterSize[idx2].toLong() and 0xFFFFFFFFL)
        costDiff -= out[idx1].bitCost
        costDiff -= out[idx2].bitCost
        if (out[idx1].totalCount == 0L) {
            costCombo = out[idx2].bitCost
            isGoodPair = true
        } else if (out[idx2].totalCount == 0L) {
            costCombo = out[idx1].bitCost
            isGoodPair = true
        } else {
            val threshold = if (numPairs == 0) 1e99 else maxOf(0.0, pairs.costDiff[0])
            tmp.copyFrom(out[idx1])
            tmp.addHistogram(out[idx2])
            val c = populationCost(tmp)
            if (c < threshold - costDiff) {
                costCombo = c
                isGoodPair = true
            }
        }
        if (isGoodPair) {
            costDiff += costCombo
            if (numPairs > 0 && pairs.isLess(0, costDiff, idx1, idx2)) {
                if (numPairs < maxNumPairs) {
                    pairs.copy(numPairs, 0)
                    ++numPairs
                }
                pairs.set(0, idx1, idx2, costCombo, costDiff)
            } else if (numPairs < maxNumPairs) {
                pairs.set(numPairs, idx1, idx2, costCombo, costDiff)
                ++numPairs
            }
        }
        return numPairs
    }

    /**
     * Merge the [numClustersIn] histograms named in [clusters] (from [clustersAt]) while it saves
     * bits or they exceed [maxClusters], renaming merged ones in [symbols] (from [symbolsAt]):
     * `BrotliHistogramCombine`. Returns the remaining cluster count.
     */
    fun histogramCombine(
        out: Array<out BrotliHistogram>, tmp: BrotliHistogram, clusterSize: IntArray, symbols: IntArray, symbolsAt: Int,
        clusters: IntArray, clustersAt: Int, pairs: Pairs, numClustersIn: Int, symbolsSize: Int, maxClusters: Int,
        maxNumPairs: Int,
    ): Int {
        var numClusters = numClustersIn
        var costDiffThreshold = 0.0
        var minClusterSize = 1
        var numPairs = 0
        for (idx1 in 0 until numClusters) {
            for (idx2 in idx1 + 1 until numClusters) {
                numPairs = compareAndPushToQueue(
                    out, tmp, clusterSize, clusters[clustersAt + idx1], clusters[clustersAt + idx2], maxNumPairs, pairs, numPairs,
                )
            }
        }
        while (numClusters > minClusterSize) {
            if (pairs.costDiff[0] >= costDiffThreshold) {
                costDiffThreshold = 1e99
                minClusterSize = maxClusters
                continue
            }
            val bestIdx1 = pairs.idx1[0]
            val bestIdx2 = pairs.idx2[0]
            out[bestIdx1].addHistogram(out[bestIdx2])
            out[bestIdx1].bitCost = pairs.costCombo[0]
            clusterSize[bestIdx1] += clusterSize[bestIdx2]
            for (i in 0 until symbolsSize) {
                if (symbols[symbolsAt + i] == bestIdx2) symbols[symbolsAt + i] = bestIdx1
            }
            for (i in 0 until numClusters) {
                if (clusters[clustersAt + i] == bestIdx2) {
                    clusters.copyInto(clusters, clustersAt + i, clustersAt + i + 1, clustersAt + numClusters)
                    break
                }
            }
            --numClusters
            var copyToIdx = 0
            for (i in 0 until numPairs) {
                val a = pairs.idx1[i]
                val b = pairs.idx2[i]
                if (a == bestIdx1 || b == bestIdx1 || a == bestIdx2 || b == bestIdx2) continue
                if (pairs.isLess(0, pairs.costDiff[i], a, b)) {
                    val fa = pairs.idx1[0]
                    val fb = pairs.idx2[0]
                    val fc = pairs.costCombo[0]
                    val fd = pairs.costDiff[0]
                    pairs.copy(0, i)
                    pairs.set(copyToIdx, fa, fb, fc, fd)
                } else {
                    pairs.copy(copyToIdx, i)
                }
                ++copyToIdx
            }
            numPairs = copyToIdx
            for (i in 0 until numClusters) {
                numPairs = compareAndPushToQueue(
                    out, tmp, clusterSize, bestIdx1, clusters[clustersAt + i], maxNumPairs, pairs, numPairs,
                )
            }
        }
        return numClusters
    }

    /** Bits added by moving [histogram] into [candidate]: `BrotliHistogramBitCostDistance`. */
    fun bitCostDistance(histogram: BrotliHistogram, candidate: BrotliHistogram, tmp: BrotliHistogram): Double {
        if (histogram.totalCount == 0L) return 0.0
        tmp.copyFrom(histogram)
        tmp.addHistogram(candidate)
        return populationCost(tmp) - candidate.bitCost
    }

    /** Assign each input histogram to its best cluster and rebuild the clusters: `BrotliHistogramRemap`. */
    private fun histogramRemap(
        input: Array<out BrotliHistogram>, inSize: Int, clusters: IntArray, numClusters: Int, out: Array<out BrotliHistogram>,
        tmp: BrotliHistogram, symbols: IntArray,
    ) {
        for (i in 0 until inSize) {
            var bestOut = if (i == 0) symbols[0] else symbols[i - 1]
            var bestBits = bitCostDistance(input[i], out[bestOut], tmp)
            for (j in 0 until numClusters) {
                val curBits = bitCostDistance(input[i], out[clusters[j]], tmp)
                if (curBits < bestBits) {
                    bestBits = curBits
                    bestOut = clusters[j]
                }
            }
            symbols[i] = bestOut
        }
        for (i in 0 until numClusters) out[clusters[i]].clear()
        for (i in 0 until inSize) out[symbols[i]].addHistogram(input[i])
    }

    /** Renumber clusters by first use and compact [out]: `BrotliHistogramReindex`. Returns the count. */
    private fun histogramReindex(out: Array<out BrotliHistogram>, symbols: IntArray, length: Int): Int {
        val newIndex = IntArray(length) { -1 }
        var nextIndex = 0
        for (i in 0 until length) {
            if (newIndex[symbols[i]] == -1) {
                newIndex[symbols[i]] = nextIndex
                ++nextIndex
            }
        }
        val tmp = arrayOfNulls<BrotliHistogram>(nextIndex)
        nextIndex = 0
        for (i in 0 until length) {
            if (newIndex[symbols[i]] == nextIndex) {
                val h = newHistogram()
                h.copyFrom(out[symbols[i]])
                tmp[nextIndex] = h
                ++nextIndex
            }
            symbols[i] = newIndex[symbols[i]]
        }
        for (i in 0 until nextIndex) out[i].copyFrom(tmp[i]!!)
        return nextIndex
    }

    /**
     * Cluster [inSize] histograms of [input] into at most [maxHistograms] written to [out],
     * with the map in [histogramSymbols]: `BrotliClusterHistograms`. Returns the cluster count.
     */
    fun clusterHistograms(
        input: Array<out BrotliHistogram>, inSize: Int, maxHistograms: Int, out: Array<out BrotliHistogram>,
        histogramSymbols: IntArray,
    ): Int {
        val clusterSize = IntArray(inSize) { 1 }
        val clusters = IntArray(inSize)
        var numClusters = 0
        val maxInputHistograms = 64
        val pairsCapacity = maxInputHistograms * maxInputHistograms / 2
        val pairs = Pairs(pairsCapacity + 1)
        val tmp = newHistogram()
        for (i in 0 until inSize) {
            out[i].copyFrom(input[i])
            out[i].bitCost = populationCost(input[i])
            histogramSymbols[i] = i
        }
        var i = 0
        while (i < inSize) {
            val numToCombine = minOf(inSize - i, maxInputHistograms)
            for (j in 0 until numToCombine) clusters[numClusters + j] = i + j
            val numNewClusters = histogramCombine(
                out, tmp, clusterSize, histogramSymbols, i, clusters, numClusters, pairs, numToCombine, numToCombine,
                maxHistograms, pairsCapacity,
            )
            numClusters += numNewClusters
            i += maxInputHistograms
        }
        val maxNumPairs = minOf(64L * numClusters, (numClusters / 2).toLong() * numClusters).toInt()
        pairs.ensureCapacity(maxNumPairs + 1)
        numClusters = histogramCombine(
            out, tmp, clusterSize, histogramSymbols, 0, clusters, 0, pairs, numClusters, inSize, maxHistograms, maxNumPairs,
        )
        histogramRemap(input, inSize, clusters, numClusters, out, tmp, histogramSymbols)
        return histogramReindex(out, histogramSymbols, inSize)
    }
}
