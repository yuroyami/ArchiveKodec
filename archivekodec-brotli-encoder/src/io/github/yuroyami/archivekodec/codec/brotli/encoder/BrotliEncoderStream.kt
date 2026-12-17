/*
 * Ported from brotli 1.1.0 (c/enc: encode.c).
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

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.brotli.BrotliBitWriter
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants
import io.github.yuroyami.archivekodec.codec.brotli.BrotliFastLog
import io.github.yuroyami.archivekodec.codec.brotli.BrotliTreeWriter

/**
 * The streaming encoder of qualities 2 to 11: `BrotliEncoderState` driven through
 * `BrotliEncoderCompressStream` (process, flush and finish operations), with encode.c's `EncodeData`
 * and `WriteMetaBlockInternal`. Input is copied into a ring buffer one block (2^lgblock bytes)
 * at a time; each block's commands are found at once, and blocks are merged into one
 * meta-block until it would grow past the limits, then written to [sink].
 */
internal class BrotliEncoderStream(private val params: BrotliEncoderParams, private val sink: ByteSink) {
    private val ringBuffer = BrotliRingBuffer(params.ringBufferBits(), params.lgblock)
    private var hasher: BrotliHasher? = null
    private var hasherH10: HasherH10? = null
    private var zopfli: BrotliZopfli? = null
    private var hasherPrepared = false
    private val distCache = IntArray(BrotliConstants.NUM_DISTANCE_SHORT_CODES).also {
        it[0] = 4
        it[1] = 11
        it[2] = 15
        it[3] = 16
    }
    private val savedDistCache = distCache.copyOf(4)
    private val buf = BrotliCommandBuffer()
    private var inputPos = 0L
    private var lastProcessedPos = 0L
    private var lastFlushPos = 0L
    private var prevByte = 0
    private var prevByte2 = 0
    private var lastBytes: Int
    private var lastBytesBits: Int
    private var isLastBlockEmitted = false
    private var finished = false

    init {
        if (params.largeWindow) {
            // EncodeWindowBits for a large window: 1, 000, 001, a 0 bit, then the six bits of lgwin.
            lastBytes = ((params.lgwin and 0x3F) shl 8) or 0x11
            lastBytesBits = 14
        } else {
            val header = BrotliTreeWriter.encodeWindowBits(params.lgwin)
            lastBytes = header ushr 8
            lastBytesBits = header and 0xFF
        }
    }

    /**
     * One `BrotliEncoderCompressStream` call with [availableIn] bytes of [input] at [offset] and
     * operation [op] ([PROCESS], [FLUSH] or [FINISH]). A flush ends the pending meta-block and pads
     * the stream to a byte with an empty metadata block: `InjectBytePaddingBlock`.
     */
    fun compressStream(input: ByteArray, offset: Int, availableIn: Int, op: Int) {
        var nextIn = offset
        var avail = availableIn
        while (true) {
            val remainingBlockSize = remainingInputBlockSize()
            if (remainingBlockSize != 0 && avail != 0) {
                val copy = minOf(remainingBlockSize, avail)
                ringBuffer.write(input, nextIn, copy)
                inputPos += copy
                ringBuffer.clearSlackOnFirstLap()
                nextIn += copy
                avail -= copy
                continue
            }
            if (!finished && (remainingBlockSize == 0 || op != PROCESS)) {
                val isLast = avail == 0 && op == FINISH
                val forceFlush = avail == 0 && op == FLUSH
                encodeData(isLast, forceFlush)
                if (isLast) finished = true
                if (forceFlush) {
                    if (lastBytesBits != 0) injectBytePaddingBlock()
                    break
                }
                continue
            }
            break
        }
    }

    /** Write the pending bits, then an empty metadata block that ends on a byte boundary. */
    private fun injectBytePaddingBlock() {
        val seal = lastBytes or (0x6 shl lastBytesBits)
        val sealBits = lastBytesBits + 6
        sink.write(byteArrayOf(seal.toByte(), (seal ushr 8).toByte(), (seal ushr 16).toByte()), 0, (sealBits + 7) ushr 3)
        lastBytes = 0
        lastBytesBits = 0
    }

    /** `RemainingInputBlockSize`. */
    private fun remainingInputBlockSize(): Int {
        val delta = inputPos - lastProcessedPos
        val blockSize = 1 shl params.lgblock
        return if (delta >= blockSize) 0 else blockSize - delta.toInt()
    }

    /** Mark all input processed; true when the wrapped position went back: `UpdateLastProcessedPos`. */
    private fun updateLastProcessedPos(): Boolean {
        val wrappedLastProcessedPos = wrapPosition(lastProcessedPos)
        val wrappedInputPos = wrapPosition(inputPos)
        lastProcessedPos = inputPos
        return wrappedInputPos < wrappedLastProcessedPos
    }

    /** Append the whole bytes of [w] to the output and keep its partial last byte. */
    private fun emit(w: BrotliBitWriter) {
        sink.write(w.storage, 0, w.pos ushr 3)
        lastBytes = w.byteAt(w.pos ushr 3)
        lastBytesBits = w.pos and 7
    }

    /** Process the buffered input, writing a meta-block when due: `EncodeData`. */
    private fun encodeData(isLast: Boolean, forceFlush: Boolean) {
        val delta = inputPos - lastProcessedPos
        var bytes = delta.toInt()
        var wrappedLastProcessedPos = wrapPosition(lastProcessedPos)
        if (delta == 0L) {
            if (!ringBuffer.hasData) {
                if (isLast) {
                    lastBytes = lastBytes or (3 shl lastBytesBits)
                    lastBytesBits += 2
                    val n = (lastBytesBits + 7) ushr 3
                    sink.write(byteArrayOf(lastBytes.toByte(), (lastBytes ushr 8).toByte()), 0, n)
                    lastBytes = 0
                    lastBytesBits = 0
                }
                return
            } else if (!isLast && !forceFlush) {
                return
            }
        }
        check(!isLastBlockEmitted) { "brotli stream already finished" }
        if (isLast) isLastBlockEmitted = true
        val data = ringBuffer.buffer
        val mask = ringBuffer.mask

        val zopfliQuality = params.quality >= BrotliEncoderParams.ZOPFLIFICATION_QUALITY
        if (zopfliQuality) {
            val h = hasherH10 ?: HasherH10(params.lgwin).also { hasherH10 = it }
            if (!hasherPrepared) {
                h.prepare()
                hasherPrepared = true
            }
            h.reserve(wrappedLastProcessedPos + bytes)
            h.stitchToPreviousBlock(bytes, wrappedLastProcessedPos, data, mask)
        } else {
            val h = hasher ?: BrotliHasher.create(params).also { hasher = it }
            if (!hasherPrepared) {
                h.prepare(bytes, data)
                hasherPrepared = true
            }
            h.stitchToPreviousBlock(bytes, wrappedLastProcessedPos, data, mask)
        }
        val literalContextMode = chooseContextMode(data, wrapPosition(lastFlushPos), mask, inputPos - lastFlushPos)

        if (buf.numCommands != 0 && buf.lastInsertLen == 0) {
            val extended = extendLastCommand(bytes, wrappedLastProcessedPos, data, mask)
            wrappedLastProcessedPos += bytes - extended
            bytes = extended
        }
        if (zopfliQuality) {
            val z = zopfli ?: BrotliZopfli(params).also { zopfli = it }
            if (params.quality == BrotliEncoderParams.ZOPFLIFICATION_QUALITY) {
                z.createZopfliBackwardReferences(bytes, wrappedLastProcessedPos, data, mask, hasherH10!!, distCache, buf)
            } else {
                z.createHqZopfliBackwardReferences(bytes, wrappedLastProcessedPos, data, mask, hasherH10!!, distCache, buf)
            }
        } else {
            BrotliBackwardReferences.createBackwardReferences(
                bytes, wrappedLastProcessedPos, data, mask, params, hasher!!, distCache, buf,
            )
        }

        val maxLength = params.maxMetablockSize().toLong()
        val maxLiterals = maxLength / 8
        val maxCommands = maxLength / 8
        val processedBytes = inputPos - lastFlushPos
        val nextInputFitsMetablock = processedBytes + (1 shl params.lgblock) <= maxLength
        val shouldFlush = params.quality < BrotliEncoderParams.MIN_QUALITY_FOR_BLOCK_SPLIT &&
            buf.numLiterals + buf.numCommands >= BrotliEncoderParams.MAX_NUM_DELAYED_SYMBOLS
        if (!isLast && !forceFlush && !shouldFlush && nextInputFitsMetablock &&
            buf.numLiterals < maxLiterals && buf.numCommands < maxCommands
        ) {
            if (updateLastProcessedPos()) hasherPrepared = false
            return
        }

        if (buf.lastInsertLen > 0) {
            buf.commands.ensureCapacity(buf.numCommands + 1)
            buf.commands.initInsert(buf.numCommands++, buf.lastInsertLen)
            buf.numLiterals += buf.lastInsertLen
            buf.lastInsertLen = 0
        }
        if (!isLast && inputPos == lastFlushPos) return

        val metablockSize = (inputPos - lastFlushPos).toInt()
        val w = BrotliBitWriter(2 * metablockSize + 503)
        w.storage[0] = lastBytes.toByte()
        w.storage[1] = (lastBytes ushr 8).toByte()
        w.pos = lastBytesBits
        writeMetaBlockInternal(data, mask, lastFlushPos, metablockSize, isLast, literalContextMode, w)
        emit(w)
        lastFlushPos = inputPos
        if (updateLastProcessedPos()) hasherPrepared = false
        if (lastFlushPos > 0) prevByte = data[(lastFlushPos.toInt() - 1) and mask].toInt() and 0xFF
        if (lastFlushPos > 1) prevByte2 = data[(lastFlushPos - 2).toInt() and mask].toInt() and 0xFF
        buf.numCommands = 0
        buf.numLiterals = 0
        distCache.copyInto(savedDistCache, 0, 0, 4)
    }

    /**
     * Lengthen the last command's copy over the new bytes while they repeat at the last
     * distance, returning how many of the [bytes] new bytes are left: `ExtendLastCommand`.
     */
    private fun extendLastCommand(bytes: Int, wrappedPos: Long, data: ByteArray, mask: Int): Int {
        val cmds = buf.commands
        val last = buf.numCommands - 1
        var left = bytes
        var pos = wrappedPos
        val maxBackwardDistance = BrotliConstants.maxBackwardLimit(params.lgwin)
        val lastCopyLen = (cmds.copyLenField[last] and 0x1FFFFFF).toLong()
        val lastProcessed = lastProcessedPos - lastCopyLen
        val maxDistance = minOf(lastProcessed, maxBackwardDistance)
        val cmdDist = distCache[0].toLong()
        val distanceCode = cmds.restoreDistanceCode(last, params.dist).toLong()
        if (distanceCode < BrotliConstants.NUM_DISTANCE_SHORT_CODES ||
            distanceCode - (BrotliConstants.NUM_DISTANCE_SHORT_CODES - 1) == cmdDist
        ) {
            if (cmdDist in 0..maxDistance) {
                while (left != 0 && data[pos.toInt() and mask] == data[(pos - cmdDist).toInt() and mask]) {
                    cmds.copyLenField[last]++
                    left--
                    pos++
                }
            }
            val field = cmds.copyLenField[last]
            cmds.cmdPrefix[last] = BrotliPrefix.lengthCode(
                cmds.insertLen[last], (field and 0x1FFFFFF) + (field ushr 25), (cmds.distPrefix[last] and 0x3FF) == 0,
            )
        }
        return left
    }

    /**
     * Write the [bytes] bytes from [lastFlushPos] as one meta-block, falling back to an
     * uncompressed one when that is smaller: `WriteMetaBlockInternal`.
     */
    private fun writeMetaBlockInternal(
        data: ByteArray, mask: Int, lastFlushPos: Long, bytes: Int, isLast: Boolean, literalContextMode: Int,
        w: BrotliBitWriter,
    ) {
        val wrappedLastFlushPos = wrapPosition(lastFlushPos)
        val maskL = mask.toLong()
        if (bytes == 0) {
            w.writeBits(2, 3)
            w.jumpToByteBoundary()
            return
        }
        val commands = buf.commands
        val numCommands = buf.numCommands
        if (!shouldCompress(data, mask, lastFlushPos, bytes, buf.numLiterals, numCommands)) {
            savedDistCache.copyInto(distCache, 0, 0, 4)
            BrotliBitStream.storeUncompressedMetaBlock(isLast, data, wrappedLastFlushPos, maskL, bytes, w)
            return
        }
        val savedLastBytes = (w.byteAt(0)) or (w.byteAt(1) shl 8)
        val savedLastBytesBits = w.pos
        if (params.quality <= BrotliEncoderParams.MAX_QUALITY_FOR_STATIC_ENTROPY_CODES) {
            BrotliBitStream.storeMetaBlockFast(data, wrappedLastFlushPos, bytes, maskL, isLast, params.dist, commands, numCommands, w)
        } else if (params.quality < BrotliEncoderParams.MIN_QUALITY_FOR_BLOCK_SPLIT) {
            BrotliBitStream.storeMetaBlockTrivial(data, wrappedLastFlushPos, bytes, maskL, isLast, params.dist, commands, numCommands, w)
        } else if (params.quality >= BrotliEncoderParams.MIN_QUALITY_FOR_HQ_BLOCK_SPLITTING) {
            val mb = MetaBlockSplit()
            val blockDist = BrotliMetaBlock.build(
                data, wrappedLastFlushPos, mask, params, prevByte, prevByte2, commands, numCommands, literalContextMode, mb,
            )
            BrotliMetaBlockGreedy.optimizeHistograms(blockDist.alphabetSizeLimit, mb)
            BrotliBitStream.storeMetaBlock(
                data, wrappedLastFlushPos, bytes, maskL, prevByte, prevByte2, isLast, blockDist,
                literalContextMode, commands, numCommands, mb, w,
            )
        } else {
            val mb = MetaBlockSplit()
            val contexts = decideOverLiteralContextModeling(data, wrappedLastFlushPos, bytes, mask)
            BrotliMetaBlockGreedy.build(
                data, wrappedLastFlushPos, mask, prevByte, prevByte2, literalContextMode,
                contexts?.size ?: 1, contexts?.map, commands, numCommands, mb,
            )
            BrotliMetaBlockGreedy.optimizeHistograms(params.dist.alphabetSizeLimit, mb)
            BrotliBitStream.storeMetaBlock(
                data, wrappedLastFlushPos, bytes, maskL, prevByte, prevByte2, isLast, params.dist,
                literalContextMode, commands, numCommands, mb, w,
            )
        }
        if (bytes + 4 < (w.pos ushr 3)) {
            savedDistCache.copyInto(distCache, 0, 0, 4)
            w.storage[0] = savedLastBytes.toByte()
            w.storage[1] = (savedLastBytes ushr 8).toByte()
            w.pos = savedLastBytesBits
            BrotliBitStream.storeUncompressedMetaBlock(isLast, data, wrappedLastFlushPos, maskL, bytes, w)
        }
    }

    /** `CONTEXT_SIGNED` when quality 10+ sees mostly non-UTF-8 input, else `CONTEXT_UTF8`: `ChooseContextMode`. */
    private fun chooseContextMode(data: ByteArray, pos: Long, mask: Int, length: Long): Int =
        if (params.quality >= BrotliEncoderParams.MIN_QUALITY_FOR_HQ_BLOCK_SPLITTING &&
            !BrotliLiteralCost.isMostlyUtf8(data, pos, mask, length, BrotliLiteralCost.MIN_UTF8_RATIO)
        ) {
            BrotliConstants.CONTEXT_SIGNED
        } else {
            BrotliConstants.CONTEXT_UTF8
        }

    /** A static literal context map: how many contexts it has and the context of each of the 64 UTF-8 contexts. */
    private class StaticContexts(val size: Int, val map: IntArray)

    /**
     * The static literal context map for the meta-block, or null for a single context:
     * `DecideOverLiteralContextModeling`, sampling 64-byte strides every 4 KiB.
     */
    private fun decideOverLiteralContextModeling(data: ByteArray, startPosIn: Long, length: Int, mask: Int): StaticContexts? {
        if (params.quality < BrotliEncoderParams.MIN_QUALITY_FOR_CONTEXT_MODELING || length < 64) return null
        shouldUseComplexStaticContextMap(data, startPosIn, length, mask)?.let { return it }
        val endPos = startPosIn + length
        val bigram = IntArray(9)
        var startPos = startPosIn
        while (startPos + 64 <= endPos) {
            val strideEnd = startPos + 64
            var prev = BIGRAM_LUT[(data[startPos.toInt() and mask].toInt() and 0xFF) ushr 6] * 3
            var pos = startPos + 1
            while (pos < strideEnd) {
                val literal = data[pos.toInt() and mask].toInt() and 0xFF
                ++bigram[prev + BIGRAM_LUT[literal ushr 6]]
                prev = BIGRAM_LUT[literal ushr 6] * 3
                ++pos
            }
            startPos += 4096
        }
        return chooseContextMap(bigram)
    }

    /** Pick 1, 2 or 3 contexts by the entropy of UTF-8 byte-class bigrams: `ChooseContextMap`. */
    private fun chooseContextMap(bigram: IntArray): StaticContexts? {
        val monogram = IntArray(3)
        val twoPrefix = IntArray(6)
        for (i in 0 until 9) {
            monogram[i % 3] += bigram[i]
            twoPrefix[i % 6] += bigram[i]
        }
        val entropy = DoubleArray(4)
        entropy[1] = BrotliFastLog.shannonEntropy(monogram, 0, 3, null)
        entropy[2] = BrotliFastLog.shannonEntropy(twoPrefix, 0, 3, null) + BrotliFastLog.shannonEntropy(twoPrefix, 3, 3, null)
        entropy[3] = 0.0
        for (i in 0 until 3) entropy[3] += BrotliFastLog.shannonEntropy(bigram, 3 * i, 3, null)
        val total = (monogram[0].toLong() and 0xFFFFFFFFL) + (monogram[1].toLong() and 0xFFFFFFFFL) +
            (monogram[2].toLong() and 0xFFFFFFFFL)
        entropy[0] = 1.0 / total.toDouble()
        entropy[1] *= entropy[0]
        entropy[2] *= entropy[0]
        entropy[3] *= entropy[0]
        if (params.quality < BrotliEncoderParams.MIN_QUALITY_FOR_HQ_CONTEXT_MODELING) entropy[3] = entropy[1] * 10
        return if (entropy[1] - entropy[2] < 0.2 && entropy[1] - entropy[3] < 0.2) {
            null
        } else if (entropy[2] - entropy[3] < 0.02) {
            StaticContexts(2, STATIC_CONTEXT_MAP_SIMPLE_UTF8)
        } else {
            StaticContexts(3, STATIC_CONTEXT_MAP_CONTINUATION)
        }
    }

    /**
     * The 13-context map when the input is long and the contexts save enough on the top 5 bits
     * of literals, else null: `ShouldUseComplexStaticContextMap`.
     */
    private fun shouldUseComplexStaticContextMap(data: ByteArray, startPosIn: Long, length: Int, mask: Int): StaticContexts? {
        if (params.sizeHint < (1 shl 20)) return null
        val endPos = startPosIn + length
        val combined = IntArray(32)
        val contextHisto = IntArray(13 * 32)
        var total = 0
        var startPos = startPosIn
        while (startPos + 64 <= endPos) {
            val strideEnd = startPos + 64
            var prev2 = data[startPos.toInt() and mask].toInt() and 0xFF
            var prev1 = data[(startPos + 1).toInt() and mask].toInt() and 0xFF
            var pos = startPos + 2
            while (pos < strideEnd) {
                val literal = data[pos.toInt() and mask].toInt() and 0xFF
                val context = STATIC_CONTEXT_MAP_COMPLEX_UTF8[BrotliEncoderTables.context(prev1, prev2, BrotliConstants.CONTEXT_UTF8)]
                ++total
                ++combined[literal ushr 3]
                ++contextHisto[(context shl 5) + (literal ushr 3)]
                prev2 = prev1
                prev1 = literal
                ++pos
            }
            startPos += 4096
        }
        val entropy = DoubleArray(3)
        entropy[1] = BrotliFastLog.shannonEntropy(combined, 0, 32, null)
        entropy[2] = 0.0
        for (i in 0 until 13) entropy[2] += BrotliFastLog.shannonEntropy(contextHisto, i shl 5, 32, null)
        entropy[0] = 1.0 / (total.toLong() and 0xFFFFFFFFL).toDouble()
        entropy[1] *= entropy[0]
        entropy[2] *= entropy[0]
        return if (entropy[2] > 3.0 || entropy[1] - entropy[2] < 0.2) null else StaticContexts(13, STATIC_CONTEXT_MAP_COMPLEX_UTF8)
    }

    /**
     * Whether [bytes] bytes from [lastFlushPos] are worth compressing: false for at most two bytes
     * and for nearly all-literal data whose sampled entropy is near 8 bits: `ShouldCompress`.
     */
    private fun shouldCompress(data: ByteArray, mask: Int, lastFlushPos: Long, bytes: Int, numLiterals: Long, numCommands: Int): Boolean {
        if (bytes <= 2) return false
        if (numCommands < (bytes ushr 8) + 2) {
            if (numLiterals.toDouble() > 0.99 * bytes.toDouble()) {
                val literalHisto = IntArray(256)
                val bitCostThreshold = bytes.toDouble() * MIN_ENTROPY / SAMPLE_RATE.toDouble()
                val t = (bytes + SAMPLE_RATE - 1) / SAMPLE_RATE
                var pos = lastFlushPos.toInt()
                for (i in 0 until t) {
                    ++literalHisto[data[pos and mask].toInt() and 0xFF]
                    pos += SAMPLE_RATE
                }
                if (BrotliFastLog.bitsEntropy(literalHisto, 0, 256) > bitCostThreshold) return false
            }
        }
        return true
    }

    /** encode.c's operations, constants and static context maps. */
    companion object {
        /** `BROTLI_OPERATION_PROCESS`. */
        const val PROCESS = 0

        /** `BROTLI_OPERATION_FLUSH`. */
        const val FLUSH = 1

        /** `BROTLI_OPERATION_FINISH`. */
        const val FINISH = 2

        private const val SAMPLE_RATE = 13
        private const val MIN_ENTROPY = 7.92
        private val BIGRAM_LUT = intArrayOf(0, 0, 1, 2)

        /** `kStaticContextMapContinuation`. */
        private val STATIC_CONTEXT_MAP_CONTINUATION = IntArray(64).also {
            it[0] = 1
            it[1] = 1
            it[2] = 2
            it[3] = 2
        }

        /** `kStaticContextMapSimpleUTF8`. */
        private val STATIC_CONTEXT_MAP_SIMPLE_UTF8 = IntArray(64).also {
            it[2] = 1
            it[3] = 1
        }

        /** `kStaticContextMapComplexUTF8`. */
        private val STATIC_CONTEXT_MAP_COMPLEX_UTF8 = intArrayOf(
            11, 11, 12, 12, 0, 0, 0, 0, 1, 1, 9, 9, 2, 2, 2, 2,
            1, 1, 1, 1, 8, 3, 3, 3, 1, 1, 1, 1, 2, 2, 2, 2,
            8, 4, 4, 4, 8, 7, 4, 4, 8, 0, 0, 0, 3, 3, 3, 3,
            5, 5, 10, 5, 5, 5, 10, 5, 6, 6, 6, 6, 6, 6, 6, 6,
        )

        /** Positions wrap every 2 GiB after the first 3 GiB, kept in 32 bits: `WrapPosition`. */
        private fun wrapPosition(position: Long): Long {
            var result = position and 0xFFFFFFFFL
            val gb = position ushr 30
            if (gb > 2) result = (result and ((1L shl 30) - 1)) or ((((gb - 1) and 1) + 1) shl 30)
            return result
        }
    }
}
