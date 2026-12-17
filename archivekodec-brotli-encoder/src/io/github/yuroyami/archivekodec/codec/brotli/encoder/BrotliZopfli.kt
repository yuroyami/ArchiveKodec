/*
 * Ported from brotli 1.1.0 (c/enc: backward_references_hq.c).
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

import io.github.yuroyami.archivekodec.codec.brotli.BrotliBytes
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants
import io.github.yuroyami.archivekodec.codec.brotli.BrotliFastLog
import io.github.yuroyami.archivekodec.codec.brotli.encoder.BrotliFloat32.f32

/**
 * Shortest-path command search of qualities 10 and 11: backward_references_hq.c. Each block
 * position is a node reached at the least estimated bit cost; costs are single-precision as in
 * brotli (held as [Double] values rounded by [f32]). The node's `u` union is split into [nodeCost]
 * (before the node is evaluated) and [nodeU] (its distance shortcut, later its path link), as no
 * node is read as a cost once its shortcut is written.
 */
internal class BrotliZopfli(private val params: BrotliEncoderParams) {
    private val maxBackwardLimit = BrotliConstants.maxBackwardLimit(params.lgwin)
    private val maxZopfliLen = if (params.quality <= 10) MAX_ZOPFLI_LEN_QUALITY_10 else MAX_ZOPFLI_LEN_QUALITY_11
    private val maxIters = if (params.quality <= 10) 1 else 5

    private var nodeLength = IntArray(0)
    private var nodeDistance = IntArray(0)
    private var nodeDcodeInsert = IntArray(0)
    private var nodeCost = DoubleArray(0)
    private var nodeU = IntArray(0)

    private val costCmd = DoubleArray(BrotliConstants.NUM_COMMAND_SYMBOLS)
    private val costDist = DoubleArray(params.dist.alphabetSizeLimit)
    private val distanceHistogramSize = params.dist.alphabetSizeLimit
    private var literalCosts = DoubleArray(0)
    private var minCostCmd = 0.0
    private var modelNumBytes = 0
    private val literalHistograms = IntArray(3 * 256)
    private val histogramLiteral = IntArray(BrotliConstants.NUM_LITERAL_SYMBOLS)
    private val histogramCmd = IntArray(BrotliConstants.NUM_COMMAND_SYMBOLS)
    private val histogramDist = IntArray(MAX_EFFECTIVE_DISTANCE_ALPHABET_SIZE)
    private val costLiteral = DoubleArray(BrotliConstants.NUM_LITERAL_SYMBOLS)

    private val qPos = IntArray(8)
    private val qDistCache = IntArray(32)
    private val qCostdiff = DoubleArray(8)
    private val qCost = DoubleArray(8)
    private var qIdx = 0
    private val tmpDistCache = IntArray(4)

    private val dictMatches = IntArray(BrotliStaticDictMatches.MAX_MATCH_LEN + 1)
    private var matches = BackwardMatches(2 * (HasherH10.MAX_NUM_MATCHES + 64))
    private var numMatchesArr = IntArray(0)

    /** `BrotliInitZopfliNodes` for [n] nodes. */
    private fun initNodes(n: Int) {
        if (nodeLength.size < n) {
            nodeLength = IntArray(n)
            nodeDistance = IntArray(n)
            nodeDcodeInsert = IntArray(n)
            nodeCost = DoubleArray(n)
            nodeU = IntArray(n)
        }
        nodeLength.fill(1, 0, n)
        nodeDistance.fill(0, 0, n)
        nodeDcodeInsert.fill(0, 0, n)
        nodeCost.fill(INFINITY, 0, n)
        nodeU.fill(0, 0, n)
    }

    /** `ZopfliNodeCopyLength`. */
    private fun copyLength(i: Int): Int = nodeLength[i] and 0x1FFFFFF

    /** `ZopfliNodeLengthCode`. */
    private fun lengthCode(i: Int): Int = copyLength(i) + 9 - (nodeLength[i] ushr 25)

    /** `ZopfliNodeCopyDistance`, unsigned. */
    private fun copyDistance(i: Int): Long = nodeDistance[i].toLong() and 0xFFFFFFFFL

    /** `ZopfliNodeDistanceCode`. */
    private fun distanceCode(i: Int): Long {
        val shortCode = nodeDcodeInsert[i] ushr 27
        return if (shortCode == 0) copyDistance(i) + BrotliConstants.NUM_DISTANCE_SHORT_CODES - 1 else (shortCode - 1).toLong()
    }

    /** `ZopfliNodeCommandLength`. */
    private fun commandLength(i: Int): Int = copyLength(i) + (nodeDcodeInsert[i] and 0x7FFFFFF)

    /** `InitZopfliCostModel` for [numBytes] bytes. */
    private fun initCostModel(numBytes: Int) {
        modelNumBytes = numBytes
        if (literalCosts.size < numBytes + 2) literalCosts = DoubleArray(numBytes + 2)
    }

    /** Fill [cost] with bits per symbol of [histogram] (missing symbols priced high): `SetCost`. */
    private fun setCost(histogram: IntArray, histogramSize: Int, literalHistogram: Boolean, cost: DoubleArray) {
        var sum = 0L
        for (i in 0 until histogramSize) sum += histogram[i]
        val log2sum = f32(BrotliFastLog.fastLog2(sum))
        var missingSymbolSum = sum
        if (!literalHistogram) {
            for (i in 0 until histogramSize) if (histogram[i] == 0) missingSymbolSum++
        }
        val missingSymbolCost = f32(f32(BrotliFastLog.fastLog2(missingSymbolSum)) + 2)
        for (i in 0 until histogramSize) {
            if (histogram[i] == 0) {
                cost[i] = missingSymbolCost
                continue
            }
            cost[i] = f32(log2sum - f32(BrotliFastLog.fastLog2(histogram[i])))
            if (cost[i] < 1) cost[i] = 1.0
        }
    }

    /** Price symbols by the commands of the previous pass: `ZopfliCostModelSetFromCommands`. */
    private fun setFromCommands(
        position: Long, ringbuffer: ByteArray, mask: Int, commands: BrotliCommands, from: Int, numCommands: Int,
        lastInsertLen: Int,
    ) {
        var pos = position - lastInsertLen
        histogramLiteral.fill(0)
        histogramCmd.fill(0)
        histogramDist.fill(0)
        for (c in from until from + numCommands) {
            val inslength = commands.insertLen[c]
            val copylength = commands.copyLen(c)
            val distcode = commands.distPrefix[c] and 0x3FF
            val cmdcode = commands.cmdPrefix[c]
            histogramCmd[cmdcode]++
            if (cmdcode >= 128) histogramDist[distcode]++
            for (j in 0 until inslength) {
                histogramLiteral[ringbuffer[(pos + j).toInt() and mask].toInt() and 0xFF]++
            }
            pos += inslength.toLong() + copylength
        }
        setCost(histogramLiteral, BrotliConstants.NUM_LITERAL_SYMBOLS, true, costLiteral)
        setCost(histogramCmd, BrotliConstants.NUM_COMMAND_SYMBOLS, false, costCmd)
        setCost(histogramDist, distanceHistogramSize, false, costDist)
        var minCost = INFINITY
        for (i in 0 until BrotliConstants.NUM_COMMAND_SYMBOLS) minCost = if (minCost < costCmd[i]) minCost else costCmd[i]
        minCostCmd = minCost
        var carry = 0.0
        literalCosts[0] = 0.0
        for (i in 0 until modelNumBytes) {
            carry = f32(carry + costLiteral[ringbuffer[(position + i).toInt() and mask].toInt() and 0xFF])
            literalCosts[i + 1] = f32(literalCosts[i] + carry)
            carry = f32(carry - f32(literalCosts[i + 1] - literalCosts[i]))
        }
    }

    /** Price literals by local statistics and commands by a fixed curve: `ZopfliCostModelSetFromLiteralCosts`. */
    private fun setFromLiteralCosts(position: Long, ringbuffer: ByteArray, mask: Int) {
        BrotliLiteralCost.estimateBitCostsForLiterals(position, modelNumBytes, mask, ringbuffer, literalHistograms, literalCosts, 1)
        literalCosts[0] = 0.0
        var carry = 0.0
        for (i in 0 until modelNumBytes) {
            carry = f32(carry + literalCosts[i + 1])
            literalCosts[i + 1] = f32(literalCosts[i] + carry)
            carry = f32(carry - f32(literalCosts[i + 1] - literalCosts[i]))
        }
        for (i in 0 until BrotliConstants.NUM_COMMAND_SYMBOLS) costCmd[i] = f32(BrotliFastLog.fastLog2(11 + i))
        for (i in 0 until distanceHistogramSize) costDist[i] = f32(BrotliFastLog.fastLog2(20 + i))
        minCostCmd = f32(BrotliFastLog.fastLog2(11))
    }

    /** `ZopfliCostModelGetLiteralCosts`. */
    private fun literalCost(from: Int, to: Int): Double = f32(literalCosts[to] - literalCosts[from])

    /** `UpdateZopfliNode`. */
    private fun updateNode(pos: Int, startPos: Int, len: Int, lenCode: Int, dist: Long, shortCode: Int, cost: Double) {
        val next = pos + len
        nodeLength[next] = len or ((len + 9 - lenCode) shl 25)
        nodeDistance[next] = dist.toInt()
        nodeDcodeInsert[next] = (shortCode shl 27) or (pos - startPos)
        nodeCost[next] = cost
    }

    /** `InitStartPosQueue`. */
    private fun queueInit() {
        qIdx = 0
    }

    /** `StartPosQueueSize`. */
    private fun queueSize(): Int = minOf(qIdx, 8)

    /** Swap queue slots [a] and [b]. */
    private fun queueSwap(a: Int, b: Int) {
        val p = qPos[a]
        qPos[a] = qPos[b]
        qPos[b] = p
        val cd = qCostdiff[a]
        qCostdiff[a] = qCostdiff[b]
        qCostdiff[b] = cd
        val c = qCost[a]
        qCost[a] = qCost[b]
        qCost[b] = c
        for (k in 0 until 4) {
            val d = qDistCache[a * 4 + k]
            qDistCache[a * 4 + k] = qDistCache[b * 4 + k]
            qDistCache[b * 4 + k] = d
        }
    }

    /** `StartPosQueuePush` of [pos] with [tmpDistCache]. */
    private fun queuePush(pos: Int, costdiff: Double, cost: Double) {
        var offset = (qIdx++).inv() and 7
        val len = queueSize()
        qPos[offset] = pos
        qCostdiff[offset] = costdiff
        qCost[offset] = cost
        tmpDistCache.copyInto(qDistCache, offset * 4, 0, 4)
        for (i in 1 until len) {
            if (qCostdiff[offset and 7] > qCostdiff[(offset + 1) and 7]) queueSwap(offset and 7, (offset + 1) and 7)
            ++offset
        }
    }

    /** Slot of `StartPosQueueAt(k)`. */
    private fun queueAt(k: Int): Int = (k - qIdx) and 7

    /** The shortest copy that could still improve a later node: `ComputeMinimumCopyLength`. */
    private fun computeMinimumCopyLength(startCost: Double, numBytes: Int, pos: Int): Int {
        var minCost = startCost
        var len = 2
        var nextLenBucket = 4
        var nextLenOffset = 10
        while (pos + len <= numBytes && nodeCost[pos + len] <= minCost) {
            ++len
            if (len == nextLenOffset) {
                minCost = f32(minCost + 1.0)
                nextLenOffset += nextLenBucket
                nextLenBucket *= 2
            }
        }
        return len
    }

    /** The last node on the path to [pos] whose command updates the distance cache: `ComputeDistanceShortcut`. */
    private fun computeDistanceShortcut(blockStart: Long, pos: Int): Int {
        val clen = copyLength(pos)
        val ilen = nodeDcodeInsert[pos] and 0x7FFFFFF
        val dist = copyDistance(pos)
        return if (pos == 0) {
            0
        } else if (dist + clen <= blockStart + pos && dist <= maxBackwardLimit && distanceCode(pos) > 0) {
            pos
        } else {
            nodeU[pos - clen - ilen]
        }
    }

    /** The last four distances at [pos] on the best path, into [tmpDistCache]: `ComputeDistanceCache`. */
    private fun computeDistanceCache(pos: Int, startingDistCache: IntArray) {
        var idx = 0
        var p = nodeU[pos]
        while (idx < 4 && p > 0) {
            val ilen = nodeDcodeInsert[p] and 0x7FFFFFF
            val clen = copyLength(p)
            tmpDistCache[idx++] = nodeDistance[p]
            p = nodeU[p - clen - ilen]
        }
        var s = 0
        while (idx < 4) tmpDistCache[idx++] = startingDistCache[s++]
    }

    /** Store [pos]'s shortcut and queue it as a command start if it beats literals: `EvaluateNode`. */
    private fun evaluateNode(blockStart: Long, pos: Int, startingDistCache: IntArray) {
        val nodeCostValue = nodeCost[pos]
        nodeU[pos] = computeDistanceShortcut(blockStart, pos)
        if (nodeCostValue <= literalCost(0, pos)) {
            val costdiff = f32(nodeCostValue - literalCost(0, pos))
            computeDistanceCache(pos, startingDistCache)
            queuePush(pos, costdiff, nodeCostValue)
        }
    }

    /**
     * Relax the nodes reachable by a command ending a copy that starts at [pos], from the queued
     * command starts, with the last distances and [numMatches] matches from [matchesAt]:
     * `UpdateNodes`. Returns the longest copy length that improved a node.
     */
    private fun updateNodes(
        numBytes: Int, blockStart: Long, pos: Int, ringbuffer: ByteArray, mask: Int, startingDistCache: IntArray,
        numMatches: Int, m: BackwardMatches, matchesAt: Int,
    ): Int {
        val curIx = blockStart + pos
        val curIxMasked = curIx.toInt() and mask
        val maxDistance = minOf(curIx, maxBackwardLimit)
        val dictionaryStart = minOf(curIx, maxBackwardLimit)
        val maxLen = numBytes - pos
        var result = 0
        evaluateNode(blockStart, pos, startingDistCache)
        val minLen = run {
            val s = queueAt(0)
            val minCost = f32(f32(qCost[s] + minCostCmd) + literalCost(qPos[s], pos))
            computeMinimumCopyLength(minCost, numBytes, pos)
        }
        var k = 0
        while (k < maxIters && k < queueSize()) {
            val s = queueAt(k)
            val start = qPos[s]
            val inscode = BrotliPrefix.insertLengthCode(pos - start)
            val startCostdiff = qCostdiff[s]
            val baseCost = f32(f32(startCostdiff + BrotliPrefix.INS_EXTRA[inscode]) + literalCost(0, pos))
            var bestLen = minLen - 1
            var j = 0
            while (j < BrotliConstants.NUM_DISTANCE_SHORT_CODES && bestLen < maxLen) {
                val backward = qDistCache[s * 4 + DISTANCE_CACHE_INDEX[j]].toLong() + DISTANCE_CACHE_OFFSET[j]
                if (curIxMasked + bestLen > mask) break
                val continuation = ringbuffer[curIxMasked + bestLen]
                if (backward < 0 || backward > dictionaryStart) {
                    ++j
                    continue
                }
                if (backward > maxDistance || backward == 0L) {
                    ++j
                    continue
                }
                val prevIx = (curIx - backward).toInt() and mask
                if (prevIx + bestLen > mask || continuation != ringbuffer[prevIx + bestLen]) {
                    ++j
                    continue
                }
                val len = BrotliBytes.findMatchLengthWithLimit(ringbuffer, prevIx, curIxMasked, maxLen)
                val distCost = f32(baseCost + costDist[j])
                for (l in bestLen + 1..len) {
                    val copycode = BrotliPrefix.copyLengthCode(l)
                    val cmdcode = BrotliPrefix.combineLengthCodes(inscode, copycode, j == 0)
                    val cost = f32(f32((if (cmdcode < 128) baseCost else distCost) + BrotliPrefix.COPY_EXTRA[copycode]) + costCmd[cmdcode])
                    if (cost < nodeCost[pos + l]) {
                        updateNode(pos, start, l, l, backward, j + 1, cost)
                        result = maxOf(result, l)
                    }
                    bestLen = l
                }
                ++j
            }
            if (k >= 2) {
                ++k
                continue
            }
            var len = minLen
            for (jm in 0 until numMatches) {
                val mi = matchesAt + jm
                val dist = m.distanceOf(mi)
                val isDictionaryMatch = dist > dictionaryStart
                val distCode = (dist + BrotliConstants.NUM_DISTANCE_SHORT_CODES - 1).toInt()
                val prefix = BrotliPrefix.encodeCopyDistance(
                    distCode, params.dist.numDirectDistanceCodes, params.dist.distancePostfixBits,
                ).toInt()
                val distSymbol = prefix and 0xFFFF
                val distnumextra = distSymbol ushr 10
                val distCost = f32(f32(baseCost + distnumextra) + costDist[distSymbol and 0x3FF])
                val maxMatchLen = m.length(mi)
                if (len < maxMatchLen && (isDictionaryMatch || maxMatchLen > maxZopfliLen)) len = maxMatchLen
                while (len <= maxMatchLen) {
                    val lenCode = if (isDictionaryMatch) m.lengthCode(mi) else len
                    val copycode = BrotliPrefix.copyLengthCode(lenCode)
                    val cmdcode = BrotliPrefix.combineLengthCodes(inscode, copycode, false)
                    val cost = f32(f32(distCost + BrotliPrefix.COPY_EXTRA[copycode]) + costCmd[cmdcode])
                    if (cost < nodeCost[pos + len]) {
                        updateNode(pos, start, len, lenCode, dist, 0, cost)
                        result = maxOf(result, len)
                    }
                    ++len
                }
            }
            ++k
        }
        return result
    }

    /** Link the cheapest path from the end back to the start; returns its command count: `ComputeShortestPathFromNodes`. */
    private fun computeShortestPathFromNodes(numBytes: Int): Int {
        var index = numBytes
        var numCommands = 0
        while ((nodeDcodeInsert[index] and 0x7FFFFFF) == 0 && nodeLength[index] == 1) --index
        nodeU[index] = -1
        while (index != 0) {
            val len = commandLength(index)
            index -= len
            nodeU[index] = len
            numCommands++
        }
        return numCommands
    }

    /** Append the path's commands to [buf] and update [distCache]: `BrotliZopfliCreateCommands`. */
    private fun createCommands(numBytes: Int, blockStart: Long, distCache: IntArray, buf: BrotliCommandBuffer, at: Int) {
        var pos = 0
        var offset = nodeU[0]
        var i = 0
        val commands = buf.commands
        while (offset != -1) {
            val next = pos + offset
            val copyLen = copyLength(next)
            var insertLength = nodeDcodeInsert[next] and 0x7FFFFFF
            pos += insertLength
            offset = nodeU[next]
            if (i == 0) {
                insertLength += buf.lastInsertLen
                buf.lastInsertLen = 0
            }
            val distance = copyDistance(next)
            val lenCode = lengthCode(next)
            val dictionaryStart = minOf(blockStart + pos, maxBackwardLimit)
            val isDictionary = distance > dictionaryStart
            val distCode = distanceCode(next)
            commands.init(at + i, params.dist, insertLength, copyLen, lenCode - copyLen, distCode.toInt())
            if (!isDictionary && distCode > 0) {
                distCache[3] = distCache[2]
                distCache[2] = distCache[1]
                distCache[1] = distCache[0]
                distCache[0] = distance.toInt()
            }
            buf.numLiterals += insertLength
            pos += copyLen
            ++i
        }
        buf.lastInsertLen += numBytes - pos
    }

    /**
     * Quality 10: one pass finding matches and relaxing nodes together, priced by literal
     * statistics: `BrotliCreateZopfliBackwardReferences` with `BrotliZopfliComputeShortestPath`.
     */
    fun createZopfliBackwardReferences(
        numBytes: Int, position: Long, ringbuffer: ByteArray, mask: Int, hasher: HasherH10, distCache: IntArray,
        buf: BrotliCommandBuffer,
    ) {
        initNodes(numBytes + 1)
        val storeEnd = if (numBytes >= HasherH10.STORE_LOOKAHEAD) position + numBytes - HasherH10.STORE_LOOKAHEAD + 1 else position
        nodeLength[0] = 0
        nodeCost[0] = 0.0
        initCostModel(numBytes)
        setFromLiteralCosts(position, ringbuffer, mask)
        queueInit()
        var i = 0
        while (i + HasherH10.HASH_TYPE_LENGTH - 1 < numBytes) {
            val pos = position + i
            val maxDistance = minOf(pos, maxBackwardLimit)
            val dictionaryStart = minOf(pos, maxBackwardLimit)
            var numMatches = hasher.findAllMatches(
                ringbuffer, mask, pos, numBytes - i, maxDistance, dictionaryStart, params, matches, 0, dictMatches,
            )
            if (numMatches > 0 && matches.length(numMatches - 1) > maxZopfliLen) {
                matches.copy(0, numMatches - 1)
                numMatches = 1
            }
            var skip = updateNodes(numBytes, position, i, ringbuffer, mask, distCache, numMatches, matches, 0)
            if (skip < LONG_COPY_QUICK_STEP) skip = 0
            if (numMatches == 1 && matches.length(0) > maxZopfliLen) skip = maxOf(matches.length(0), skip)
            if (skip > 1) {
                hasher.storeRange(ringbuffer, mask, pos + 1, minOf(pos + skip, storeEnd))
                skip--
                while (skip != 0) {
                    i++
                    if (i + HasherH10.HASH_TYPE_LENGTH - 1 >= numBytes) break
                    evaluateNode(position, i, distCache)
                    skip--
                }
            }
            i++
        }
        val n = computeShortestPathFromNodes(numBytes)
        buf.commands.ensureCapacity(buf.numCommands + n + 1)
        val at = buf.numCommands
        buf.numCommands += n
        createCommands(numBytes, position, distCache, buf, at)
    }

    /** The relaxation pass over matches gathered beforehand: `ZopfliIterate`. Returns the command count. */
    private fun zopfliIterate(numBytes: Int, position: Long, ringbuffer: ByteArray, mask: Int, distCache: IntArray): Int {
        var curMatchPos = 0
        nodeLength[0] = 0
        nodeCost[0] = 0.0
        queueInit()
        var i = 0
        while (i + 3 < numBytes) {
            var skip = updateNodes(numBytes, position, i, ringbuffer, mask, distCache, numMatchesArr[i], matches, curMatchPos)
            if (skip < LONG_COPY_QUICK_STEP) skip = 0
            curMatchPos += numMatchesArr[i]
            if (numMatchesArr[i] == 1 && matches.length(curMatchPos - 1) > maxZopfliLen) {
                skip = maxOf(matches.length(curMatchPos - 1), skip)
            }
            if (skip > 1) {
                skip--
                while (skip != 0) {
                    i++
                    if (i + 3 >= numBytes) break
                    evaluateNode(position, i, distCache)
                    curMatchPos += numMatchesArr[i]
                    skip--
                }
            }
            i++
        }
        return computeShortestPathFromNodes(numBytes)
    }

    /**
     * Quality 11: gather all matches first, then two relaxation passes, the second priced by
     * the commands of the first: `BrotliCreateHqZopfliBackwardReferences`.
     */
    fun createHqZopfliBackwardReferences(
        numBytes: Int, position: Long, ringbuffer: ByteArray, mask: Int, hasher: HasherH10, distCache: IntArray,
        buf: BrotliCommandBuffer,
    ) {
        if (numMatchesArr.size < numBytes) numMatchesArr = IntArray(numBytes) else numMatchesArr.fill(0, 0, numBytes)
        matches.ensureCapacity(4 * numBytes)
        val storeEnd = if (numBytes >= HasherH10.STORE_LOOKAHEAD) position + numBytes - HasherH10.STORE_LOOKAHEAD + 1 else position
        var curMatchPos = 0
        var i = 0
        while (i + HasherH10.HASH_TYPE_LENGTH - 1 < numBytes) {
            val pos = position + i
            val maxDistance = minOf(pos, maxBackwardLimit)
            val dictionaryStart = minOf(pos, maxBackwardLimit)
            val maxLength = numBytes - i
            matches.ensureCapacity(curMatchPos + HasherH10.MAX_NUM_MATCHES)
            val numFoundMatches = hasher.findAllMatches(
                ringbuffer, mask, pos, maxLength, maxDistance, dictionaryStart, params, matches, curMatchPos, dictMatches,
            )
            val curMatchEnd = curMatchPos + numFoundMatches
            numMatchesArr[i] = numFoundMatches
            if (numFoundMatches > 0) {
                val matchLen = matches.length(curMatchEnd - 1)
                if (matchLen > MAX_ZOPFLI_LEN_QUALITY_11) {
                    val skip = matchLen - 1
                    matches.copy(curMatchPos++, curMatchEnd - 1)
                    numMatchesArr[i] = 1
                    hasher.storeRange(ringbuffer, mask, pos + 1, minOf(pos + matchLen, storeEnd))
                    numMatchesArr.fill(0, i + 1, i + 1 + skip)
                    i += skip
                } else {
                    curMatchPos = curMatchEnd
                }
            }
            i++
        }
        val origNumLiterals = buf.numLiterals
        val origLastInsertLen = buf.lastInsertLen
        val origDistCache = distCache.copyOf(4)
        val origNumCommands = buf.numCommands
        initCostModel(numBytes)
        for (iter in 0 until 2) {
            initNodes(numBytes + 1)
            if (iter == 0) {
                setFromLiteralCosts(position, ringbuffer, mask)
            } else {
                setFromCommands(
                    position, ringbuffer, mask, buf.commands, origNumCommands, buf.numCommands - origNumCommands, origLastInsertLen,
                )
            }
            buf.numCommands = origNumCommands
            buf.numLiterals = origNumLiterals
            buf.lastInsertLen = origLastInsertLen
            origDistCache.copyInto(distCache, 0, 0, 4)
            val n = zopfliIterate(numBytes, position, ringbuffer, mask, distCache)
            buf.commands.ensureCapacity(buf.numCommands + n + 1)
            val at = buf.numCommands
            buf.numCommands += n
            createCommands(numBytes, position, distCache, buf, at)
        }
    }

    /** backward_references_hq.c's and quality.h's constants. */
    private companion object {
        /** `kInfinity`, 1.7e38f. */
        val INFINITY = f32(1.7e38)
        const val MAX_EFFECTIVE_DISTANCE_ALPHABET_SIZE = 544
        const val MAX_ZOPFLI_LEN_QUALITY_10 = 150
        const val MAX_ZOPFLI_LEN_QUALITY_11 = 325
        const val LONG_COPY_QUICK_STEP = 16384
        val DISTANCE_CACHE_INDEX = intArrayOf(0, 1, 2, 3, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1)
        val DISTANCE_CACHE_OFFSET = intArrayOf(0, 0, 0, 0, -1, 1, -2, 2, -3, 3, -1, 1, -2, 2, -3, 3)
    }
}
