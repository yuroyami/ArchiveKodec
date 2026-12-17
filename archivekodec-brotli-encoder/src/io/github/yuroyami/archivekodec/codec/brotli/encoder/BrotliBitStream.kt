/*
 * Ported from brotli 1.1.0 (c/enc: brotli_bit_stream.c).
 *
 * Copyright 2014 Google Inc. All Rights Reserved.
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

import io.github.yuroyami.archivekodec.codec.brotli.BrotliBitWriter
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants.CODE_LENGTH_CODES
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants.NUM_BLOCK_LEN_SYMBOLS
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants.NUM_COMMAND_SYMBOLS
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants.NUM_LITERAL_SYMBOLS
import io.github.yuroyami.archivekodec.codec.brotli.BrotliFastLog
import io.github.yuroyami.archivekodec.codec.brotli.BrotliTreeWriter
import io.github.yuroyami.archivekodec.codec.brotli.HuffmanTreePool

/** Block type codes relative to the last two types: `BlockTypeCodeCalculator`. */
internal class BlockTypeCodeCalculator {
    private var lastType = 1
    private var secondLastType = 0

    /** `NextBlockTypeCode`. */
    fun next(type: Int): Int {
        val code = if (type == lastType + 1) 1 else if (type == secondLastType) 0 else type + 2
        secondLastType = lastType
        lastType = type
        return code
    }
}

/** The prefix codes of one category's block switches: `BlockSplitCode`. */
internal class BlockSplitCode {
    val typeCodeCalculator = BlockTypeCodeCalculator()
    val typeDepths = ByteArray(BrotliConstants.MAX_BLOCK_TYPE_SYMBOLS)
    val typeBits = IntArray(BrotliConstants.MAX_BLOCK_TYPE_SYMBOLS)
    val lengthDepths = ByteArray(NUM_BLOCK_LEN_SYMBOLS)
    val lengthBits = IntArray(NUM_BLOCK_LEN_SYMBOLS)
}

/**
 * Encodes one category (literals, commands or distances) symbol by symbol with the code of the
 * current block type, writing block switches as blocks end: `BlockEncoder`.
 */
internal class BlockEncoder(
    private val histogramLength: Int,
    private val numBlockTypes: Int,
    private val split: BlockSplit,
) {
    private val numBlocks = split.numBlocks
    val blockSplitCode = BlockSplitCode()
    private var blockIx = 0
    private var blockLen = if (numBlocks == 0) 0 else split.lengths[0]
    private var entropyIx = 0
    var depths = ByteArray(0)
    var bits = IntArray(0)

    /** `BuildAndStoreBlockSwitchEntropyCodes`. */
    fun buildAndStoreBlockSwitchEntropyCodes(tree: HuffmanTreePool, w: BrotliBitWriter) {
        BrotliBitStream.buildAndStoreBlockSplitCode(split.types, split.lengths, numBlocks, numBlockTypes, tree, blockSplitCode, w)
    }

    /** A code per histogram, written to the stream: `BuildAndStoreEntropyCodes*`. */
    fun buildAndStoreEntropyCodes(
        histograms: Array<out BrotliHistogram>, histogramsSize: Int, alphabetSize: Int, tree: HuffmanTreePool, w: BrotliBitWriter,
    ) {
        val tableSize = histogramsSize * histogramLength
        depths = ByteArray(tableSize)
        bits = IntArray(tableSize)
        for (i in 0 until histogramsSize) {
            val ix = i * histogramLength
            BrotliTreeWriter.buildAndStoreHuffmanTree(histograms[i].data, 0, histogramLength, alphabetSize, tree, depths, ix, bits, ix, w)
        }
    }

    /** `StoreSymbol`. */
    fun storeSymbol(symbol: Int, w: BrotliBitWriter) {
        if (blockLen == 0) {
            val ix = ++blockIx
            val len = split.lengths[ix]
            val type = split.type(ix)
            blockLen = len
            entropyIx = type * histogramLength
            BrotliBitStream.storeBlockSwitch(blockSplitCode, len, type, false, w)
        }
        --blockLen
        val ix = entropyIx + symbol
        w.writeBits(depths[ix].toInt(), bits[ix])
    }

    /** `StoreSymbolWithContext`. */
    fun storeSymbolWithContext(symbol: Int, context: Int, contextMap: IntArray, w: BrotliBitWriter, contextBits: Int) {
        if (blockLen == 0) {
            val ix = ++blockIx
            val len = split.lengths[ix]
            val type = split.type(ix)
            blockLen = len
            entropyIx = type shl contextBits
            BrotliBitStream.storeBlockSwitch(blockSplitCode, len, type, false, w)
        }
        --blockLen
        val histoIx = contextMap[entropyIx + context]
        val ix = histoIx * histogramLength + symbol
        w.writeBits(depths[ix].toInt(), bits[ix])
    }
}

/**
 * The meta-block writers of brotli's brotli_bit_stream.c: headers, context maps, block switches,
 * and the full, trivial, fast and uncompressed meta-blocks ([BrotliTreeWriter] writes the prefix
 * codes).
 */
internal object BrotliBitStream {
    /** `MAX_SIMPLE_DISTANCE_ALPHABET_SIZE`: the distance alphabet with NPOSTFIX = NDIRECT = 0 and 62-bit distances. */
    const val MAX_SIMPLE_DISTANCE_ALPHABET_SIZE = 140
    private const val SYMBOL_BITS = 9


    /** `BlockLengthPrefixCode`. */
    fun blockLengthPrefixCode(len: Int): Int {
        var code = if (len >= 177) (if (len >= 753) 20 else 14) else (if (len >= 41) 7 else 0)
        while (code < NUM_BLOCK_LEN_SYMBOLS - 1 && len >= BrotliConstants.BLOCK_LENGTH_OFFSET[code + 1]) ++code
        return code
    }

    /** Write MNIBBLES and MLEN - 1 of a meta-block of [length] bytes: `BrotliEncodeMlen` and its use. */
    private fun storeMlen(length: Int, w: BrotliBitWriter) {
        val lg = if (length == 1) 1 else BrotliFastLog.log2FloorNonZero(length - 1) + 1
        val mnibbles = (if (lg < 16) 16 else lg + 3) / 4
        w.writeBits(2, mnibbles - 4)
        w.writeBits(mnibbles * 4, length - 1)
    }

    /** The extra bits of command [i]'s insert and copy lengths: `StoreCommandExtra`. */
    fun storeCommandExtra(cmds: BrotliCommands, i: Int, w: BrotliBitWriter) {
        val copylenCode = cmds.copyLenCode(i)
        val inscode = BrotliPrefix.insertLengthCode(cmds.insertLen[i])
        val copycode = BrotliPrefix.copyLengthCode(copylenCode)
        val insnumextra = BrotliPrefix.INS_EXTRA[inscode]
        val insextraval = (cmds.insertLen[i] - BrotliPrefix.INS_BASE[inscode]).toLong()
        val copyextraval = (copylenCode - BrotliPrefix.COPY_BASE[copycode]).toLong()
        val bits = (copyextraval shl insnumextra) or insextraval
        w.writeBits(insnumextra + BrotliPrefix.COPY_EXTRA[copycode], bits)
    }

    /** A number from 0 to 255: `StoreVarLenUint8`. */
    fun storeVarLenUint8(n: Int, w: BrotliBitWriter) {
        if (n == 0) {
            w.writeBits(1, 0)
        } else {
            val nbits = BrotliFastLog.log2FloorNonZero(n)
            w.writeBits(1, 1)
            w.writeBits(3, nbits)
            w.writeBits(nbits, n - (1 shl nbits))
        }
    }

    /** `StoreCompressedMetaBlockHeader`. */
    fun storeCompressedMetaBlockHeader(isFinalBlock: Boolean, length: Int, w: BrotliBitWriter) {
        w.writeBits(1, if (isFinalBlock) 1 else 0)
        if (isFinalBlock) w.writeBits(1, 0)
        storeMlen(length, w)
        if (!isFinalBlock) w.writeBits(1, 0)
    }

    /** `BrotliStoreUncompressedMetaBlockHeader`. */
    fun storeUncompressedMetaBlockHeader(length: Int, w: BrotliBitWriter) {
        w.writeBits(1, 0)
        storeMlen(length, w)
        w.writeBits(1, 1)
    }

    /** The static command code: `StoreStaticCommandHuffmanTree`. */
    fun storeStaticCommandHuffmanTree(w: BrotliBitWriter) {
        w.writeBits(56, 0x0092624416307003L)
        w.writeBits(3, 0)
    }

    /** The static distance code: `StoreStaticDistanceHuffmanTree`. */
    fun storeStaticDistanceHuffmanTree(w: BrotliBitWriter) = w.writeBits(28, 0x0369DC03)

    /** `MoveToFrontTransform`. */
    private fun moveToFrontTransform(vIn: IntArray, vSize: Int, vOut: IntArray) {
        if (vSize == 0) return
        var maxValue = vIn[0]
        for (i in 1 until vSize) if (vIn[i] > maxValue) maxValue = vIn[i]
        val mtf = IntArray(256)
        for (i in 0..maxValue) mtf[i] = i
        val mtfSize = maxValue + 1
        for (i in 0 until vSize) {
            var index = 0
            while (index < mtfSize && mtf[index] != vIn[i]) index++
            vOut[i] = index
            val value = mtf[index]
            for (k in index downTo 1) mtf[k] = mtf[k - 1]
            mtf[0] = value
        }
    }

    /**
     * Replace zero runs of [v] by run-length prefixes (low 9 bits) and extra bits (above), shifting
     * other values by the largest prefix: `RunLengthCodeZeros`. [maxRunLengthPrefix] is in and
     * out; returns the new size.
     */
    private fun runLengthCodeZeros(inSize: Int, v: IntArray, maxRunLengthPrefix: IntArray): Int {
        var maxReps = 0
        var i = 0
        while (i < inSize) {
            var reps = 0
            while (i < inSize && v[i] != 0) ++i
            while (i < inSize && v[i] == 0) { ++reps; ++i }
            maxReps = maxOf(reps, maxReps)
        }
        var maxPrefix = if (maxReps > 0) BrotliFastLog.log2FloorNonZero(maxReps) else 0
        maxPrefix = minOf(maxPrefix, maxRunLengthPrefix[0])
        maxRunLengthPrefix[0] = maxPrefix
        var outSize = 0
        i = 0
        while (i < inSize) {
            if (v[i] != 0) {
                v[outSize] = v[i] + maxPrefix
                ++i
                ++outSize
            } else {
                var reps = 1
                var k = i + 1
                while (k < inSize && v[k] == 0) { ++reps; ++k }
                i += reps
                while (reps != 0) {
                    if (reps < (2 shl maxPrefix)) {
                        val runLengthPrefix = BrotliFastLog.log2FloorNonZero(reps)
                        val extraBits = reps - (1 shl runLengthPrefix)
                        v[outSize] = runLengthPrefix + (extraBits shl 9)
                        ++outSize
                        break
                    } else {
                        val extraBits = (1 shl maxPrefix) - 1
                        v[outSize] = maxPrefix + (extraBits shl 9)
                        reps -= (2 shl maxPrefix) - 1
                        ++outSize
                    }
                }
            }
        }
        return outSize
    }

    /** A context map of [numClusters] clusters, move-to-front and zero-run coded: `EncodeContextMap`. */
    fun encodeContextMap(
        contextMap: IntArray, contextMapSize: Int, numClusters: Int, tree: HuffmanTreePool, w: BrotliBitWriter,
    ) {
        storeVarLenUint8(numClusters - 1, w)
        if (numClusters == 1) return
        val histogram = IntArray(BrotliConstants.MAX_CONTEXT_MAP_SYMBOLS)
        val depths = ByteArray(BrotliConstants.MAX_CONTEXT_MAP_SYMBOLS)
        val bits = IntArray(BrotliConstants.MAX_CONTEXT_MAP_SYMBOLS)
        val rleSymbols = IntArray(contextMapSize)
        val maxRunLengthPrefix = intArrayOf(6)
        moveToFrontTransform(contextMap, contextMapSize, rleSymbols)
        val numRleSymbols = runLengthCodeZeros(contextMapSize, rleSymbols, maxRunLengthPrefix)
        val symbolMask = (1 shl SYMBOL_BITS) - 1
        for (i in 0 until numRleSymbols) ++histogram[rleSymbols[i] and symbolMask]
        val maxPrefix = maxRunLengthPrefix[0]
        val useRle = maxPrefix > 0
        w.writeBits(1, if (useRle) 1 else 0)
        if (useRle) w.writeBits(4, maxPrefix - 1)
        BrotliTreeWriter.buildAndStoreHuffmanTree(histogram, 0, numClusters + maxPrefix, numClusters + maxPrefix, tree, depths, 0, bits, 0, w)
        for (i in 0 until numRleSymbols) {
            val rleSymbol = rleSymbols[i] and symbolMask
            val extraBitsVal = rleSymbols[i] ushr SYMBOL_BITS
            w.writeBits(depths[rleSymbol].toInt(), bits[rleSymbol])
            if (rleSymbol > 0 && rleSymbol <= maxPrefix) w.writeBits(rleSymbol, extraBitsVal)
        }
        w.writeBits(1, 1)
    }

    /** A block switch to [blockType] for [blockLen] symbols: `StoreBlockSwitch`. */
    fun storeBlockSwitch(code: BlockSplitCode, blockLen: Int, blockType: Int, isFirstBlock: Boolean, w: BrotliBitWriter) {
        val typecode = code.typeCodeCalculator.next(blockType)
        if (!isFirstBlock) w.writeBits(code.typeDepths[typecode].toInt(), code.typeBits[typecode])
        val lencode = blockLengthPrefixCode(blockLen)
        w.writeBits(code.lengthDepths[lencode].toInt(), code.lengthBits[lencode])
        w.writeBits(BrotliConstants.BLOCK_LENGTH_NBITS[lencode], blockLen - BrotliConstants.BLOCK_LENGTH_OFFSET[lencode])
    }

    /** The block type and length codes of a split, and its first block's length: `BuildAndStoreBlockSplitCode`. */
    fun buildAndStoreBlockSplitCode(
        types: ByteArray, lengths: IntArray, numBlocks: Int, numTypes: Int,
        tree: HuffmanTreePool, code: BlockSplitCode, w: BrotliBitWriter,
    ) {
        val typeHisto = IntArray(BrotliConstants.MAX_BLOCK_TYPE_SYMBOLS)
        val lengthHisto = IntArray(NUM_BLOCK_LEN_SYMBOLS)
        val calculator = BlockTypeCodeCalculator()
        for (i in 0 until numBlocks) {
            val typeCode = calculator.next(types[i].toInt() and 0xFF)
            if (i != 0) ++typeHisto[typeCode]
            ++lengthHisto[blockLengthPrefixCode(lengths[i])]
        }
        storeVarLenUint8(numTypes - 1, w)
        if (numTypes > 1) {
            BrotliTreeWriter.buildAndStoreHuffmanTree(typeHisto, 0, numTypes + 2, numTypes + 2, tree, code.typeDepths, 0, code.typeBits, 0, w)
            BrotliTreeWriter.buildAndStoreHuffmanTree(
                lengthHisto, 0, NUM_BLOCK_LEN_SYMBOLS, NUM_BLOCK_LEN_SYMBOLS, tree, code.lengthDepths, 0, code.lengthBits, 0, w,
            )
            storeBlockSwitch(code, lengths[0], types[0].toInt() and 0xFF, true, w)
        }
    }

    /** A context map where each block type has its own histogram: `StoreTrivialContextMap`. */
    fun storeTrivialContextMap(numTypes: Int, contextBits: Int, tree: HuffmanTreePool, w: BrotliBitWriter) {
        storeVarLenUint8(numTypes - 1, w)
        if (numTypes > 1) {
            val repeatCode = contextBits - 1
            val repeatBits = (1 shl repeatCode) - 1
            val alphabetSize = numTypes + repeatCode
            val histogram = IntArray(BrotliConstants.MAX_CONTEXT_MAP_SYMBOLS)
            val depths = ByteArray(BrotliConstants.MAX_CONTEXT_MAP_SYMBOLS)
            val bits = IntArray(BrotliConstants.MAX_CONTEXT_MAP_SYMBOLS)
            w.writeBits(1, 1)
            w.writeBits(4, repeatCode - 1)
            histogram[repeatCode] = numTypes
            histogram[0] = 1
            for (i in contextBits until alphabetSize) histogram[i] = 1
            BrotliTreeWriter.buildAndStoreHuffmanTree(histogram, 0, alphabetSize, alphabetSize, tree, depths, 0, bits, 0, w)
            for (i in 0 until numTypes) {
                val code = if (i == 0) 0 else i + contextBits - 1
                w.writeBits(depths[code].toInt(), bits[code])
                w.writeBits(depths[repeatCode].toInt(), bits[repeatCode])
                w.writeBits(repeatCode, repeatBits)
            }
            w.writeBits(1, 1)
        }
    }

    /**
     * A compressed meta-block with block splits, context maps and a code per histogram of [mb]:
     * `BrotliStoreMetaBlock`. [input] is the ring buffer, read at (position and [mask]).
     */
    fun storeMetaBlock(
        input: ByteArray, startPos: Long, length: Int, mask: Long, prevByteIn: Int, prevByte2In: Int,
        isLast: Boolean, dist: BrotliDistanceParams, literalContextMode: Int,
        commands: BrotliCommands, nCommands: Int, mb: MetaBlockSplit, w: BrotliBitWriter,
    ) {
        var pos = startPos
        var prevByte = prevByteIn
        var prevByte2 = prevByte2In
        val numDistanceSymbols = dist.alphabetSizeMax
        val numEffectiveDistanceSymbols = dist.alphabetSizeLimit
        storeCompressedMetaBlockHeader(isLast, length, w)
        val tree = BrotliTreeWriter.newTree()
        val literalEnc = BlockEncoder(NUM_LITERAL_SYMBOLS, mb.literalSplit.numTypes, mb.literalSplit)
        val commandEnc = BlockEncoder(NUM_COMMAND_SYMBOLS, mb.commandSplit.numTypes, mb.commandSplit)
        val distanceEnc = BlockEncoder(numEffectiveDistanceSymbols, mb.distanceSplit.numTypes, mb.distanceSplit)
        literalEnc.buildAndStoreBlockSwitchEntropyCodes(tree, w)
        commandEnc.buildAndStoreBlockSwitchEntropyCodes(tree, w)
        distanceEnc.buildAndStoreBlockSwitchEntropyCodes(tree, w)
        w.writeBits(2, dist.distancePostfixBits)
        w.writeBits(4, dist.numDirectDistanceCodes ushr dist.distancePostfixBits)
        for (i in 0 until mb.literalSplit.numTypes) w.writeBits(2, literalContextMode)
        if (mb.literalContextMapSize == 0) {
            storeTrivialContextMap(mb.literalHistogramsSize, BrotliConstants.LITERAL_CONTEXT_BITS, tree, w)
        } else {
            encodeContextMap(mb.literalContextMap, mb.literalContextMapSize, mb.literalHistogramsSize, tree, w)
        }
        if (mb.distanceContextMapSize == 0) {
            storeTrivialContextMap(mb.distanceHistogramsSize, BrotliConstants.DISTANCE_CONTEXT_BITS, tree, w)
        } else {
            encodeContextMap(mb.distanceContextMap, mb.distanceContextMapSize, mb.distanceHistogramsSize, tree, w)
        }
        literalEnc.buildAndStoreEntropyCodes(mb.literalHistograms, mb.literalHistogramsSize, NUM_LITERAL_SYMBOLS, tree, w)
        commandEnc.buildAndStoreEntropyCodes(mb.commandHistograms, mb.commandHistogramsSize, NUM_COMMAND_SYMBOLS, tree, w)
        distanceEnc.buildAndStoreEntropyCodes(mb.distanceHistograms, mb.distanceHistogramsSize, numDistanceSymbols, tree, w)
        for (i in 0 until nCommands) {
            val cmdCode = commands.cmdPrefix[i]
            commandEnc.storeSymbol(cmdCode, w)
            storeCommandExtra(commands, i, w)
            if (mb.literalContextMapSize == 0) {
                for (j in commands.insertLen[i] downTo 1) {
                    literalEnc.storeSymbol(input[(pos and mask).toInt()].toInt() and 0xFF, w)
                    ++pos
                }
            } else {
                for (j in commands.insertLen[i] downTo 1) {
                    val context = BrotliEncoderTables.context(prevByte, prevByte2, literalContextMode)
                    val literal = input[(pos and mask).toInt()].toInt() and 0xFF
                    literalEnc.storeSymbolWithContext(literal, context, mb.literalContextMap, w, BrotliConstants.LITERAL_CONTEXT_BITS)
                    prevByte2 = prevByte
                    prevByte = literal
                    ++pos
                }
            }
            val copyLen = commands.copyLen(i)
            pos += copyLen
            if (copyLen != 0) {
                prevByte2 = input[((pos - 2) and mask).toInt()].toInt() and 0xFF
                prevByte = input[((pos - 1) and mask).toInt()].toInt() and 0xFF
                if (cmdCode >= 128) {
                    val distCode = commands.distPrefix[i] and 0x3FF
                    val distNumExtra = commands.distPrefix[i] ushr 10
                    val distExtra = commands.distExtra[i]
                    if (mb.distanceContextMapSize == 0) {
                        distanceEnc.storeSymbol(distCode, w)
                    } else {
                        val context = commands.distanceContext(i)
                        distanceEnc.storeSymbolWithContext(
                            distCode, context, mb.distanceContextMap, w, BrotliConstants.DISTANCE_CONTEXT_BITS,
                        )
                    }
                    w.writeBits(distNumExtra, distExtra)
                }
            }
        }
        if (isLast) w.jumpToByteBoundary()
    }

    /** One histogram per category over the commands: `BuildHistograms`. */
    private fun buildHistograms(
        input: ByteArray, startPos: Long, mask: Long, commands: BrotliCommands, nCommands: Int,
        litHisto: BrotliHistogram, cmdHisto: BrotliHistogram, distHisto: BrotliHistogram,
    ) {
        var pos = startPos
        for (i in 0 until nCommands) {
            cmdHisto.add(commands.cmdPrefix[i])
            for (j in commands.insertLen[i] downTo 1) {
                litHisto.add(input[(pos and mask).toInt()].toInt() and 0xFF)
                ++pos
            }
            val copyLen = commands.copyLen(i)
            pos += copyLen
            if (copyLen != 0 && commands.cmdPrefix[i] >= 128) distHisto.add(commands.distPrefix[i] and 0x3FF)
        }
    }

    /** The commands with one code per category: `StoreDataWithHuffmanCodes`. */
    private fun storeDataWithHuffmanCodes(
        input: ByteArray, startPos: Long, mask: Long, commands: BrotliCommands, nCommands: Int,
        litDepth: ByteArray, litBits: IntArray, cmdDepth: ByteArray, cmdBits: IntArray,
        distDepth: ByteArray, distBits: IntArray, w: BrotliBitWriter,
    ) {
        var pos = startPos
        for (i in 0 until nCommands) {
            val cmdCode = commands.cmdPrefix[i]
            w.writeBits(cmdDepth[cmdCode].toInt(), cmdBits[cmdCode])
            storeCommandExtra(commands, i, w)
            for (j in commands.insertLen[i] downTo 1) {
                val literal = input[(pos and mask).toInt()].toInt() and 0xFF
                w.writeBits(litDepth[literal].toInt(), litBits[literal])
                ++pos
            }
            val copyLen = commands.copyLen(i)
            pos += copyLen
            if (copyLen != 0 && cmdCode >= 128) {
                val distCode = commands.distPrefix[i] and 0x3FF
                val distNumExtra = commands.distPrefix[i] ushr 10
                w.writeBits(distDepth[distCode].toInt(), distBits[distCode])
                w.writeBits(distNumExtra, commands.distExtra[i])
            }
        }
    }

    /** A compressed meta-block with one histogram-built code per category: `BrotliStoreMetaBlockTrivial`. */
    fun storeMetaBlockTrivial(
        input: ByteArray, startPos: Long, length: Int, mask: Long, isLast: Boolean, dist: BrotliDistanceParams,
        commands: BrotliCommands, nCommands: Int, w: BrotliBitWriter,
    ) {
        val litHisto = HistogramLiteral()
        val cmdHisto = HistogramCommand()
        val distHisto = HistogramDistance()
        val litDepth = ByteArray(NUM_LITERAL_SYMBOLS)
        val litBits = IntArray(NUM_LITERAL_SYMBOLS)
        val cmdDepth = ByteArray(NUM_COMMAND_SYMBOLS)
        val cmdBits = IntArray(NUM_COMMAND_SYMBOLS)
        val distDepth = ByteArray(MAX_SIMPLE_DISTANCE_ALPHABET_SIZE)
        val distBits = IntArray(MAX_SIMPLE_DISTANCE_ALPHABET_SIZE)
        val tree = BrotliTreeWriter.newTree()
        storeCompressedMetaBlockHeader(isLast, length, w)
        buildHistograms(input, startPos, mask, commands, nCommands, litHisto, cmdHisto, distHisto)
        w.writeBits(13, 0)
        BrotliTreeWriter.buildAndStoreHuffmanTree(litHisto.data, 0, NUM_LITERAL_SYMBOLS, NUM_LITERAL_SYMBOLS, tree, litDepth, 0, litBits, 0, w)
        BrotliTreeWriter.buildAndStoreHuffmanTree(cmdHisto.data, 0, NUM_COMMAND_SYMBOLS, NUM_COMMAND_SYMBOLS, tree, cmdDepth, 0, cmdBits, 0, w)
        BrotliTreeWriter.buildAndStoreHuffmanTree(
            distHisto.data, 0, MAX_SIMPLE_DISTANCE_ALPHABET_SIZE, dist.alphabetSizeMax, tree, distDepth, 0, distBits, 0, w,
        )
        storeDataWithHuffmanCodes(input, startPos, mask, commands, nCommands, litDepth, litBits, cmdDepth, cmdBits, distDepth, distBits, w)
        if (isLast) w.jumpToByteBoundary()
    }

    /**
     * A compressed meta-block with fast-built codes, or static command and distance codes for at
     * most 128 commands: `BrotliStoreMetaBlockFast`.
     */
    fun storeMetaBlockFast(
        input: ByteArray, startPos: Long, length: Int, mask: Long, isLast: Boolean, dist: BrotliDistanceParams,
        commands: BrotliCommands, nCommands: Int, w: BrotliBitWriter,
    ) {
        val numDistanceSymbols = dist.alphabetSizeMax
        val distanceAlphabetBits = BrotliFastLog.log2FloorNonZero(numDistanceSymbols - 1) + 1
        val tree = BrotliTreeWriter.newTree()
        val litDepth = ByteArray(NUM_LITERAL_SYMBOLS)
        val litBits = IntArray(NUM_LITERAL_SYMBOLS)
        storeCompressedMetaBlockHeader(isLast, length, w)
        w.writeBits(13, 0)
        if (nCommands <= 128) {
            val histogram = IntArray(NUM_LITERAL_SYMBOLS)
            var pos = startPos
            var numLiterals = 0L
            for (i in 0 until nCommands) {
                for (j in commands.insertLen[i] downTo 1) {
                    ++histogram[input[(pos and mask).toInt()].toInt() and 0xFF]
                    ++pos
                }
                numLiterals += commands.insertLen[i]
                pos += commands.copyLen(i)
            }
            BrotliTreeWriter.buildAndStoreHuffmanTreeFast(tree, histogram, numLiterals, 8, litDepth, litBits, w)
            storeStaticCommandHuffmanTree(w)
            storeStaticDistanceHuffmanTree(w)
            storeDataWithHuffmanCodes(
                input, startPos, mask, commands, nCommands, litDepth, litBits,
                STATIC_COMMAND_DEPTH, BrotliEncoderTables.STATIC_COMMAND_CODE_BITS,
                STATIC_DISTANCE_DEPTH, BrotliEncoderTables.STATIC_DISTANCE_CODE_BITS, w,
            )
        } else {
            val litHisto = HistogramLiteral()
            val cmdHisto = HistogramCommand()
            val distHisto = HistogramDistance()
            val cmdDepth = ByteArray(NUM_COMMAND_SYMBOLS)
            val cmdBits = IntArray(NUM_COMMAND_SYMBOLS)
            val distDepth = ByteArray(MAX_SIMPLE_DISTANCE_ALPHABET_SIZE)
            val distBits = IntArray(MAX_SIMPLE_DISTANCE_ALPHABET_SIZE)
            buildHistograms(input, startPos, mask, commands, nCommands, litHisto, cmdHisto, distHisto)
            BrotliTreeWriter.buildAndStoreHuffmanTreeFast(tree, litHisto.data, litHisto.totalCount, 8, litDepth, litBits, w)
            BrotliTreeWriter.buildAndStoreHuffmanTreeFast(tree, cmdHisto.data, cmdHisto.totalCount, 10, cmdDepth, cmdBits, w)
            BrotliTreeWriter.buildAndStoreHuffmanTreeFast(tree, distHisto.data, distHisto.totalCount, distanceAlphabetBits, distDepth, distBits, w)
            storeDataWithHuffmanCodes(input, startPos, mask, commands, nCommands, litDepth, litBits, cmdDepth, cmdBits, distDepth, distBits, w)
        }
        if (isLast) w.jumpToByteBoundary()
    }

    private val STATIC_COMMAND_DEPTH = ByteArray(NUM_COMMAND_SYMBOLS) { BrotliEncoderTables.STATIC_COMMAND_CODE_DEPTH[it].toByte() }
    private val STATIC_DISTANCE_DEPTH = ByteArray(64) { BrotliEncoderTables.STATIC_DISTANCE_CODE_DEPTH[it].toByte() }

    /**
     * [len] bytes of the ring buffer [input] from [position] stored raw, followed by an empty last
     * meta-block when [isFinalBlock]: `BrotliStoreUncompressedMetaBlock`.
     */
    fun storeUncompressedMetaBlock(
        isFinalBlock: Boolean, input: ByteArray, position: Long, mask: Long, lenIn: Int, w: BrotliBitWriter,
    ) {
        var len = lenIn
        var maskedPos = (position and mask).toInt()
        storeUncompressedMetaBlockHeader(len, w)
        w.jumpToByteBoundary()
        if (maskedPos + len > mask + 1) {
            val len1 = (mask + 1 - maskedPos).toInt()
            w.copyBytes(input, maskedPos, len1)
            len -= len1
            maskedPos = 0
        }
        w.copyBytes(input, maskedPos, len)
        w.prepareStorage()
        if (isFinalBlock) {
            w.writeBits(1, 1)
            w.writeBits(1, 1)
            w.jumpToByteBoundary()
        }
    }
}
