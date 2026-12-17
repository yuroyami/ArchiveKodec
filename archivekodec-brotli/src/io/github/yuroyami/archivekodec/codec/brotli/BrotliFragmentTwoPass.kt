/*
 * Ported from brotli 1.1.0 (c/enc: compress_fragment_two_pass.c).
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

/** Scratch state of quality 1: `BrotliTwoPassArena` of compress_fragment_two_pass.h. */
internal class BrotliTwoPassArena {
    val litHisto = IntArray(256)
    val litDepth = ByteArray(256)
    val litBits = IntArray(256)
    val cmdHisto = IntArray(128)
    val cmdDepth = ByteArray(128)
    val cmdBits = IntArray(128)
    val tmpTree = HuffmanTreePool(2 * BrotliConstants.NUM_LITERAL_SYMBOLS + 1)
    val tmpDepth = ByteArray(BrotliConstants.NUM_COMMAND_SYMBOLS)
    val tmpBits = IntArray(64)
}

/**
 * Quality 1: brotli's compress_fragment_two_pass.c (`BrotliCompressFragmentTwoPass`). Blocks of
 * 2^17 bytes are matched into a command and literal buffer first, then written with codes built
 * from their exact histograms, or stored raw when they would not shrink.
 */
internal object BrotliFragmentTwoPass {
    /** `kCompressFragmentTwoPassBlockSize`. */
    const val BLOCK_SIZE = 1 shl 17
    private const val MAX_DISTANCE = (1 shl 18) - BrotliConstants.WINDOW_GAP
    private const val HASH_MUL_32 = 0x1E35A7BDL
    private const val INPUT_MARGIN_BYTES = BrotliConstants.WINDOW_GAP
    private const val MIN_RATIO = 0.98
    private const val SAMPLE_RATE = 43

    private val NUM_EXTRA_BITS = intArrayOf(
        0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5,
        6, 7, 8, 9, 10, 12, 14, 24, 0, 0, 0, 0, 0, 0, 0, 0,
        1, 1, 2, 2, 3, 3, 4, 4, 0, 0, 0, 0, 0, 0, 0, 0,
        1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8,
        9, 9, 10, 10, 11, 11, 12, 12, 13, 13, 14, 14, 15, 15, 16, 16,
        17, 17, 18, 18, 19, 19, 20, 20, 21, 21, 22, 22, 23, 23, 24, 24,
    )
    private val INSERT_OFFSET = intArrayOf(
        0, 1, 2, 3, 4, 5, 6, 8, 10, 14, 18, 26, 34, 50, 66, 98, 130, 194, 322, 578, 1090, 2114, 6210, 22594,
    )

    /** `Hash`: the top table bits of the [length] bytes at [p] times the multiplier. */
    private fun hash(b: ByteArray, p: Int, shift: Int, length: Int): Int =
        (((BrotliBytes.load64(b, p) shl ((8 - length) * 8)) * HASH_MUL_32) ushr shift).toInt()

    /** `HashBytesAtOffset`: [hash] of the [length] bytes [offset] bytes into [v]. */
    private fun hashBytesAtOffset(v: Long, offset: Int, shift: Int, length: Int): Int =
        ((((v ushr (8 * offset)) shl ((8 - length) * 8)) * HASH_MUL_32) ushr shift).toInt()

    /** `IsMatch`: the [length] (4 or 6) bytes at [p1] and [p2] are equal. */
    private fun isMatch(b: ByteArray, p1: Int, p2: Int, length: Int): Boolean {
        if (BrotliBytes.load32(b, p1) == BrotliBytes.load32(b, p2)) {
            if (length == 4) return true
            return b[p1 + 4] == b[p2 + 4] && b[p1 + 5] == b[p2 + 5]
        }
        return false
    }

    /** Build the command code from [BrotliTwoPassArena.cmdHisto] and write it: `BuildAndStoreCommandPrefixCode`. */
    private fun buildAndStoreCommandPrefixCode(s: BrotliTwoPassArena, w: BrotliBitWriter) {
        val depth = s.cmdDepth
        val bits = s.cmdBits
        val tmpDepth = s.tmpDepth
        val tmpBits = s.tmpBits
        tmpDepth.fill(0)
        BrotliEntropyEncode.createHuffmanTree(s.cmdHisto, 0, 64, 15, s.tmpTree, depth, 0)
        BrotliEntropyEncode.createHuffmanTree(s.cmdHisto, 64, 64, 14, s.tmpTree, depth, 64)
        depth.copyInto(tmpDepth, 0, 24, 48)
        depth.copyInto(tmpDepth, 24, 0, 8)
        depth.copyInto(tmpDepth, 32, 48, 56)
        depth.copyInto(tmpDepth, 40, 8, 16)
        depth.copyInto(tmpDepth, 48, 56, 64)
        depth.copyInto(tmpDepth, 56, 16, 24)
        BrotliEntropyEncode.convertBitDepthsToSymbols(tmpDepth, 0, 64, tmpBits, 0)
        tmpBits.copyInto(bits, 0, 24, 32)
        tmpBits.copyInto(bits, 8, 40, 48)
        tmpBits.copyInto(bits, 16, 56, 64)
        tmpBits.copyInto(bits, 24, 0, 24)
        tmpBits.copyInto(bits, 48, 32, 40)
        tmpBits.copyInto(bits, 56, 48, 56)
        BrotliEntropyEncode.convertBitDepthsToSymbols(depth, 64, 64, bits, 64)
        tmpDepth.fill(0, 0, 64)
        depth.copyInto(tmpDepth, 0, 24, 32)
        depth.copyInto(tmpDepth, 64, 32, 40)
        depth.copyInto(tmpDepth, 128, 40, 48)
        depth.copyInto(tmpDepth, 192, 48, 56)
        depth.copyInto(tmpDepth, 384, 56, 64)
        for (i in 0 until 8) {
            tmpDepth[128 + 8 * i] = depth[i]
            tmpDepth[256 + 8 * i] = depth[8 + i]
            tmpDepth[448 + 8 * i] = depth[16 + i]
        }
        BrotliTreeWriter.storeHuffmanTree(tmpDepth, 0, BrotliConstants.NUM_COMMAND_SYMBOLS, s.tmpTree, w)
        BrotliTreeWriter.storeHuffmanTree(depth, 64, 64, s.tmpTree, w)
    }

    /** The command buffer being filled, with the literal buffer: the `commands` and `literals` cursors. */
    private class Buffers(val commands: IntArray, val literals: ByteArray) {
        var numCommands = 0
        var numLiterals = 0

        /** Append one command word: code in the low 8 bits, extra bits above. */
        fun command(value: Int) {
            commands[numCommands++] = value
        }
    }

    /** `EmitInsertLen`. */
    private fun emitInsertLen(insertlen: Int, out: Buffers) {
        if (insertlen < 6) {
            out.command(insertlen)
        } else if (insertlen < 130) {
            val tail = insertlen - 2
            val nbits = BrotliFastLog.log2FloorNonZero(tail) - 1
            val prefix = tail ushr nbits
            val inscode = (nbits shl 1) + prefix + 2
            val extra = tail - (prefix shl nbits)
            out.command(inscode or (extra shl 8))
        } else if (insertlen < 2114) {
            val tail = insertlen - 66
            val nbits = BrotliFastLog.log2FloorNonZero(tail)
            val code = nbits + 10
            val extra = tail - (1 shl nbits)
            out.command(code or (extra shl 8))
        } else if (insertlen < 6210) {
            out.command(21 or ((insertlen - 2114) shl 8))
        } else if (insertlen < 22594) {
            out.command(22 or ((insertlen - 6210) shl 8))
        } else {
            out.command(23 or ((insertlen - 22594) shl 8))
        }
    }

    /** `EmitCopyLen`. */
    private fun emitCopyLen(copylen: Int, out: Buffers) {
        if (copylen < 10) {
            out.command(copylen + 38)
        } else if (copylen < 134) {
            val tail = copylen - 6
            val nbits = BrotliFastLog.log2FloorNonZero(tail) - 1
            val prefix = tail ushr nbits
            val code = (nbits shl 1) + prefix + 44
            val extra = tail - (prefix shl nbits)
            out.command(code or (extra shl 8))
        } else if (copylen < 2118) {
            val tail = copylen - 70
            val nbits = BrotliFastLog.log2FloorNonZero(tail)
            val code = nbits + 52
            val extra = tail - (1 shl nbits)
            out.command(code or (extra shl 8))
        } else {
            out.command(63 or ((copylen - 2118) shl 8))
        }
    }

    /** `EmitCopyLenLastDistance`. */
    private fun emitCopyLenLastDistance(copylen: Int, out: Buffers) {
        if (copylen < 12) {
            out.command(copylen + 20)
        } else if (copylen < 72) {
            val tail = copylen - 8
            val nbits = BrotliFastLog.log2FloorNonZero(tail) - 1
            val prefix = tail ushr nbits
            val code = (nbits shl 1) + prefix + 28
            val extra = tail - (prefix shl nbits)
            out.command(code or (extra shl 8))
        } else if (copylen < 136) {
            val tail = copylen - 8
            val code = (tail ushr 5) + 54
            val extra = tail and 31
            out.command(code or (extra shl 8))
            out.command(64)
        } else if (copylen < 2120) {
            val tail = copylen - 72
            val nbits = BrotliFastLog.log2FloorNonZero(tail)
            val code = nbits + 52
            val extra = tail - (1 shl nbits)
            out.command(code or (extra shl 8))
            out.command(64)
        } else {
            out.command(63 or ((copylen - 2120) shl 8))
            out.command(64)
        }
    }

    /** `EmitDistance`. */
    private fun emitDistance(distance: Int, out: Buffers) {
        val d = distance + 3
        val nbits = BrotliFastLog.log2FloorNonZero(d) - 1
        val prefix = (d ushr nbits) and 1
        val offset = (2 + prefix) shl nbits
        val distcode = 2 * (nbits - 1) + prefix + 80
        val extra = d - offset
        out.command(distcode or (extra shl 8))
    }

    /** Append [n] literals from [from] to the literal buffer. */
    private fun copyLiterals(data: ByteArray, from: Int, n: Int, out: Buffers) {
        data.copyInto(out.literals, out.numLiterals, from, from + n)
        out.numLiterals += n
    }

    /**
     * Re-hash the last bytes of a copy ending at [ip] and return the candidate at [ip]. With 4-byte
     * matches brotli hashes ip - 1 at offset [lastOffset]: 0 after a copy with literals (as the
     * reference does), 2 after one without.
     */
    private fun updateTable(data: ByteArray, ip: Int, baseIp: Int, table: IntArray, shift: Int, minMatch: Int, lastOffset: Int): Int {
        var inputBytes: Long
        val curHash: Int
        var prevHash: Int
        if (minMatch == 4) {
            inputBytes = BrotliBytes.load64(data, ip - 3)
            curHash = hashBytesAtOffset(inputBytes, 3, shift, minMatch)
            prevHash = hashBytesAtOffset(inputBytes, 0, shift, minMatch)
            table[prevHash] = ip - baseIp - 3
            prevHash = hashBytesAtOffset(inputBytes, 1, shift, minMatch)
            table[prevHash] = ip - baseIp - 2
            prevHash = hashBytesAtOffset(inputBytes, lastOffset, shift, minMatch)
            table[prevHash] = ip - baseIp - 1
        } else {
            inputBytes = BrotliBytes.load64(data, ip - 5)
            prevHash = hashBytesAtOffset(inputBytes, 0, shift, minMatch)
            table[prevHash] = ip - baseIp - 5
            prevHash = hashBytesAtOffset(inputBytes, 1, shift, minMatch)
            table[prevHash] = ip - baseIp - 4
            prevHash = hashBytesAtOffset(inputBytes, 2, shift, minMatch)
            table[prevHash] = ip - baseIp - 3
            inputBytes = BrotliBytes.load64(data, ip - 2)
            curHash = hashBytesAtOffset(inputBytes, 2, shift, minMatch)
            prevHash = hashBytesAtOffset(inputBytes, 0, shift, minMatch)
            table[prevHash] = ip - baseIp - 2
            prevHash = hashBytesAtOffset(inputBytes, 1, shift, minMatch)
            table[prevHash] = ip - baseIp - 1
        }
        val candidate = baseIp + table[curHash]
        table[curHash] = ip - baseIp
        return candidate
    }

    /**
     * The first pass over one block of [blockSize] bytes at [input] ([inputSize] bytes remain in
     * the fragment): matches into commands and literals of [out]: `CreateCommands`.
     */
    private fun createCommands(
        data: ByteArray, input: Int, blockSize: Int, inputSize: Int, baseIp: Int,
        table: IntArray, tableBits: Int, minMatch: Int, out: Buffers,
    ) {
        var ip = input
        val shift = 64 - tableBits
        val ipEnd = input + blockSize
        var nextEmit = input
        var lastDistance = -1

        if (blockSize >= INPUT_MARGIN_BYTES) {
            val lenLimit = minOf(blockSize - minMatch, inputSize - INPUT_MARGIN_BYTES)
            val ipLimit = input + lenLimit
            var nextHash = hash(data, ++ip, shift, minMatch)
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
                        nextHash = hash(data, nextIp, shift, minMatch)
                        candidate = ip - lastDistance
                        if (isMatch(data, ip, candidate, minMatch) && candidate < ip) {
                            table[h] = ip - baseIp
                            break
                        }
                        candidate = baseIp + table[h]
                        table[h] = ip - baseIp
                        if (isMatch(data, ip, candidate, minMatch)) break
                    }
                    if (ip - candidate > MAX_DISTANCE) continue
                    break
                }

                val base = ip
                val matched = minMatch +
                    BrotliBytes.findMatchLengthWithLimit(data, candidate + minMatch, ip + minMatch, ipEnd - ip - minMatch)
                val distance = base - candidate
                val insert = base - nextEmit
                ip += matched
                emitInsertLen(insert, out)
                copyLiterals(data, nextEmit, insert, out)
                if (distance == lastDistance) {
                    out.command(64)
                } else {
                    emitDistance(distance, out)
                    lastDistance = distance
                }
                emitCopyLenLastDistance(matched, out)
                nextEmit = ip
                if (ip >= ipLimit) break@search
                candidate = updateTable(data, ip, baseIp, table, shift, minMatch, 0)

                while (ip - candidate <= MAX_DISTANCE && isMatch(data, ip, candidate, minMatch)) {
                    val base2 = ip
                    val matched2 = minMatch +
                        BrotliBytes.findMatchLengthWithLimit(data, candidate + minMatch, ip + minMatch, ipEnd - ip - minMatch)
                    ip += matched2
                    lastDistance = base2 - candidate
                    emitCopyLen(matched2, out)
                    emitDistance(lastDistance, out)
                    nextEmit = ip
                    if (ip >= ipLimit) break@search
                    candidate = updateTable(data, ip, baseIp, table, shift, minMatch, 2)
                }

                nextHash = hash(data, ++ip, shift, minMatch)
            }
        }

        if (nextEmit < ipEnd) {
            val insert = ipEnd - nextEmit
            emitInsertLen(insert, out)
            copyLiterals(data, nextEmit, insert, out)
        }
    }

    /** The second pass: codes from the buffers' histograms, then the commands: `StoreCommands`. */
    private fun storeCommands(s: BrotliTwoPassArena, out: Buffers, w: BrotliBitWriter) {
        val literals = out.literals
        val numLiterals = out.numLiterals
        val commands = out.commands
        val numCommands = out.numCommands
        s.litHisto.fill(0)
        s.cmdDepth.fill(0)
        s.cmdBits.fill(0)
        s.cmdHisto.fill(0)
        for (i in 0 until numLiterals) ++s.litHisto[literals[i].toInt() and 0xFF]
        BrotliTreeWriter.buildAndStoreHuffmanTreeFast(s.tmpTree, s.litHisto, numLiterals.toLong(), 8, s.litDepth, s.litBits, w)
        for (i in 0 until numCommands) ++s.cmdHisto[commands[i] and 0xFF]
        s.cmdHisto[1] += 1
        s.cmdHisto[2] += 1
        s.cmdHisto[64] += 1
        s.cmdHisto[84] += 1
        buildAndStoreCommandPrefixCode(s, w)
        var lit = 0
        for (i in 0 until numCommands) {
            val cmd = commands[i]
            val code = cmd and 0xFF
            val extra = cmd ushr 8
            w.writeBits(s.cmdDepth[code].toInt(), s.cmdBits[code])
            w.writeBits(NUM_EXTRA_BITS[code], extra)
            if (code < 24) {
                val insert = INSERT_OFFSET[code] + extra
                for (j in 0 until insert) {
                    val l = literals[lit].toInt() and 0xFF
                    w.writeBits(s.litDepth[l].toInt(), s.litBits[l])
                    ++lit
                }
            }
        }
    }

    /** Whether a block is worth compressing, by its literal count and sampled entropy: `ShouldCompress`. */
    private fun shouldCompress(s: BrotliTwoPassArena, data: ByteArray, input: Int, inputSize: Int, numLiterals: Int): Boolean {
        val corpusSize = inputSize.toDouble()
        if (numLiterals.toDouble() < MIN_RATIO * corpusSize) return true
        val maxTotalBitCost = corpusSize * 8 * MIN_RATIO / SAMPLE_RATE
        s.litHisto.fill(0)
        var i = 0
        while (i < inputSize) {
            ++s.litHisto[data[input + i].toInt() and 0xFF]
            i += SAMPLE_RATE
        }
        return BrotliFastLog.bitsEntropy(s.litHisto, 0, 256) < maxTotalBitCost
    }

    /** A raw meta-block of [inputSize] bytes at [input]: `EmitUncompressedMetaBlock`. */
    private fun emitUncompressedMetaBlock(data: ByteArray, input: Int, inputSize: Int, w: BrotliBitWriter) {
        BrotliFragmentOnePass.storeMetaBlockHeader(inputSize, true, w)
        w.pos = (w.pos + 7) and 7.inv()
        w.copyBytes(data, input, inputSize)
        w.prepareStorage()
    }

    /**
     * Compress [inputSize] bytes of [data] from [inputStart] as complete meta-blocks to [w], then
     * an empty last meta-block when [isLast]. [commandBuf] and [literalBuf] hold at least
     * [BLOCK_SIZE] entries; [table] ([tableSize] entries, a power of two) must be zero:
     * `BrotliCompressFragmentTwoPass`.
     */
    fun compress(
        s: BrotliTwoPassArena, data: ByteArray, inputStart: Int, inputSize: Int, isLast: Boolean,
        commandBuf: IntArray, literalBuf: ByteArray, table: IntArray, tableSize: Int, w: BrotliBitWriter,
    ) {
        val initialStorageIx = w.pos
        val tableBits = BrotliFastLog.log2FloorNonZero(tableSize)
        val minMatch = if (tableBits <= 15) 4 else 6
        val baseIp = inputStart
        var input = inputStart
        var remaining = inputSize
        val out = Buffers(commandBuf, literalBuf)
        while (remaining > 0) {
            val blockSize = minOf(remaining, BLOCK_SIZE)
            out.numCommands = 0
            out.numLiterals = 0
            createCommands(data, input, blockSize, remaining, baseIp, table, tableBits, minMatch, out)
            if (shouldCompress(s, data, input, blockSize, out.numLiterals)) {
                BrotliFragmentOnePass.storeMetaBlockHeader(blockSize, false, w)
                w.writeBits(13, 0)
                storeCommands(s, out, w)
            } else {
                emitUncompressedMetaBlock(data, input, blockSize, w)
            }
            input += blockSize
            remaining -= blockSize
        }
        if (w.pos - initialStorageIx > 31 + (inputSize shl 3)) {
            w.rewind(initialStorageIx)
            emitUncompressedMetaBlock(data, inputStart, inputSize, w)
        }
        if (isLast) {
            w.writeBits(1, 1)
            w.writeBits(1, 1)
            w.pos = (w.pos + 7) and 7.inv()
        }
    }
}
