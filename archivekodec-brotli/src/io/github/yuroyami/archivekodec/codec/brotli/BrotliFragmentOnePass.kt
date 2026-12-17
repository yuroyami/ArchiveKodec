/*
 * Ported from brotli 1.1.0 (c/enc: compress_fragment.c).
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
package io.github.yuroyami.archivekodec.codec.brotli

/**
 * State carried between fragments by quality 0: `BrotliOnePassArena` of compress_fragment.h. The
 * command code (64 command and 64 distance symbols in the order the Emit functions use) is the
 * one built from the previous fragment, kept with its serialized form [cmdCode].
 */
internal class BrotliOnePassArena {
    val litDepth = ByteArray(256)
    val litBits = IntArray(256)
    val cmdDepth = ByteArray(128)
    val cmdBits = IntArray(128)
    val cmdHisto = IntArray(128)
    val cmdCode = BrotliBitWriter(512)
    val tree = HuffmanTreePool(2 * BrotliConstants.NUM_LITERAL_SYMBOLS + 1)
    val histogram = IntArray(256)
    val tmpDepth = ByteArray(BrotliConstants.NUM_COMMAND_SYMBOLS)
    val tmpBits = IntArray(64)

    init {
        for (i in DEFAULT_COMMAND_DEPTHS.indices) {
            cmdDepth[i] = DEFAULT_COMMAND_DEPTHS[i].toByte()
            cmdBits[i] = DEFAULT_COMMAND_BITS[i]
        }
        for (i in DEFAULT_COMMAND_CODE.indices) cmdCode.writeBits(8, DEFAULT_COMMAND_CODE[i])
        cmdCode.pos = DEFAULT_COMMAND_CODE_NUM_BITS
    }

    /** The default codes quality 0 starts from: encode.c's `InitCommandPrefixCodes`. */
    private companion object {
        /** `kDefaultCommandDepths` of encode.c's `InitCommandPrefixCodes`; the last four entries are zero. */
        val DEFAULT_COMMAND_DEPTHS = intArrayOf(
            0, 4, 4, 5, 6, 6, 7, 7, 7, 7, 7, 8, 8, 8, 8, 8,
            0, 0, 0, 4, 4, 4, 4, 4, 5, 5, 6, 6, 6, 6, 7, 7,
            7, 7, 10, 10, 10, 10, 10, 10, 0, 4, 4, 5, 5, 5, 6, 6,
            7, 8, 8, 9, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10,
            5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            6, 6, 6, 6, 6, 6, 5, 5, 5, 5, 5, 5, 4, 4, 4, 4,
            4, 4, 4, 5, 5, 5, 5, 5, 5, 6, 6, 7, 7, 7, 8, 10,
            12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12,
        )

        /** `kDefaultCommandBits`; the last four entries are zero. */
        val DEFAULT_COMMAND_BITS = intArrayOf(
            0, 0, 8, 9, 3, 35, 7, 71,
            39, 103, 23, 47, 175, 111, 239, 31,
            0, 0, 0, 4, 12, 2, 10, 6,
            13, 29, 11, 43, 27, 59, 87, 55,
            15, 79, 319, 831, 191, 703, 447, 959,
            0, 14, 1, 25, 5, 21, 19, 51,
            119, 159, 95, 223, 479, 991, 63, 575,
            127, 639, 383, 895, 255, 767, 511, 1023,
            14, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            27, 59, 7, 39, 23, 55, 30, 1, 17, 9, 25, 5, 0, 8, 4, 12,
            2, 10, 6, 21, 13, 29, 3, 19, 11, 15, 47, 31, 95, 63, 127, 255,
            767, 2815, 1791, 3839, 511, 2559, 1535, 3583, 1023, 3071, 2047, 4095,
        )

        /** `kDefaultCommandCode`: the serialized default command and distance codes. */
        val DEFAULT_COMMAND_CODE = intArrayOf(
            0xff, 0x77, 0xd5, 0xbf, 0xe7, 0xde, 0xea, 0x9e, 0x51, 0x5d, 0xde, 0xc6,
            0x70, 0x57, 0xbc, 0x58, 0x58, 0x58, 0xd8, 0xd8, 0x58, 0xd5, 0xcb, 0x8c,
            0xea, 0xe0, 0xc3, 0x87, 0x1f, 0x83, 0xc1, 0x60, 0x1c, 0x67, 0xb2, 0xaa,
            0x06, 0x83, 0xc1, 0x60, 0x30, 0x18, 0xcc, 0xa1, 0xce, 0x88, 0x54, 0x94,
            0x46, 0xe1, 0xb0, 0xd0, 0x4e, 0xb2, 0xf7, 0x04, 0x00,
        )
        const val DEFAULT_COMMAND_CODE_NUM_BITS = 448
    }
}

/**
 * Quality 0: brotli's compress_fragment.c (`BrotliCompressFragmentFast`), a snappy-like one-pass
 * matcher that writes each command as it is found, with the literal code built from a sample of
 * the input and the command code built from the previous fragment's statistics.
 */
internal object BrotliFragmentOnePass {
    private const val MAX_DISTANCE = (1 shl 18) - BrotliConstants.WINDOW_GAP
    private const val HASH_MUL_32 = 0x1E35A7BDL
    private const val FIRST_BLOCK_SIZE = 3 shl 15
    private const val MERGE_BLOCK_SIZE = 1 shl 16
    private const val INPUT_MARGIN_BYTES = BrotliConstants.WINDOW_GAP
    private const val MIN_MATCH_LEN = 5
    private const val MIN_RATIO = 980

    /** `kCmdHistoSeed`. */
    private val CMD_HISTO_SEED = intArrayOf(
        0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 0, 0, 0, 0,
    )

    /** `Hash`: the top table bits of the 5 bytes at [p] times the multiplier. */
    private fun hash(b: ByteArray, p: Int, shift: Int): Int =
        (((BrotliBytes.load64(b, p) shl 24) * HASH_MUL_32) ushr shift).toInt()

    /** `HashBytesAtOffset`: [hash] of the 5 bytes [offset] bytes into [v]. */
    private fun hashBytesAtOffset(v: Long, offset: Int, shift: Int): Int =
        ((((v ushr (8 * offset)) shl 24) * HASH_MUL_32) ushr shift).toInt()

    /** `IsMatch`: the 5 bytes at [p1] and [p2] are equal. */
    private fun isMatch(b: ByteArray, p1: Int, p2: Int): Boolean =
        BrotliBytes.load32(b, p1) == BrotliBytes.load32(b, p2) && b[p1 + 4] == b[p2 + 4]

    /**
     * Build and write the literal code from (a sample of) the input, weighting the first counts;
     * returns the estimated millibytes per literal: `BuildAndStoreLiteralPrefixCode`.
     */
    private fun buildAndStoreLiteralPrefixCode(
        s: BrotliOnePassArena, input: ByteArray, from: Int, inputSize: Int, w: BrotliBitWriter,
    ): Int {
        val histogram = s.histogram
        histogram.fill(0)
        var histogramTotal: Long
        if (inputSize < (1 shl 15)) {
            for (i in from until from + inputSize) ++histogram[input[i].toInt() and 0xFF]
            histogramTotal = inputSize.toLong()
            for (i in 0 until 256) {
                val adjust = 2 * minOf(histogram[i], 11)
                histogram[i] += adjust
                histogramTotal += adjust
            }
        } else {
            val sampleRate = 29
            var i = 0
            while (i < inputSize) {
                ++histogram[input[from + i].toInt() and 0xFF]
                i += sampleRate
            }
            histogramTotal = ((inputSize + sampleRate - 1) / sampleRate).toLong()
            for (k in 0 until 256) {
                val adjust = 1 + 2 * minOf(histogram[k], 11)
                histogram[k] += adjust
                histogramTotal += adjust
            }
        }
        BrotliTreeWriter.buildAndStoreHuffmanTreeFast(s.tree, histogram, histogramTotal, 8, s.litDepth, s.litBits, w)
        var literalRatio = 0L
        for (i in 0 until 256) {
            if (histogram[i] != 0) literalRatio += histogram[i].toLong() * s.litDepth[i]
        }
        return (literalRatio * 125 / histogramTotal).toInt()
    }

    /** Build the command code from [BrotliOnePassArena.cmdHisto] and write it: `BuildAndStoreCommandPrefixCode`. */
    private fun buildAndStoreCommandPrefixCode(s: BrotliOnePassArena, w: BrotliBitWriter) {
        val histogram = s.cmdHisto
        val depth = s.cmdDepth
        val bits = s.cmdBits
        val tmpDepth = s.tmpDepth
        val tmpBits = s.tmpBits
        tmpDepth.fill(0)
        BrotliEntropyEncode.createHuffmanTree(histogram, 0, 64, 15, s.tree, depth, 0)
        BrotliEntropyEncode.createHuffmanTree(histogram, 64, 64, 14, s.tree, depth, 64)
        depth.copyInto(tmpDepth, 0, 0, 24)
        depth.copyInto(tmpDepth, 24, 40, 48)
        depth.copyInto(tmpDepth, 32, 24, 32)
        depth.copyInto(tmpDepth, 40, 48, 56)
        depth.copyInto(tmpDepth, 48, 32, 40)
        depth.copyInto(tmpDepth, 56, 56, 64)
        BrotliEntropyEncode.convertBitDepthsToSymbols(tmpDepth, 0, 64, tmpBits, 0)
        tmpBits.copyInto(bits, 0, 0, 24)
        tmpBits.copyInto(bits, 24, 32, 40)
        tmpBits.copyInto(bits, 32, 48, 56)
        tmpBits.copyInto(bits, 40, 24, 32)
        tmpBits.copyInto(bits, 48, 40, 48)
        tmpBits.copyInto(bits, 56, 56, 64)
        BrotliEntropyEncode.convertBitDepthsToSymbols(depth, 64, 64, bits, 64)
        tmpDepth.fill(0, 0, 64)
        depth.copyInto(tmpDepth, 0, 0, 8)
        depth.copyInto(tmpDepth, 64, 8, 16)
        depth.copyInto(tmpDepth, 128, 16, 24)
        depth.copyInto(tmpDepth, 192, 24, 32)
        depth.copyInto(tmpDepth, 384, 32, 40)
        for (i in 0 until 8) {
            tmpDepth[128 + 8 * i] = depth[40 + i]
            tmpDepth[256 + 8 * i] = depth[48 + i]
            tmpDepth[448 + 8 * i] = depth[56 + i]
        }
        BrotliTreeWriter.storeHuffmanTree(tmpDepth, 0, BrotliConstants.NUM_COMMAND_SYMBOLS, s.tree, w)
        BrotliTreeWriter.storeHuffmanTree(depth, 64, 64, s.tree, w)
    }

    /** `EmitInsertLen` (insert < 6210). */
    private fun emitInsertLen(insertlen: Int, s: BrotliOnePassArena, w: BrotliBitWriter) {
        val depth = s.cmdDepth
        val bits = s.cmdBits
        val histo = s.cmdHisto
        if (insertlen < 6) {
            val code = insertlen + 40
            w.writeBits(depth[code].toInt(), bits[code])
            ++histo[code]
        } else if (insertlen < 130) {
            val tail = insertlen - 2
            val nbits = BrotliFastLog.log2FloorNonZero(tail) - 1
            val prefix = tail ushr nbits
            val inscode = (nbits shl 1) + prefix + 42
            w.writeBits(depth[inscode].toInt(), bits[inscode])
            w.writeBits(nbits, tail - (prefix shl nbits))
            ++histo[inscode]
        } else if (insertlen < 2114) {
            val tail = insertlen - 66
            val nbits = BrotliFastLog.log2FloorNonZero(tail)
            val code = nbits + 50
            w.writeBits(depth[code].toInt(), bits[code])
            w.writeBits(nbits, tail - (1 shl nbits))
            ++histo[code]
        } else {
            w.writeBits(depth[61].toInt(), bits[61])
            w.writeBits(12, insertlen - 2114)
            ++histo[61]
        }
    }

    /** `EmitLongInsertLen`. */
    private fun emitLongInsertLen(insertlen: Int, s: BrotliOnePassArena, w: BrotliBitWriter) {
        if (insertlen < 22594) {
            w.writeBits(s.cmdDepth[62].toInt(), s.cmdBits[62])
            w.writeBits(14, insertlen - 6210)
            ++s.cmdHisto[62]
        } else {
            w.writeBits(s.cmdDepth[63].toInt(), s.cmdBits[63])
            w.writeBits(24, insertlen - 22594)
            ++s.cmdHisto[63]
        }
    }

    /** `EmitCopyLen`. */
    private fun emitCopyLen(copylen: Int, s: BrotliOnePassArena, w: BrotliBitWriter) {
        val depth = s.cmdDepth
        val bits = s.cmdBits
        val histo = s.cmdHisto
        if (copylen < 10) {
            w.writeBits(depth[copylen + 14].toInt(), bits[copylen + 14])
            ++histo[copylen + 14]
        } else if (copylen < 134) {
            val tail = copylen - 6
            val nbits = BrotliFastLog.log2FloorNonZero(tail) - 1
            val prefix = tail ushr nbits
            val code = (nbits shl 1) + prefix + 20
            w.writeBits(depth[code].toInt(), bits[code])
            w.writeBits(nbits, tail - (prefix shl nbits))
            ++histo[code]
        } else if (copylen < 2118) {
            val tail = copylen - 70
            val nbits = BrotliFastLog.log2FloorNonZero(tail)
            val code = nbits + 28
            w.writeBits(depth[code].toInt(), bits[code])
            w.writeBits(nbits, tail - (1 shl nbits))
            ++histo[code]
        } else {
            w.writeBits(depth[39].toInt(), bits[39])
            w.writeBits(24, copylen - 2118)
            ++histo[39]
        }
    }

    /** `EmitCopyLenLastDistance`. */
    private fun emitCopyLenLastDistance(copylen: Int, s: BrotliOnePassArena, w: BrotliBitWriter) {
        val depth = s.cmdDepth
        val bits = s.cmdBits
        val histo = s.cmdHisto
        if (copylen < 12) {
            w.writeBits(depth[copylen - 4].toInt(), bits[copylen - 4])
            ++histo[copylen - 4]
        } else if (copylen < 72) {
            val tail = copylen - 8
            val nbits = BrotliFastLog.log2FloorNonZero(tail) - 1
            val prefix = tail ushr nbits
            val code = (nbits shl 1) + prefix + 4
            w.writeBits(depth[code].toInt(), bits[code])
            w.writeBits(nbits, tail - (prefix shl nbits))
            ++histo[code]
        } else if (copylen < 136) {
            val tail = copylen - 8
            val code = (tail ushr 5) + 30
            w.writeBits(depth[code].toInt(), bits[code])
            w.writeBits(5, tail and 31)
            w.writeBits(depth[64].toInt(), bits[64])
            ++histo[code]
            ++histo[64]
        } else if (copylen < 2120) {
            val tail = copylen - 72
            val nbits = BrotliFastLog.log2FloorNonZero(tail)
            val code = nbits + 28
            w.writeBits(depth[code].toInt(), bits[code])
            w.writeBits(nbits, tail - (1 shl nbits))
            w.writeBits(depth[64].toInt(), bits[64])
            ++histo[code]
            ++histo[64]
        } else {
            w.writeBits(depth[39].toInt(), bits[39])
            w.writeBits(24, copylen - 2120)
            w.writeBits(depth[64].toInt(), bits[64])
            ++histo[39]
            ++histo[64]
        }
    }

    /** `EmitDistance`. */
    private fun emitDistance(distance: Int, s: BrotliOnePassArena, w: BrotliBitWriter) {
        val d = distance + 3
        val nbits = BrotliFastLog.log2FloorNonZero(d) - 1
        val prefix = (d ushr nbits) and 1
        val offset = (2 + prefix) shl nbits
        val distcode = 2 * (nbits - 1) + prefix + 80
        w.writeBits(s.cmdDepth[distcode].toInt(), s.cmdBits[distcode])
        w.writeBits(nbits, d - offset)
        ++s.cmdHisto[distcode]
    }

    /** `EmitLiterals`. */
    private fun emitLiterals(input: ByteArray, from: Int, len: Int, s: BrotliOnePassArena, w: BrotliBitWriter) {
        val depth = s.litDepth
        val bits = s.litBits
        for (j in from until from + len) {
            val lit = input[j].toInt() and 0xFF
            w.writeBits(depth[lit].toInt(), bits[lit])
        }
    }

    /** A non-last meta-block header: `BrotliStoreMetaBlockHeader` of the fast qualities. */
    fun storeMetaBlockHeader(len: Int, isUncompressed: Boolean, w: BrotliBitWriter) {
        var nibbles = 6
        w.writeBits(1, 0)
        if (len <= (1 shl 16)) nibbles = 4 else if (len <= (1 shl 20)) nibbles = 5
        w.writeBits(2, nibbles - 4)
        w.writeBits(nibbles * 4, len - 1)
        w.writeBits(1, if (isUncompressed) 1 else 0)
    }

    /** Whether the sampled literals of the next block code well with the current code: `ShouldMergeBlock`. */
    private fun shouldMergeBlock(s: BrotliOnePassArena, data: ByteArray, from: Int, len: Int, depths: ByteArray): Boolean {
        val histo = s.histogram
        val sampleRate = 43
        histo.fill(0)
        var i = 0
        while (i < len) {
            ++histo[data[from + i].toInt() and 0xFF]
            i += sampleRate
        }
        val total = (len + sampleRate - 1) / sampleRate
        var r = (BrotliFastLog.fastLog2(total) + 0.5) * total.toDouble() + 200
        for (k in 0 until 256) {
            r -= histo[k].toDouble() * (depths[k] + BrotliFastLog.fastLog2(histo[k]))
        }
        return r >= 0.0
    }

    /** `ShouldUseUncompressedMode`. */
    private fun shouldUseUncompressedMode(metablockStart: Int, nextEmit: Int, insertlen: Int, literalRatio: Int): Boolean {
        val compressed = (nextEmit - metablockStart).toLong()
        return if (compressed * 50 > insertlen) false else literalRatio > MIN_RATIO
    }

    /** Rewrite from bit [storageIxStart] as one raw meta-block of [begin, end): `EmitUncompressedMetaBlock`. */
    private fun emitUncompressedMetaBlock(input: ByteArray, begin: Int, end: Int, storageIxStart: Int, w: BrotliBitWriter) {
        val len = end - begin
        w.rewind(storageIxStart)
        storeMetaBlockHeader(len, true, w)
        w.pos = (w.pos + 7) and 7.inv()
        w.copyBytes(input, begin, len)
        w.prepareStorage()
    }

    /**
     * Compress [inputSize] bytes of [data] from [inputStart] as complete meta-blocks to [w],
     * then an empty last meta-block when [isLast]; [table] ([tableSize] entries, an odd power of
     * two from 2^9 to 2^15) must be zero: `BrotliCompressFragmentFast`.
     */
    fun compress(
        s: BrotliOnePassArena, data: ByteArray, inputStart: Int, inputSize: Int, isLast: Boolean,
        table: IntArray, tableSize: Int, w: BrotliBitWriter,
    ) {
        val initialStorageIx = w.pos
        val tableBits = BrotliFastLog.log2FloorNonZero(tableSize)
        if (inputSize == 0) {
            w.writeBits(1, 1)
            w.writeBits(1, 1)
            w.pos = (w.pos + 7) and 7.inv()
            return
        }
        compressImpl(s, data, inputStart, inputSize, isLast, table, tableBits, w)
        if (w.pos - initialStorageIx > 31 + (inputSize shl 3)) {
            emitUncompressedMetaBlock(data, inputStart, inputStart + inputSize, initialStorageIx, w)
        }
        if (isLast) {
            w.writeBits(1, 1)
            w.writeBits(1, 1)
            w.pos = (w.pos + 7) and 7.inv()
        }
    }

    /** Copy the serialized command code of the previous fragment to [w]. */
    private fun writeCommandCode(s: BrotliOnePassArena, w: BrotliBitWriter) {
        val code = s.cmdCode
        val numBits = code.pos
        var i = 0
        while (i + 7 < numBits) {
            w.writeBits(8, code.byteAt(i ushr 3))
            i += 8
        }
        w.writeBits(numBits and 7, code.byteAt(numBits ushr 3))
    }

    /** `BrotliCompressFragmentFastImpl`; brotli's gotos become the loops and flags below. */
    private fun compressImpl(
        s: BrotliOnePassArena, data: ByteArray, inputStart: Int, inputSizeIn: Int, isLast: Boolean,
        table: IntArray, tableBits: Int, w: BrotliBitWriter,
    ) {
        var input = inputStart
        var inputSize = inputSizeIn
        var nextEmit = input
        val baseIp = input
        var metablockStart = input
        var blockSize = minOf(inputSize, FIRST_BLOCK_SIZE)
        var totalBlockSize = blockSize
        var mlenStorageIx = w.pos + 3
        val shift = 64 - tableBits

        storeMetaBlockHeader(blockSize, false, w)
        w.writeBits(13, 0)
        var literalRatio = buildAndStoreLiteralPrefixCode(s, data, input, blockSize, w)
        writeCommandCode(s, w)

        while (true) {
            CMD_HISTO_SEED.copyInto(s.cmdHisto)
            var ip = input
            var lastDistance = -1
            val ipEnd = input + blockSize
            var toNextBlock = false

            if (blockSize >= INPUT_MARGIN_BYTES) {
                val lenLimit = minOf(blockSize - MIN_MATCH_LEN, inputSize - INPUT_MARGIN_BYTES)
                val ipLimit = input + lenLimit
                var nextHash = hash(data, ++ip, shift)
                search@ while (true) {
                    var skip = 32
                    var nextIp = ip
                    var candidate = 0
                    while (true) {
                        while (true) {
                            val h = nextHash
                            val bytesBetweenHashLookups = skip++ ushr 5
                            ip = nextIp
                            nextIp = ip + bytesBetweenHashLookups
                            if (nextIp > ipLimit) break@search
                            nextHash = hash(data, nextIp, shift)
                            candidate = ip - lastDistance
                            if (isMatch(data, ip, candidate) && candidate < ip) {
                                table[h] = ip - baseIp
                                break
                            }
                            candidate = baseIp + table[h]
                            table[h] = ip - baseIp
                            if (isMatch(data, ip, candidate)) break
                        }
                        if (ip - candidate > MAX_DISTANCE) continue
                        break
                    }

                    val base = ip
                    val matched = 5 + BrotliBytes.findMatchLengthWithLimit(data, candidate + 5, ip + 5, ipEnd - ip - 5)
                    val distance = base - candidate
                    val insert = base - nextEmit
                    ip += matched
                    if (insert < 6210) {
                        emitInsertLen(insert, s, w)
                    } else if (shouldUseUncompressedMode(metablockStart, nextEmit, insert, literalRatio)) {
                        emitUncompressedMetaBlock(data, metablockStart, base, mlenStorageIx - 3, w)
                        inputSize -= base - input
                        input = base
                        nextEmit = input
                        toNextBlock = true
                        break@search
                    } else {
                        emitLongInsertLen(insert, s, w)
                    }
                    emitLiterals(data, nextEmit, insert, s, w)
                    if (distance == lastDistance) {
                        w.writeBits(s.cmdDepth[64].toInt(), s.cmdBits[64])
                        ++s.cmdHisto[64]
                    } else {
                        emitDistance(distance, s, w)
                        lastDistance = distance
                    }
                    emitCopyLenLastDistance(matched, s, w)
                    nextEmit = ip
                    if (ip >= ipLimit) break@search
                    val inputBytes = BrotliBytes.load64(data, ip - 3)
                    var prevHash = hashBytesAtOffset(inputBytes, 0, shift)
                    val curHash = hashBytesAtOffset(inputBytes, 3, shift)
                    table[prevHash] = ip - baseIp - 3
                    prevHash = hashBytesAtOffset(inputBytes, 1, shift)
                    table[prevHash] = ip - baseIp - 2
                    prevHash = hashBytesAtOffset(inputBytes, 2, shift)
                    table[prevHash] = ip - baseIp - 1
                    candidate = baseIp + table[curHash]
                    table[curHash] = ip - baseIp

                    while (isMatch(data, ip, candidate)) {
                        val base = ip
                        val matched = 5 + BrotliBytes.findMatchLengthWithLimit(data, candidate + 5, ip + 5, ipEnd - ip - 5)
                        if (ip - candidate > MAX_DISTANCE) break
                        ip += matched
                        lastDistance = base - candidate
                        emitCopyLen(matched, s, w)
                        emitDistance(lastDistance, s, w)
                        nextEmit = ip
                        if (ip >= ipLimit) break@search
                        val inputBytes = BrotliBytes.load64(data, ip - 3)
                        var prevHash = hashBytesAtOffset(inputBytes, 0, shift)
                        val curHash = hashBytesAtOffset(inputBytes, 3, shift)
                        table[prevHash] = ip - baseIp - 3
                        prevHash = hashBytesAtOffset(inputBytes, 1, shift)
                        table[prevHash] = ip - baseIp - 2
                        prevHash = hashBytesAtOffset(inputBytes, 2, shift)
                        table[prevHash] = ip - baseIp - 1
                        candidate = baseIp + table[curHash]
                        table[curHash] = ip - baseIp
                    }

                    nextHash = hash(data, ++ip, shift)
                }
            }

            if (!toNextBlock) {
                input += blockSize
                inputSize -= blockSize
                blockSize = minOf(inputSize, MERGE_BLOCK_SIZE)
                if (inputSize > 0 && totalBlockSize + blockSize <= (1 shl 20) &&
                    shouldMergeBlock(s, data, input, blockSize, s.litDepth)
                ) {
                    totalBlockSize += blockSize
                    w.updateBits(20, totalBlockSize - 1, mlenStorageIx)
                    continue
                }
                if (nextEmit < ipEnd) {
                    val insert = ipEnd - nextEmit
                    if (insert < 6210) {
                        emitInsertLen(insert, s, w)
                        emitLiterals(data, nextEmit, insert, s, w)
                    } else if (shouldUseUncompressedMode(metablockStart, nextEmit, insert, literalRatio)) {
                        emitUncompressedMetaBlock(data, metablockStart, ipEnd, mlenStorageIx - 3, w)
                    } else {
                        emitLongInsertLen(insert, s, w)
                        emitLiterals(data, nextEmit, insert, s, w)
                    }
                }
                nextEmit = ipEnd
            }

            if (inputSize > 0) {
                metablockStart = input
                blockSize = minOf(inputSize, FIRST_BLOCK_SIZE)
                totalBlockSize = blockSize
                mlenStorageIx = w.pos + 3
                storeMetaBlockHeader(blockSize, false, w)
                w.writeBits(13, 0)
                literalRatio = buildAndStoreLiteralPrefixCode(s, data, input, blockSize, w)
                buildAndStoreCommandPrefixCode(s, w)
                continue
            }
            break
        }

        if (!isLast) {
            s.cmdCode.pos = 0
            s.cmdCode.storage[0] = 0
            buildAndStoreCommandPrefixCode(s, s.cmdCode)
        }
    }
}
