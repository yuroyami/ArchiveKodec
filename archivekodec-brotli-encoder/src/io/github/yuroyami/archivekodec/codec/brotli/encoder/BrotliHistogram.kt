/*
 * Ported from brotli 1.1.0 (c/enc: histogram.c, histogram_inc.h).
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

/** A histogram of symbol counts with its total and cached bit cost: histogram_inc.h's `Histogram`. */
internal open class BrotliHistogram(val dataSize: Int) {
    val data = IntArray(dataSize)
    var totalCount = 0L
    var bitCost = Double.POSITIVE_INFINITY

    /** `HistogramClear`. */
    fun clear() {
        data.fill(0)
        totalCount = 0
        bitCost = Double.POSITIVE_INFINITY
    }

    /** `HistogramAdd`. */
    fun add(value: Int) {
        ++data[value]
        ++totalCount
    }

    /** `HistogramAddVector` over bytes. */
    fun addVector(p: ByteArray, offset: Int, n: Int) {
        totalCount += n
        for (i in offset until offset + n) ++data[p[i].toInt() and 0xFF]
    }

    /** `HistogramAddVector` over 16-bit symbols held in Ints. */
    fun addVector(p: IntArray, offset: Int, n: Int) {
        totalCount += n
        for (i in offset until offset + n) ++data[p[i]]
    }

    /** `HistogramAddHistogram`. */
    fun addHistogram(v: BrotliHistogram) {
        totalCount += v.totalCount
        for (i in 0 until dataSize) data[i] += v.data[i]
    }

    /** Copy [v]'s counts, total and cost into this one. */
    fun copyFrom(v: BrotliHistogram) {
        v.data.copyInto(data)
        totalCount = v.totalCount
        bitCost = v.bitCost
    }
}

/** Histogram over the 256 literals: `HistogramLiteral`. */
internal class HistogramLiteral : BrotliHistogram(BrotliConstants.NUM_LITERAL_SYMBOLS)

/** Histogram over the 704 insert-and-copy symbols: `HistogramCommand`. */
internal class HistogramCommand : BrotliHistogram(BrotliConstants.NUM_COMMAND_SYMBOLS)

/** Histogram over the 544 distance symbols brotli's encoder allows: `HistogramDistance`. */
internal class HistogramDistance : BrotliHistogram(NUM_HISTOGRAM_DISTANCE_SYMBOLS) {
    /** The distance alphabet size. */
    companion object {
        /** `BROTLI_NUM_HISTOGRAM_DISTANCE_SYMBOLS`. */
        const val NUM_HISTOGRAM_DISTANCE_SYMBOLS = 544
    }
}

/** Block types and lengths of one category, in order: block_splitter.h's `BlockSplit`. */
internal class BlockSplit {
    var numTypes = 0
    var numBlocks = 0
    var types = ByteArray(0)
    var lengths = IntArray(0)

    /** Make room for [n] blocks, keeping the first [numBlocks]. */
    fun ensureCapacity(n: Int) {
        if (n > types.size) types = types.copyOf(maxOf(n, types.size * 2))
        if (n > lengths.size) lengths = lengths.copyOf(maxOf(n, lengths.size * 2))
    }

    /** The type of block [i] as an unsigned value. */
    fun type(i: Int): Int = types[i].toInt() and 0xFF
}

/**
 * Everything `BrotliStoreMetaBlock` writes besides the commands: the three block splits, the
 * literal and distance context maps (empty for a trivial map) and the histograms they index.
 */
internal class MetaBlockSplit {
    val literalSplit = BlockSplit()
    val commandSplit = BlockSplit()
    val distanceSplit = BlockSplit()
    var literalContextMap = IntArray(0)
    var literalContextMapSize = 0
    var distanceContextMap = IntArray(0)
    var distanceContextMapSize = 0
    var literalHistograms: Array<HistogramLiteral> = emptyArray()
    var literalHistogramsSize = 0
    var commandHistograms: Array<HistogramCommand> = emptyArray()
    var commandHistogramsSize = 0
    var distanceHistograms: Array<HistogramDistance> = emptyArray()
    var distanceHistogramsSize = 0
}

/** Walks a [BlockSplit] symbol by symbol: histogram.c's `BlockSplitIterator`. */
internal class BlockSplitIterator(private val split: BlockSplit) {
    private var idx = 0
    var type = 0
        private set
    private var length = if (split.lengths.isNotEmpty()) split.lengths[0] else 0

    /** `BlockSplitIteratorNext`. */
    fun next() {
        if (length == 0) {
            ++idx
            type = split.type(idx)
            length = split.lengths[idx]
        }
        --length
    }
}

/** Histograms per block type and context of a command sequence: histogram.c. */
internal object BrotliHistograms {
    /**
     * Count literals (per block type and, with [contextModes], per context), commands and
     * distances (per block type and distance context) of [cmds]: `BrotliBuildHistogramsWithContext`.
     */
    fun buildHistogramsWithContext(
        cmds: BrotliCommands, numCommands: Int,
        literalSplit: BlockSplit, insertAndCopySplit: BlockSplit, distSplit: BlockSplit,
        ringbuffer: ByteArray, startPos: Long, mask: Long, prevByteIn: Int, prevByte2In: Int,
        contextModes: IntArray?,
        literalHistograms: Array<HistogramLiteral>,
        insertAndCopyHistograms: Array<HistogramCommand>,
        copyDistHistograms: Array<HistogramDistance>,
    ) {
        var pos = startPos
        var prevByte = prevByteIn
        var prevByte2 = prevByte2In
        val literalIt = BlockSplitIterator(literalSplit)
        val insertAndCopyIt = BlockSplitIterator(insertAndCopySplit)
        val distIt = BlockSplitIterator(distSplit)
        for (i in 0 until numCommands) {
            insertAndCopyIt.next()
            insertAndCopyHistograms[insertAndCopyIt.type].add(cmds.cmdPrefix[i])
            for (j in cmds.insertLen[i] downTo 1) {
                literalIt.next()
                var context = literalIt.type
                if (contextModes != null) {
                    context = (context shl BrotliConstants.LITERAL_CONTEXT_BITS) +
                        BrotliEncoderTables.context(prevByte, prevByte2, contextModes[context])
                }
                val literal = ringbuffer[(pos and mask).toInt()].toInt() and 0xFF
                literalHistograms[context].add(literal)
                prevByte2 = prevByte
                prevByte = literal
                ++pos
            }
            val copyLen = cmds.copyLen(i)
            pos += copyLen
            if (copyLen != 0) {
                prevByte2 = ringbuffer[((pos - 2) and mask).toInt()].toInt() and 0xFF
                prevByte = ringbuffer[((pos - 1) and mask).toInt()].toInt() and 0xFF
                if (cmds.cmdPrefix[i] >= 128) {
                    distIt.next()
                    val context = (distIt.type shl BrotliConstants.DISTANCE_CONTEXT_BITS) + cmds.distanceContext(i)
                    copyDistHistograms[context].add(cmds.distPrefix[i] and 0x3FF)
                }
            }
        }
    }
}
