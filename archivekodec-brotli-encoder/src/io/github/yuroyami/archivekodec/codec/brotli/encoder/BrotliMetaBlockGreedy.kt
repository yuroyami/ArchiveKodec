/*
 * Ported from brotli 1.1.0 (c/enc: metablock.c, metablock_inc.h).
 *
 * Copyright 2015 Google Inc. All Rights Reserved.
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
import io.github.yuroyami.archivekodec.codec.brotli.BrotliEntropyEncode
import io.github.yuroyami.archivekodec.codec.brotli.BrotliFastLog

/**
 * Greedy block splitter for one category: metablock_inc.h's `BlockSplitter`. Symbols go into the
 * current histogram; every target size the block becomes a new type, joins the second last
 * type, or merges into the last, by the entropy each choice saves.
 */
internal class BrotliBlockSplitter(
    private val alphabetSize: Int, private val minBlockSize: Int, private val splitThreshold: Double,
    numSymbols: Int, private val split: BlockSplit, private val histograms: Array<out BrotliHistogram>,
) {
    private var numBlocks = 0
    private val combinedHisto = arrayOf(BrotliHistogram(histograms[0].dataSize), BrotliHistogram(histograms[0].dataSize))
    private var targetBlockSize = minBlockSize
    private var blockSize = 0
    private var currHistogramIx = 0
    private val lastHistogramIx = IntArray(2)
    private val lastEntropy = DoubleArray(2)
    private var mergeLastCount = 0

    /** Histograms in use, as brotli leaves `*histograms_size`. */
    var histogramsSize = histograms.size
        private set

    init {
        val maxNumBlocks = numSymbols / minBlockSize + 1
        split.ensureCapacity(maxNumBlocks)
        split.numBlocks = maxNumBlocks
        histograms[0].clear()
    }

    /** `BlockSplitterFinishBlock`. */
    fun finishBlock(isFinal: Boolean) {
        blockSize = maxOf(blockSize, minBlockSize)
        if (numBlocks == 0) {
            split.lengths[0] = blockSize
            split.types[0] = 0
            lastEntropy[0] = BrotliFastLog.bitsEntropy(histograms[0].data, 0, alphabetSize)
            lastEntropy[1] = lastEntropy[0]
            ++numBlocks
            ++split.numTypes
            ++currHistogramIx
            if (currHistogramIx < histogramsSize) histograms[currHistogramIx].clear()
            blockSize = 0
        } else if (blockSize > 0) {
            val entropy = BrotliFastLog.bitsEntropy(histograms[currHistogramIx].data, 0, alphabetSize)
            val combinedEntropy = DoubleArray(2)
            val diff = DoubleArray(2)
            for (j in 0 until 2) {
                combinedHisto[j].copyFrom(histograms[currHistogramIx])
                combinedHisto[j].addHistogram(histograms[lastHistogramIx[j]])
                combinedEntropy[j] = BrotliFastLog.bitsEntropy(combinedHisto[j].data, 0, alphabetSize)
                diff[j] = combinedEntropy[j] - entropy - lastEntropy[j]
            }
            if (split.numTypes < BrotliConstants.MAX_NUMBER_OF_BLOCK_TYPES &&
                diff[0] > splitThreshold && diff[1] > splitThreshold
            ) {
                split.lengths[numBlocks] = blockSize
                split.types[numBlocks] = split.numTypes.toByte()
                lastHistogramIx[1] = lastHistogramIx[0]
                lastHistogramIx[0] = split.numTypes and 0xFF
                lastEntropy[1] = lastEntropy[0]
                lastEntropy[0] = entropy
                ++numBlocks
                ++split.numTypes
                ++currHistogramIx
                if (currHistogramIx < histogramsSize) histograms[currHistogramIx].clear()
                blockSize = 0
                mergeLastCount = 0
                targetBlockSize = minBlockSize
            } else if (diff[1] < diff[0] - 20.0) {
                split.lengths[numBlocks] = blockSize
                split.types[numBlocks] = split.types[numBlocks - 2]
                val t = lastHistogramIx[0]
                lastHistogramIx[0] = lastHistogramIx[1]
                lastHistogramIx[1] = t
                histograms[lastHistogramIx[0]].copyFrom(combinedHisto[1])
                lastEntropy[1] = lastEntropy[0]
                lastEntropy[0] = combinedEntropy[1]
                ++numBlocks
                blockSize = 0
                histograms[currHistogramIx].clear()
                mergeLastCount = 0
                targetBlockSize = minBlockSize
            } else {
                split.lengths[numBlocks - 1] += blockSize
                histograms[lastHistogramIx[0]].copyFrom(combinedHisto[0])
                lastEntropy[0] = combinedEntropy[0]
                if (split.numTypes == 1) lastEntropy[1] = lastEntropy[0]
                blockSize = 0
                histograms[currHistogramIx].clear()
                if (++mergeLastCount > 1) targetBlockSize += minBlockSize
            }
        }
        if (isFinal) {
            histogramsSize = split.numTypes
            split.numBlocks = numBlocks
        }
    }

    /** `BlockSplitterAddSymbol`. */
    fun addSymbol(symbol: Int) {
        histograms[currHistogramIx].add(symbol)
        ++blockSize
        if (blockSize == targetBlockSize) finishBlock(false)
    }
}

/**
 * [BrotliBlockSplitter] for literals with one histogram per static context per block type:
 * metablock.c's `ContextBlockSplitter`.
 */
internal class BrotliContextBlockSplitter(
    private val alphabetSize: Int, private val numContexts: Int, private val minBlockSize: Int,
    private val splitThreshold: Double, numSymbols: Int, private val split: BlockSplit,
    private val histograms: Array<HistogramLiteral>,
) {
    private val maxBlockTypes = BrotliConstants.MAX_NUMBER_OF_BLOCK_TYPES / numContexts
    private var numBlocks = 0
    private var targetBlockSize = minBlockSize
    private var blockSize = 0
    private var currHistogramIx = 0
    private val lastHistogramIx = IntArray(2)
    private val lastEntropy = DoubleArray(2 * numContexts)
    private var mergeLastCount = 0
    private val combinedHisto = Array(2 * numContexts) { HistogramLiteral() }

    /** Histograms in use, as brotli leaves `*histograms_size`. */
    var histogramsSize = histograms.size
        private set

    init {
        val maxNumBlocks = numSymbols / minBlockSize + 1
        split.ensureCapacity(maxNumBlocks)
        split.numBlocks = maxNumBlocks
        for (i in 0 until numContexts) histograms[i].clear()
    }

    /** Sizes the histogram array of a [BrotliContextBlockSplitter] needs: `max_num_types * num_contexts`. */
    companion object {
        /** Number of histograms for [numSymbols] literals in [numContexts] contexts. */
        fun histogramCount(numSymbols: Int, numContexts: Int, minBlockSize: Int): Int {
            val maxNumBlocks = numSymbols / minBlockSize + 1
            return minOf(maxNumBlocks, BrotliConstants.MAX_NUMBER_OF_BLOCK_TYPES / numContexts + 1) * numContexts
        }
    }

    /** `ContextBlockSplitterFinishBlock`. */
    fun finishBlock(isFinal: Boolean) {
        if (blockSize < minBlockSize) blockSize = minBlockSize
        if (numBlocks == 0) {
            split.lengths[0] = blockSize
            split.types[0] = 0
            for (i in 0 until numContexts) {
                lastEntropy[i] = BrotliFastLog.bitsEntropy(histograms[i].data, 0, alphabetSize)
                lastEntropy[numContexts + i] = lastEntropy[i]
            }
            ++numBlocks
            ++split.numTypes
            currHistogramIx += numContexts
            if (currHistogramIx < histogramsSize) clearCurrent()
            blockSize = 0
        } else if (blockSize > 0) {
            val entropy = DoubleArray(numContexts)
            val combinedEntropy = DoubleArray(2 * numContexts)
            val diff = DoubleArray(2)
            for (i in 0 until numContexts) {
                val currHistoIx = currHistogramIx + i
                entropy[i] = BrotliFastLog.bitsEntropy(histograms[currHistoIx].data, 0, alphabetSize)
                for (j in 0 until 2) {
                    val jx = j * numContexts + i
                    val lastIx = lastHistogramIx[j] + i
                    combinedHisto[jx].copyFrom(histograms[currHistoIx])
                    combinedHisto[jx].addHistogram(histograms[lastIx])
                    combinedEntropy[jx] = BrotliFastLog.bitsEntropy(combinedHisto[jx].data, 0, alphabetSize)
                    diff[j] += combinedEntropy[jx] - entropy[i] - lastEntropy[jx]
                }
            }
            if (split.numTypes < maxBlockTypes && diff[0] > splitThreshold && diff[1] > splitThreshold) {
                split.lengths[numBlocks] = blockSize
                split.types[numBlocks] = split.numTypes.toByte()
                lastHistogramIx[1] = lastHistogramIx[0]
                lastHistogramIx[0] = split.numTypes * numContexts
                for (i in 0 until numContexts) {
                    lastEntropy[numContexts + i] = lastEntropy[i]
                    lastEntropy[i] = entropy[i]
                }
                ++numBlocks
                ++split.numTypes
                currHistogramIx += numContexts
                if (currHistogramIx < histogramsSize) clearCurrent()
                blockSize = 0
                mergeLastCount = 0
                targetBlockSize = minBlockSize
            } else if (diff[1] < diff[0] - 20.0) {
                split.lengths[numBlocks] = blockSize
                split.types[numBlocks] = split.types[numBlocks - 2]
                val t = lastHistogramIx[0]
                lastHistogramIx[0] = lastHistogramIx[1]
                lastHistogramIx[1] = t
                for (i in 0 until numContexts) {
                    histograms[lastHistogramIx[0] + i].copyFrom(combinedHisto[numContexts + i])
                    lastEntropy[numContexts + i] = lastEntropy[i]
                    lastEntropy[i] = combinedEntropy[numContexts + i]
                    histograms[currHistogramIx + i].clear()
                }
                ++numBlocks
                blockSize = 0
                mergeLastCount = 0
                targetBlockSize = minBlockSize
            } else {
                split.lengths[numBlocks - 1] += blockSize
                for (i in 0 until numContexts) {
                    histograms[lastHistogramIx[0] + i].copyFrom(combinedHisto[i])
                    lastEntropy[i] = combinedEntropy[i]
                    if (split.numTypes == 1) lastEntropy[numContexts + i] = lastEntropy[i]
                    histograms[currHistogramIx + i].clear()
                }
                blockSize = 0
                if (++mergeLastCount > 1) targetBlockSize += minBlockSize
            }
        }
        if (isFinal) {
            histogramsSize = split.numTypes * numContexts
            split.numBlocks = numBlocks
        }
    }

    /** `ClearHistograms` of the current block type's contexts. */
    private fun clearCurrent() {
        for (i in 0 until numContexts) histograms[currHistogramIx + i].clear()
    }

    /** `ContextBlockSplitterAddSymbol`. */
    fun addSymbol(symbol: Int, context: Int) {
        histograms[currHistogramIx + context].add(symbol)
        ++blockSize
        if (blockSize == targetBlockSize) finishBlock(false)
    }
}

/** The greedy meta-block builder of qualities 4 to 9: metablock.c. */
internal object BrotliMetaBlockGreedy {
    /**
     * Split literals (per static context when [numContexts] > 1), commands and distances of
     * [nCommands] commands into blocks greedily, filling [mb]: `BrotliBuildMetaBlockGreedy`.
     */
    fun build(
        ringbuffer: ByteArray, startPos: Long, mask: Int, prevByteIn: Int, prevByte2In: Int,
        literalContextMode: Int, numContexts: Int, staticContextMap: IntArray?,
        commands: BrotliCommands, nCommands: Int, mb: MetaBlockSplit,
    ) {
        var numLiterals = 0
        for (i in 0 until nCommands) numLiterals += commands.insertLen[i]
        var plain: BrotliBlockSplitter? = null
        var ctx: BrotliContextBlockSplitter? = null
        if (numContexts == 1) {
            val n = minOf(numLiterals / 512 + 1, BrotliConstants.MAX_NUMBER_OF_BLOCK_TYPES + 1)
            mb.literalHistograms = Array(n) { HistogramLiteral() }
            plain = BrotliBlockSplitter(256, 512, 400.0, numLiterals, mb.literalSplit, mb.literalHistograms)
        } else {
            val n = BrotliContextBlockSplitter.histogramCount(numLiterals, numContexts, 512)
            mb.literalHistograms = Array(n) { HistogramLiteral() }
            ctx = BrotliContextBlockSplitter(256, numContexts, 512, 400.0, numLiterals, mb.literalSplit, mb.literalHistograms)
        }
        mb.commandHistograms = Array(minOf(nCommands / 1024 + 1, BrotliConstants.MAX_NUMBER_OF_BLOCK_TYPES + 1)) { HistogramCommand() }
        val cmdBlocks = BrotliBlockSplitter(
            BrotliConstants.NUM_COMMAND_SYMBOLS, 1024, 500.0, nCommands, mb.commandSplit, mb.commandHistograms,
        )
        mb.distanceHistograms = Array(minOf(nCommands / 512 + 1, BrotliConstants.MAX_NUMBER_OF_BLOCK_TYPES + 1)) { HistogramDistance() }
        val distBlocks = BrotliBlockSplitter(64, 512, 100.0, nCommands, mb.distanceSplit, mb.distanceHistograms)

        var pos = startPos
        var prevByte = prevByteIn
        var prevByte2 = prevByte2In
        for (i in 0 until nCommands) {
            cmdBlocks.addSymbol(commands.cmdPrefix[i])
            for (j in commands.insertLen[i] downTo 1) {
                val literal = ringbuffer[pos.toInt() and mask].toInt() and 0xFF
                if (plain != null) {
                    plain.addSymbol(literal)
                } else {
                    val context = BrotliEncoderTables.context(prevByte, prevByte2, literalContextMode)
                    ctx!!.addSymbol(literal, staticContextMap!![context])
                }
                prevByte2 = prevByte
                prevByte = literal
                ++pos
            }
            val copyLen = commands.copyLen(i)
            pos += copyLen
            if (copyLen != 0) {
                prevByte2 = ringbuffer[(pos - 2).toInt() and mask].toInt() and 0xFF
                prevByte = ringbuffer[(pos - 1).toInt() and mask].toInt() and 0xFF
                if (commands.cmdPrefix[i] >= 128) distBlocks.addSymbol(commands.distPrefix[i] and 0x3FF)
            }
        }
        if (plain != null) {
            plain.finishBlock(true)
            mb.literalHistogramsSize = plain.histogramsSize
        } else {
            ctx!!.finishBlock(true)
            mb.literalHistogramsSize = ctx.histogramsSize
        }
        cmdBlocks.finishBlock(true)
        mb.commandHistogramsSize = cmdBlocks.histogramsSize
        distBlocks.finishBlock(true)
        mb.distanceHistogramsSize = distBlocks.histogramsSize
        if (numContexts > 1) mapStaticContexts(numContexts, staticContextMap!!, mb)
    }

    /** Literal context map sending each type's contexts to its own histograms: `MapStaticContexts`. */
    private fun mapStaticContexts(numContexts: Int, staticContextMap: IntArray, mb: MetaBlockSplit) {
        val bits = BrotliConstants.LITERAL_CONTEXT_BITS
        mb.literalContextMapSize = mb.literalSplit.numTypes shl bits
        mb.literalContextMap = IntArray(mb.literalContextMapSize)
        for (i in 0 until mb.literalSplit.numTypes) {
            val offset = i * numContexts
            for (j in 0 until (1 shl bits)) mb.literalContextMap[(i shl bits) + j] = offset + staticContextMap[j]
        }
    }

    /** Smooth every histogram of [mb] for run-length coding: `BrotliOptimizeHistograms`. */
    fun optimizeHistograms(numDistanceCodes: Int, mb: MetaBlockSplit) {
        val goodForRle = ByteArray(BrotliConstants.NUM_COMMAND_SYMBOLS)
        for (i in 0 until mb.literalHistogramsSize) {
            BrotliEntropyEncode.optimizeHuffmanCountsForRle(256, mb.literalHistograms[i].data, 0, goodForRle)
        }
        for (i in 0 until mb.commandHistogramsSize) {
            BrotliEntropyEncode.optimizeHuffmanCountsForRle(
                BrotliConstants.NUM_COMMAND_SYMBOLS, mb.commandHistograms[i].data, 0, goodForRle,
            )
        }
        for (i in 0 until mb.distanceHistogramsSize) {
            BrotliEntropyEncode.optimizeHuffmanCountsForRle(numDistanceCodes, mb.distanceHistograms[i].data, 0, goodForRle)
        }
    }
}
