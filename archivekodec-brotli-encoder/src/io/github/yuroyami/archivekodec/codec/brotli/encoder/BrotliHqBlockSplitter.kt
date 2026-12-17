/*
 * Ported from brotli 1.1.0 (c/enc: block_splitter.c, block_splitter_inc.h).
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

/**
 * Block splitting of qualities 10 and 11: block_splitter.c with block_splitter_inc.h for the
 * literal, command and distance symbol streams (all held as [IntArray]).
 */
internal object BrotliHqBlockSplitter {
    private const val MAX_LITERAL_HISTOGRAMS = 100
    private const val MAX_COMMAND_HISTOGRAMS = 50
    private const val LITERAL_BLOCK_SWITCH_COST = 28.1
    private const val COMMAND_BLOCK_SWITCH_COST = 13.5
    private const val DISTANCE_BLOCK_SWITCH_COST = 14.6
    private const val LITERAL_STRIDE_LENGTH = 70
    private const val COMMAND_STRIDE_LENGTH = 40
    private const val DISTANCE_STRIDE_LENGTH = 40
    private const val SYMBOLS_PER_LITERAL_HISTOGRAM = 544
    private const val SYMBOLS_PER_COMMAND_HISTOGRAM = 530
    private const val SYMBOLS_PER_DISTANCE_HISTOGRAM = 544
    private const val MIN_LENGTH_FOR_BLOCK_SPLITTING = 128
    private const val ITER_MUL_FOR_REFINING = 2
    private const val MIN_ITERS_FOR_REFINING = 100
    private const val HISTOGRAMS_PER_BATCH = 64
    private const val CLUSTERS_PER_BATCH = 16

    /** One of the three symbol kinds: alphabet and histogram factory. */
    private class Kind(val dataSize: Int, val make: () -> BrotliHistogram) {
        val cluster = BrotliCluster(make)
    }

    /** `MyRand`: the next value of the 32-bit multiplicative generator in [seed]. */
    private fun myRand(seed: IntArray): Long {
        seed[0] *= 16807
        return seed[0].toLong() and 0xFFFFFFFFL
    }

    /** `BitCost`. */
    private fun bitCost(count: Int): Double = if (count == 0) -2.0 else BrotliFastLog.fastLog2(count)

    /** Add [n] symbols of [data] from [at] to [h]: `HistogramAddVector`. */
    private fun addVector(h: BrotliHistogram, data: IntArray, at: Int, n: Int) = h.addVector(data, at, n)

    /** Seed [numHistograms] histograms from evenly spread strides: `InitialEntropyCodes`. */
    private fun initialEntropyCodes(data: IntArray, length: Int, stride: Int, numHistograms: Int, histograms: Array<BrotliHistogram>) {
        val seed = intArrayOf(7)
        val blockLength = length / numHistograms
        for (i in 0 until numHistograms) histograms[i].clear()
        for (i in 0 until numHistograms) {
            var pos = (length.toLong() * i / numHistograms).toInt()
            if (i != 0) pos += (myRand(seed) % blockLength).toInt()
            if (pos + stride >= length) pos = length - stride - 1
            addVector(histograms[i], data, pos, stride)
        }
    }

    /** Add a random stride of [data] to [sample]: `RandomSample`. */
    private fun randomSample(seed: IntArray, data: IntArray, length: Int, strideIn: Int, sample: BrotliHistogram) {
        var pos = 0
        var stride = strideIn
        if (stride >= length) {
            stride = length
        } else {
            pos = (myRand(seed) % (length - stride + 1)).toInt()
        }
        addVector(sample, data, pos, stride)
    }

    /** Grow the histograms with random samples: `RefineEntropyCodes`. */
    private fun refineEntropyCodes(
        data: IntArray, length: Int, stride: Int, numHistograms: Int, histograms: Array<BrotliHistogram>, tmp: BrotliHistogram,
    ) {
        var iters = ITER_MUL_FOR_REFINING.toLong() * length / stride + MIN_ITERS_FOR_REFINING
        val seed = intArrayOf(7)
        iters = ((iters + numHistograms - 1) / numHistograms) * numHistograms
        for (iter in 0 until iters) {
            tmp.clear()
            randomSample(seed, data, length, stride, tmp)
            histograms[(iter % numHistograms).toInt()].addHistogram(tmp)
        }
    }

    /**
     * Assign a histogram to each symbol by dynamic programming with a switch penalty; returns
     * the block count: `FindBlocks`.
     */
    private fun findBlocks(
        data: IntArray, length: Int, blockSwitchBitcost: Double, numHistograms: Int, histograms: Array<BrotliHistogram>,
        alphabetSize: Int, insertCost: DoubleArray, cost: DoubleArray, switchSignal: ByteArray, blockId: ByteArray,
    ): Int {
        val bitmapLen = (numHistograms + 7) ushr 3
        var numBlocks = 1
        if (numHistograms <= 1) {
            for (i in 0 until length) blockId[i] = 0
            return 1
        }
        insertCost.fill(0.0, 0, alphabetSize * numHistograms)
        for (i in 0 until numHistograms) {
            insertCost[i] = BrotliFastLog.fastLog2(histograms[i].totalCount and 0xFFFFFFFFL)
        }
        var i = alphabetSize
        while (i != 0) {
            --i
            for (j in 0 until numHistograms) {
                insertCost[i * numHistograms + j] = insertCost[j] - bitCost(histograms[j].data[i])
            }
        }
        cost.fill(0.0, 0, numHistograms)
        switchSignal.fill(0, 0, length * bitmapLen)
        for (byteIx in 0 until length) {
            val ix = byteIx * bitmapLen
            val symbol = data[byteIx]
            val insertCostIx = symbol * numHistograms
            var minCost = 1e99
            var blockSwitchCost = blockSwitchBitcost
            for (k in 0 until numHistograms) {
                cost[k] += insertCost[insertCostIx + k]
                if (cost[k] < minCost) {
                    minCost = cost[k]
                    blockId[byteIx] = k.toByte()
                }
            }
            if (byteIx < 2000) blockSwitchCost *= 0.77 + 0.07 * byteIx.toDouble() / 2000
            for (k in 0 until numHistograms) {
                cost[k] -= minCost
                if (cost[k] >= blockSwitchCost) {
                    cost[k] = blockSwitchCost
                    switchSignal[ix + (k ushr 3)] = (switchSignal[ix + (k ushr 3)].toInt() or (1 shl (k and 7))).toByte()
                }
            }
        }
        var byteIx = length - 1
        var ix = byteIx * bitmapLen
        var curId = blockId[byteIx].toInt() and 0xFF
        while (byteIx > 0) {
            val mask = 1 shl (curId and 7)
            --byteIx
            ix -= bitmapLen
            if ((switchSignal[ix + (curId ushr 3)].toInt() and mask) != 0) {
                if (curId != (blockId[byteIx].toInt() and 0xFF)) {
                    curId = blockId[byteIx].toInt() and 0xFF
                    ++numBlocks
                }
            }
            blockId[byteIx] = curId.toByte()
        }
        return numBlocks
    }

    /** Renumber block ids by first use; returns how many are used: `RemapBlockIds`. */
    private fun remapBlockIds(blockIds: ByteArray, length: Int, newId: IntArray, numHistograms: Int): Int {
        val invalidId = 256
        var nextId = 0
        for (i in 0 until numHistograms) newId[i] = invalidId
        for (i in 0 until length) {
            val b = blockIds[i].toInt() and 0xFF
            if (newId[b] == invalidId) newId[b] = nextId++
        }
        for (i in 0 until length) blockIds[i] = newId[blockIds[i].toInt() and 0xFF].toByte()
        return nextId
    }

    /** Histogram of each block id's symbols: `BuildBlockHistograms`. */
    private fun buildBlockHistograms(data: IntArray, length: Int, blockIds: ByteArray, numHistograms: Int, histograms: Array<BrotliHistogram>) {
        for (i in 0 until numHistograms) histograms[i].clear()
        for (i in 0 until length) histograms[blockIds[i].toInt() and 0xFF].add(data[i])
    }

    /** Cluster the blocks' histograms and write the final split: `ClusterBlocks`. */
    private fun clusterBlocks(kind: Kind, data: IntArray, length: Int, numBlocks: Int, blockIds: ByteArray, split: BlockSplit) {
        val cl = kind.cluster
        val histogramSymbols = IntArray(numBlocks)
        val blockLengths = IntArray(numBlocks)
        val remap = IntArray(HISTOGRAMS_PER_BATCH)
        val expectedNumClusters = CLUSTERS_PER_BATCH * (numBlocks + HISTOGRAMS_PER_BATCH - 1) / HISTOGRAMS_PER_BATCH
        var allHistograms = arrayOfNulls<BrotliHistogram>(expectedNumClusters)
        var allHistogramsSize = 0
        var clusterSize = IntArray(expectedNumClusters)
        var clusterSizeSize = 0
        var numClusters = 0
        val histograms = Array(minOf(numBlocks, HISTOGRAMS_PER_BATCH)) { kind.make() }
        var maxNumPairs = HISTOGRAMS_PER_BATCH * HISTOGRAMS_PER_BATCH / 2
        val pairs = BrotliCluster.Pairs(maxNumPairs + 1)
        var pos = 0
        val tmp0 = kind.make()
        val tmp1 = kind.make()
        run {
            var blockIdx = 0
            for (i in 0 until length) {
                ++blockLengths[blockIdx]
                if (i + 1 == length || blockIds[i] != blockIds[i + 1]) ++blockIdx
            }
        }
        var i = 0
        val sizesArr = IntArray(HISTOGRAMS_PER_BATCH)
        val symbolsArr = IntArray(HISTOGRAMS_PER_BATCH)
        val newClustersArr = IntArray(HISTOGRAMS_PER_BATCH)
        while (i < numBlocks) {
            val numToCombine = minOf(numBlocks - i, HISTOGRAMS_PER_BATCH)
            for (j in 0 until numToCombine) {
                val blockLength = blockLengths[i + j]
                histograms[j].clear()
                for (k in 0 until blockLength) histograms[j].add(data[pos++])
                histograms[j].bitCost = cl.populationCost(histograms[j])
                newClustersArr[j] = j
                symbolsArr[j] = j
                sizesArr[j] = 1
            }
            val numNewClusters = cl.histogramCombine(
                histograms, tmp0, sizesArr, symbolsArr, 0, newClustersArr, 0, pairs, numToCombine, numToCombine,
                HISTOGRAMS_PER_BATCH, maxNumPairs,
            )
            if (allHistograms.size < allHistogramsSize + numNewClusters) {
                allHistograms = allHistograms.copyOf(maxOf(allHistogramsSize + numNewClusters, allHistograms.size * 2))
            }
            if (clusterSize.size < clusterSizeSize + numNewClusters) {
                clusterSize = clusterSize.copyOf(maxOf(clusterSizeSize + numNewClusters, clusterSize.size * 2))
            }
            for (j in 0 until numNewClusters) {
                val h = kind.make()
                h.copyFrom(histograms[newClustersArr[j]])
                allHistograms[allHistogramsSize++] = h
                clusterSize[clusterSizeSize++] = sizesArr[newClustersArr[j]]
                remap[newClustersArr[j]] = j
            }
            for (j in 0 until numToCombine) {
                histogramSymbols[i + j] = numClusters + remap[symbolsArr[j]]
            }
            numClusters += numNewClusters
            i += HISTOGRAMS_PER_BATCH
        }
        @Suppress("UNCHECKED_CAST")
        val all = allHistograms as Array<BrotliHistogram>
        maxNumPairs = minOf(64L * numClusters, (numClusters / 2).toLong() * numClusters).toInt()
        pairs.ensureCapacity(maxNumPairs + 1)
        val clusters = IntArray(numClusters) { it }
        val numFinalClusters = cl.histogramCombine(
            all, tmp0, clusterSize, histogramSymbols, 0, clusters, 0, pairs, numClusters, numBlocks,
            BrotliConstants.MAX_NUMBER_OF_BLOCK_TYPES, maxNumPairs,
        )
        val newIndex = IntArray(numClusters) { -1 }
        pos = 0
        var nextIndex = 0
        for (b in 0 until numBlocks) {
            tmp0.clear()
            for (j in 0 until blockLengths[b]) tmp0.add(data[pos++])
            var bestOut = if (b == 0) histogramSymbols[0] else histogramSymbols[b - 1]
            var bestBits = cl.bitCostDistance(tmp0, all[bestOut], tmp1)
            for (j in 0 until numFinalClusters) {
                val curBits = cl.bitCostDistance(tmp0, all[clusters[j]], tmp1)
                if (curBits < bestBits) {
                    bestBits = curBits
                    bestOut = clusters[j]
                }
            }
            histogramSymbols[b] = bestOut
            if (newIndex[bestOut] == -1) newIndex[bestOut] = nextIndex++
        }
        split.ensureCapacity(numBlocks)
        var curLength = 0
        var blockIdx = 0
        var maxType = 0
        for (b in 0 until numBlocks) {
            curLength += blockLengths[b]
            if (b + 1 == numBlocks || histogramSymbols[b] != histogramSymbols[b + 1]) {
                val id = newIndex[histogramSymbols[b]] and 0xFF
                split.types[blockIdx] = id.toByte()
                split.lengths[blockIdx] = curLength
                maxType = maxOf(maxType, id)
                curLength = 0
                ++blockIdx
            }
        }
        split.numBlocks = blockIdx
        split.numTypes = maxType + 1
    }

    /** Split one symbol stream into typed blocks: `SplitByteVector`. */
    private fun splitByteVector(
        kind: Kind, data: IntArray, length: Int, symbolsPerHistogram: Int, maxHistograms: Int, samplingStrideLength: Int,
        blockSwitchCost: Double, params: BrotliEncoderParams, split: BlockSplit,
    ) {
        val dataSize = kind.dataSize
        var numHistograms = length / symbolsPerHistogram + 1
        if (numHistograms > maxHistograms) numHistograms = maxHistograms
        if (length == 0) {
            split.numTypes = 1
            return
        }
        if (length < MIN_LENGTH_FOR_BLOCK_SPLITTING) {
            split.ensureCapacity(split.numBlocks + 1)
            split.numTypes = 1
            split.types[split.numBlocks] = 0
            split.lengths[split.numBlocks] = length
            split.numBlocks++
            return
        }
        val histograms = Array(numHistograms + 1) { kind.make() }
        val tmp = histograms[numHistograms]
        initialEntropyCodes(data, length, samplingStrideLength, numHistograms, histograms)
        refineEntropyCodes(data, length, samplingStrideLength, numHistograms, histograms, tmp)
        val blockIds = ByteArray(length)
        var numBlocks = 0
        val bitmapLen = (numHistograms + 7) ushr 3
        val insertCost = DoubleArray(dataSize * numHistograms)
        val cost = DoubleArray(numHistograms)
        val switchSignal = ByteArray(length * bitmapLen)
        val newId = IntArray(numHistograms)
        val iters = if (params.quality < BrotliEncoderParams.HQ_ZOPFLIFICATION_QUALITY) 3 else 10
        for (i in 0 until iters) {
            numBlocks = findBlocks(
                data, length, blockSwitchCost, numHistograms, histograms, dataSize, insertCost, cost, switchSignal, blockIds,
            )
            numHistograms = remapBlockIds(blockIds, length, newId, numHistograms)
            buildBlockHistograms(data, length, blockIds, numHistograms, histograms)
        }
        clusterBlocks(kind, data, length, numBlocks, blockIds, split)
    }

    /**
     * Split the literals, command symbols and distance symbols of [numCommands] commands into
     * typed blocks: `BrotliSplitBlock`.
     */
    fun splitBlock(
        cmds: BrotliCommands, numCommands: Int, data: ByteArray, pos: Long, mask: Int, params: BrotliEncoderParams,
        literalSplit: BlockSplit, insertAndCopySplit: BlockSplit, distSplit: BlockSplit,
    ) {
        run {
            var literalsCount = 0
            for (i in 0 until numCommands) literalsCount += cmds.insertLen[i]
            val literals = IntArray(literalsCount)
            var p = 0
            var fromPos = pos.toInt() and mask
            for (i in 0 until numCommands) {
                for (k in 0 until cmds.insertLen[i]) {
                    literals[p++] = data[fromPos].toInt() and 0xFF
                    fromPos = (fromPos + 1) and mask
                }
                fromPos = (fromPos + cmds.copyLen(i)) and mask
            }
            splitByteVector(
                Kind(BrotliConstants.NUM_LITERAL_SYMBOLS) { HistogramLiteral() }, literals, literalsCount, SYMBOLS_PER_LITERAL_HISTOGRAM, MAX_LITERAL_HISTOGRAMS,
                LITERAL_STRIDE_LENGTH, LITERAL_BLOCK_SWITCH_COST, params, literalSplit,
            )
        }
        run {
            val codes = IntArray(numCommands)
            for (i in 0 until numCommands) codes[i] = cmds.cmdPrefix[i]
            splitByteVector(
                Kind(BrotliConstants.NUM_COMMAND_SYMBOLS) { HistogramCommand() }, codes, numCommands, SYMBOLS_PER_COMMAND_HISTOGRAM, MAX_COMMAND_HISTOGRAMS,
                COMMAND_STRIDE_LENGTH, COMMAND_BLOCK_SWITCH_COST, params, insertAndCopySplit,
            )
        }
        run {
            val prefixes = IntArray(numCommands)
            var j = 0
            for (i in 0 until numCommands) {
                if (cmds.copyLen(i) != 0 && cmds.cmdPrefix[i] >= 128) prefixes[j++] = cmds.distPrefix[i] and 0x3FF
            }
            splitByteVector(
                Kind(HistogramDistance.NUM_HISTOGRAM_DISTANCE_SYMBOLS) { HistogramDistance() }, prefixes, j, SYMBOLS_PER_DISTANCE_HISTOGRAM, MAX_COMMAND_HISTOGRAMS,
                DISTANCE_STRIDE_LENGTH, DISTANCE_BLOCK_SWITCH_COST, params, distSplit,
            )
        }
    }
}
