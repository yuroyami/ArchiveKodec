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
package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants.CODE_LENGTH_CODES
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants.NUM_COMMAND_SYMBOLS

/**
 * The prefix-code writers of brotli's brotli_bit_stream.c that every quality uses: simple and
 * complex prefix codes, the fast builder's, and the stream header.
 */
@InternalArchiveKodecApi
public object BrotliTreeWriter {
    private const val MAX_HUFFMAN_TREE_SIZE = 2 * NUM_COMMAND_SYMBOLS + 1
    private val STORAGE_ORDER = intArrayOf(1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15)
    private val CODE_LENGTH_CODE_SYMBOLS = intArrayOf(0, 7, 3, 2, 1, 15)
    private val CODE_LENGTH_CODE_LENGTHS = intArrayOf(2, 4, 3, 2, 2, 4)

    /** A node pool big enough for any alphabet the writers build codes for. */
    public fun newTree(): HuffmanTreePool = HuffmanTreePool(MAX_HUFFMAN_TREE_SIZE)

    /** The code-length code's lengths: `BrotliStoreHuffmanTreeOfHuffmanTreeToBitMask`. */
    private fun storeHuffmanTreeOfHuffmanTreeToBitMask(numCodes: Int, codeLengthBitdepth: ByteArray, w: BrotliBitWriter) {
        var skipSome = 0
        var codesToStore = CODE_LENGTH_CODES
        if (numCodes > 1) {
            while (codesToStore > 0) {
                if (codeLengthBitdepth[STORAGE_ORDER[codesToStore - 1]].toInt() != 0) break
                --codesToStore
            }
        }
        if (codeLengthBitdepth[STORAGE_ORDER[0]].toInt() == 0 && codeLengthBitdepth[STORAGE_ORDER[1]].toInt() == 0) {
            skipSome = 2
            if (codeLengthBitdepth[STORAGE_ORDER[2]].toInt() == 0) skipSome = 3
        }
        w.writeBits(2, skipSome)
        for (i in skipSome until codesToStore) {
            val l = codeLengthBitdepth[STORAGE_ORDER[i]].toInt()
            w.writeBits(CODE_LENGTH_CODE_LENGTHS[l], CODE_LENGTH_CODE_SYMBOLS[l])
        }
    }

    /** The code-length sequence with the code-length code: `BrotliStoreHuffmanTreeToBitMask`. */
    private fun storeHuffmanTreeToBitMask(
        huffmanTreeSize: Int, huffmanTree: ByteArray, huffmanTreeExtraBits: ByteArray,
        codeLengthBitdepth: ByteArray, codeLengthBitdepthSymbols: IntArray, w: BrotliBitWriter,
    ) {
        for (i in 0 until huffmanTreeSize) {
            val ix = huffmanTree[i].toInt()
            w.writeBits(codeLengthBitdepth[ix].toInt(), codeLengthBitdepthSymbols[ix])
            when (ix) {
                BrotliConstants.REPEAT_PREVIOUS_CODE_LENGTH -> w.writeBits(2, huffmanTreeExtraBits[i].toInt())
                BrotliConstants.REPEAT_ZERO_CODE_LENGTH -> w.writeBits(3, huffmanTreeExtraBits[i].toInt())
            }
        }
    }

    /** A simple prefix code of 2 to 4 [symbols]: `StoreSimpleHuffmanTree`. */
    private fun storeSimpleHuffmanTree(
        depths: ByteArray, depthOffset: Int, symbols: IntArray, numSymbols: Int, maxBits: Int, w: BrotliBitWriter,
    ) {
        w.writeBits(2, 1)
        w.writeBits(2, numSymbols - 1)
        for (i in 0 until numSymbols) {
            for (j in i + 1 until numSymbols) {
                if (depths[depthOffset + symbols[j]] < depths[depthOffset + symbols[i]]) {
                    val t = symbols[j]; symbols[j] = symbols[i]; symbols[i] = t
                }
            }
        }
        for (i in 0 until numSymbols) w.writeBits(maxBits, symbols[i])
        if (numSymbols == 4) w.writeBits(1, if (depths[depthOffset + symbols[0]].toInt() == 1) 1 else 0)
    }

    /** A complex prefix code of the [num] [depths]: `BrotliStoreHuffmanTree`. */
    public fun storeHuffmanTree(depths: ByteArray, depthOffset: Int, num: Int, tree: HuffmanTreePool, w: BrotliBitWriter) {
        val huffmanTree = ByteArray(NUM_COMMAND_SYMBOLS)
        val huffmanTreeExtraBits = ByteArray(NUM_COMMAND_SYMBOLS)
        val codeLengthBitdepth = ByteArray(CODE_LENGTH_CODES)
        val codeLengthBitdepthSymbols = IntArray(CODE_LENGTH_CODES)
        val huffmanTreeHistogram = IntArray(CODE_LENGTH_CODES)
        var numCodes = 0
        var code = 0
        val huffmanTreeSize = BrotliEntropyEncode.writeHuffmanTree(depths, depthOffset, num, huffmanTree, huffmanTreeExtraBits)
        for (i in 0 until huffmanTreeSize) ++huffmanTreeHistogram[huffmanTree[i].toInt()]
        for (i in 0 until CODE_LENGTH_CODES) {
            if (huffmanTreeHistogram[i] != 0) {
                if (numCodes == 0) {
                    code = i
                    numCodes = 1
                } else if (numCodes == 1) {
                    numCodes = 2
                    break
                }
            }
        }
        BrotliEntropyEncode.createHuffmanTree(huffmanTreeHistogram, 0, CODE_LENGTH_CODES, 5, tree, codeLengthBitdepth, 0)
        BrotliEntropyEncode.convertBitDepthsToSymbols(codeLengthBitdepth, 0, CODE_LENGTH_CODES, codeLengthBitdepthSymbols, 0)
        storeHuffmanTreeOfHuffmanTreeToBitMask(numCodes, codeLengthBitdepth, w)
        if (numCodes == 1) codeLengthBitdepth[code] = 0
        storeHuffmanTreeToBitMask(huffmanTreeSize, huffmanTree, huffmanTreeExtraBits, codeLengthBitdepth, codeLengthBitdepthSymbols, w)
    }

    /**
     * Build a code of depth 15 from [histogram] (from [hOffset], [histogramLength] symbols) into
     * [depth] and [bits] and write it for an alphabet of [alphabetSize]: `BuildAndStoreHuffmanTree`.
     */
    public fun buildAndStoreHuffmanTree(
        histogram: IntArray, hOffset: Int, histogramLength: Int, alphabetSize: Int, tree: HuffmanTreePool,
        depth: ByteArray, depthOffset: Int, bits: IntArray, bitsOffset: Int, w: BrotliBitWriter,
    ) {
        var count = 0
        val s4 = IntArray(4)
        for (i in 0 until histogramLength) {
            if (histogram[hOffset + i] != 0) {
                if (count < 4) s4[count] = i else if (count > 4) break
                count++
            }
        }
        var maxBits = 0
        var maxBitsCounter = alphabetSize - 1
        while (maxBitsCounter != 0) {
            maxBitsCounter = maxBitsCounter ushr 1
            ++maxBits
        }
        if (count <= 1) {
            w.writeBits(4, 1)
            w.writeBits(maxBits, s4[0])
            depth[depthOffset + s4[0]] = 0
            bits[bitsOffset + s4[0]] = 0
            return
        }
        depth.fill(0, depthOffset, depthOffset + histogramLength)
        BrotliEntropyEncode.createHuffmanTree(histogram, hOffset, histogramLength, 15, tree, depth, depthOffset)
        BrotliEntropyEncode.convertBitDepthsToSymbols(depth, depthOffset, histogramLength, bits, bitsOffset)
        if (count <= 4) {
            storeSimpleHuffmanTree(depth, depthOffset, s4, count, maxBits, w)
        } else {
            storeHuffmanTree(depth, depthOffset, histogramLength, tree, w)
        }
    }

    /**
     * Build a code of depth 14 from [histogram] (whose counts sum to [histogramTotal]) and write
     * it, a complex one with the static code-length code: `BrotliBuildAndStoreHuffmanTreeFast`.
     */
    public fun buildAndStoreHuffmanTreeFast(
        tree: HuffmanTreePool, histogram: IntArray, histogramTotal: Long, maxBits: Int,
        depth: ByteArray, bits: IntArray, w: BrotliBitWriter,
    ) {
        var count = 0
        val symbols = IntArray(4)
        var length = 0
        var total = histogramTotal
        while (total != 0L) {
            if (histogram[length] != 0) {
                if (count < 4) symbols[count] = length
                ++count
                total -= histogram[length].toLong() and 0xFFFFFFFFL
            }
            ++length
        }
        if (count <= 1) {
            w.writeBits(4, 1)
            w.writeBits(maxBits, symbols[0])
            depth[symbols[0]] = 0
            bits[symbols[0]] = 0
            return
        }
        depth.fill(0, 0, length)
        var countLimit = 1L
        while (!BrotliEntropyEncode.createHuffmanTreeFast(histogram, length, countLimit, tree, depth)) {
            countLimit = (countLimit * 2) and 0xFFFFFFFFL
        }
        BrotliEntropyEncode.convertBitDepthsToSymbols(depth, 0, length, bits, 0)
        if (count <= 4) {
            w.writeBits(2, 1)
            w.writeBits(2, count - 1)
            for (i in 0 until count) {
                for (j in i + 1 until count) {
                    if (depth[symbols[j]] < depth[symbols[i]]) {
                        val t = symbols[j]; symbols[j] = symbols[i]; symbols[i] = t
                    }
                }
            }
            for (i in 0 until count) w.writeBits(maxBits, symbols[i])
            if (count == 4) w.writeBits(1, if (depth[symbols[0]].toInt() == 1) 1 else 0)
        } else {
            var previousValue = 8
            storeStaticCodeLengthCode(w)
            var i = 0
            while (i < length) {
                val value = depth[i].toInt()
                var reps = 1
                var k = i + 1
                while (k < length && depth[k].toInt() == value) { ++reps; ++k }
                i += reps
                if (value == 0) {
                    w.writeBits(BrotliEncoderTables.ZERO_REPS_DEPTH[reps], BrotliEncoderTables.ZERO_REPS_BITS[reps])
                } else {
                    if (previousValue != value) {
                        w.writeBits(BrotliEncoderTables.CODE_LENGTH_DEPTH[value], BrotliEncoderTables.CODE_LENGTH_BITS[value])
                        --reps
                    }
                    if (reps < 3) {
                        while (reps != 0) {
                            reps--
                            w.writeBits(BrotliEncoderTables.CODE_LENGTH_DEPTH[value], BrotliEncoderTables.CODE_LENGTH_BITS[value])
                        }
                    } else {
                        reps -= 3
                        w.writeBits(BrotliEncoderTables.NON_ZERO_REPS_DEPTH[reps], BrotliEncoderTables.NON_ZERO_REPS_BITS[reps])
                    }
                    previousValue = value
                }
            }
        }
    }

    /** The static code-length code: `StoreStaticCodeLengthCode`. */
    private fun storeStaticCodeLengthCode(w: BrotliBitWriter) = w.writeBits(40, 0xFF55555554L)

    /** The stream header for window [lgwin] (10 to 24): `EncodeWindowBits`, as (bits shl 8) or count. */
    public fun encodeWindowBits(lgwin: Int): Int = when {
        lgwin == 16 -> (0 shl 8) or 1
        lgwin == 17 -> (1 shl 8) or 7
        lgwin > 17 -> ((((lgwin - 17) shl 1) or 1) shl 8) or 4
        else -> ((((lgwin - 8) shl 4) or 1) shl 8) or 7
    }
}
