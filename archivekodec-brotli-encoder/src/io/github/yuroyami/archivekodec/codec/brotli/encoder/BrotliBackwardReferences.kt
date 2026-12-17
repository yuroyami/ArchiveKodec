/*
 * Ported from brotli 1.1.0 (c/enc: backward_references.c, backward_references_inc.h).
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

/**
 * Running totals of the command buffer the stream fills across blocks: brotli's
 * `last_insert_len_`, `num_commands_` and `num_literals_`, beside the commands themselves.
 */
internal class BrotliCommandBuffer {
    val commands = BrotliCommands(16)
    var numCommands = 0
    var numLiterals = 0L
    var lastInsertLen = 0
}

/** Greedy-with-lazy-matching command search of qualities 2 to 9: backward_references.c. */
internal object BrotliBackwardReferences {
    /** Lowest score a match must beat (`kMinScore`). */
    private const val MIN_SCORE = BrotliHasher.SCORE_BASE + 100

    /** `ComputeDistanceCode`: the short code of [distance] if the cache has it, else distance + 15. */
    fun computeDistanceCode(distance: Long, maxDistance: Long, distCache: IntArray): Long {
        if (distance <= maxDistance) {
            val distancePlus3 = distance + 3
            val offset0 = distancePlus3 - distCache[0]
            val offset1 = distancePlus3 - distCache[1]
            if (distance == distCache[0].toLong()) {
                return 0
            } else if (distance == distCache[1].toLong()) {
                return 1
            } else if (offset0 in 0..6) {
                return ((0x9750468L ushr (4 * offset0.toInt())) and 0xF)
            } else if (offset1 in 0..6) {
                return ((0xFDB1ACEL ushr (4 * offset1.toInt())) and 0xF)
            } else if (distance == distCache[2].toLong()) {
                return 2
            } else if (distance == distCache[3].toLong()) {
                return 3
            }
        }
        return distance + BrotliConstants.NUM_DISTANCE_SHORT_CODES - 1
    }

    /**
     * Turn [numBytes] bytes of the ring buffer from [startPosition] into commands appended to
     * [buf], updating [distCache] and the pending insert length: `BrotliCreateBackwardReferences`
     * (`CreateBackwardReferences` for one hasher; no compound dictionary).
     */
    fun createBackwardReferences(
        numBytes: Int, startPosition: Long, ringbuffer: ByteArray, mask: Int,
        params: BrotliEncoderParams, hasher: BrotliHasher, distCache: IntArray, buf: BrotliCommandBuffer,
    ) {
        val maxBackwardLimit = BrotliConstants.maxBackwardLimit(params.lgwin)
        val commands = buf.commands
        commands.ensureCapacity(buf.numCommands + numBytes / 2 + 2)
        var nCommands = buf.numCommands
        var insertLength = buf.lastInsertLen.toLong()
        var position = startPosition
        val posEnd = position + numBytes
        val storeEnd = if (numBytes >= hasher.storeLookahead) position + numBytes - hasher.storeLookahead + 1 else position
        val hashTypeLength = hasher.hashTypeLength
        val storeLookahead = hasher.storeLookahead
        val randomHeuristicsWindowSize = params.literalSpreeLengthForSparseSearch().toLong()
        var applyRandomHeuristics = position + randomHeuristicsWindowSize
        val maxDistanceParam = params.dist.maxDistance
        val extensive = params.quality >= BrotliEncoderParams.MIN_QUALITY_FOR_EXTENSIVE_REFERENCE_SEARCH
        var sr = HasherSearchResult()
        var sr2 = HasherSearchResult()

        hasher.prepareDistanceCache(distCache)

        while (position + hashTypeLength < posEnd) {
            var maxLength = (posEnd - position).toInt()
            var maxDistance = minOf(position, maxBackwardLimit)
            var dictionaryStart = minOf(position, maxBackwardLimit)
            sr.len = 0
            sr.lenCodeDelta = 0
            sr.distance = 0
            sr.score = MIN_SCORE
            hasher.findLongestMatch(
                ringbuffer, mask, distCache, position, maxLength, maxDistance, dictionaryStart, maxDistanceParam, sr,
            )
            if (sr.score > MIN_SCORE) {
                var delayedBackwardReferencesInRow = 0
                --maxLength
                while (true) {
                    val costDiffLazy = 175L
                    sr2.len = if (!extensive) minOf(sr.len - 1, maxLength) else 0
                    sr2.lenCodeDelta = 0
                    sr2.distance = 0
                    sr2.score = MIN_SCORE
                    maxDistance = minOf(position + 1, maxBackwardLimit)
                    dictionaryStart = minOf(position + 1, maxBackwardLimit)
                    hasher.findLongestMatch(
                        ringbuffer, mask, distCache, position + 1, maxLength, maxDistance, dictionaryStart,
                        maxDistanceParam, sr2,
                    )
                    if (sr2.score >= sr.score + costDiffLazy) {
                        ++position
                        ++insertLength
                        val t = sr
                        sr = sr2
                        sr2 = t
                        if (++delayedBackwardReferencesInRow < 4 && position + hashTypeLength < posEnd) {
                            --maxLength
                            continue
                        }
                    }
                    break
                }
                applyRandomHeuristics = position + 2L * sr.len + randomHeuristicsWindowSize
                dictionaryStart = minOf(position, maxBackwardLimit)
                val distanceCode = computeDistanceCode(sr.distance, dictionaryStart, distCache)
                if (sr.distance <= dictionaryStart && distanceCode > 0) {
                    distCache[3] = distCache[2]
                    distCache[2] = distCache[1]
                    distCache[1] = distCache[0]
                    distCache[0] = sr.distance.toInt()
                    hasher.prepareDistanceCache(distCache)
                }
                commands.ensureCapacity(nCommands + 1)
                commands.init(nCommands++, params.dist, insertLength.toInt(), sr.len, sr.lenCodeDelta, distanceCode.toInt())
                buf.numLiterals += insertLength
                insertLength = 0
                var rangeStart = position + 2
                val rangeEnd = minOf(position + sr.len, storeEnd)
                if (sr.distance < (sr.len ushr 2)) {
                    rangeStart = minOf(rangeEnd, maxOf(rangeStart, position + sr.len - (sr.distance shl 2)))
                }
                hasher.storeRange(ringbuffer, mask, rangeStart, rangeEnd)
                position += sr.len
            } else {
                ++insertLength
                ++position
                if (position > applyRandomHeuristics) {
                    if (position > applyRandomHeuristics + 4 * randomHeuristicsWindowSize) {
                        val margin = maxOf(storeLookahead - 1, 4)
                        val posJump = minOf(position + 16, posEnd - margin)
                        while (position < posJump) {
                            hasher.store(ringbuffer, mask, position)
                            insertLength += 4
                            position += 4
                        }
                    } else {
                        val margin = maxOf(storeLookahead - 1, 2)
                        val posJump = minOf(position + 8, posEnd - margin)
                        while (position < posJump) {
                            hasher.store(ringbuffer, mask, position)
                            insertLength += 2
                            position += 2
                        }
                    }
                }
            }
        }
        insertLength += posEnd - position
        buf.lastInsertLen = insertLength.toInt()
        buf.numCommands = nCommands
    }
}
