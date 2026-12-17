/*
 * Ported from brotli 1.1.0 (c/enc: metablock.c).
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

/**
 * The meta-block layout of qualities 10 and 11: metablock.c's `BrotliBuildMetaBlock` with its
 * distance-parameter search, block splitting, context-modelled histograms and clustering.
 */
internal object BrotliMetaBlock {
    private const val MAX_NUMBER_OF_HISTOGRAMS = 256

    /**
     * Bits of the distance symbols and extra bits of [cmds] under [newParams], or null when a
     * distance does not fit them: `ComputeDistanceCost`.
     */
    private fun computeDistanceCost(
        cmds: BrotliCommands, numCommands: Int, origParams: BrotliDistanceParams, newParams: BrotliDistanceParams,
        tmp: HistogramDistance, distanceCluster: BrotliCluster,
    ): Double? {
        var extraBits = 0.0
        tmp.clear()
        val equalParams = origParams.distancePostfixBits == newParams.distancePostfixBits &&
            origParams.numDirectDistanceCodes == newParams.numDirectDistanceCodes
        for (i in 0 until numCommands) {
            if (cmds.copyLen(i) != 0 && cmds.cmdPrefix[i] >= 128) {
                val distPrefix: Int
                if (equalParams) {
                    distPrefix = cmds.distPrefix[i]
                } else {
                    val distance = cmds.restoreDistanceCode(i, origParams)
                    if ((distance.toLong() and 0xFFFFFFFFL) > newParams.maxDistance) return null
                    distPrefix = (BrotliPrefix.encodeCopyDistance(
                        distance, newParams.numDirectDistanceCodes, newParams.distancePostfixBits,
                    ) and 0xFFFF).toInt()
                }
                tmp.add(distPrefix and 0x3FF)
                extraBits += (distPrefix ushr 10).toDouble()
            }
        }
        return distanceCluster.populationCost(tmp) + extraBits
    }

    /** Re-encode the distances of [cmds] for [newParams]: `RecomputeDistancePrefixes`. */
    private fun recomputeDistancePrefixes(
        cmds: BrotliCommands, numCommands: Int, origParams: BrotliDistanceParams, newParams: BrotliDistanceParams,
    ) {
        if (origParams.distancePostfixBits == newParams.distancePostfixBits &&
            origParams.numDirectDistanceCodes == newParams.numDirectDistanceCodes
        ) {
            return
        }
        for (i in 0 until numCommands) {
            if (cmds.copyLen(i) != 0 && cmds.cmdPrefix[i] >= 128) {
                val prefix = BrotliPrefix.encodeCopyDistance(
                    cmds.restoreDistanceCode(i, origParams), newParams.numDirectDistanceCodes, newParams.distancePostfixBits,
                )
                cmds.distPrefix[i] = (prefix and 0xFFFF).toInt()
                cmds.distExtra[i] = (prefix ushr 16).toInt()
            }
        }
    }

    /**
     * Fill [mb] for [numCommands] commands over the ring buffer from [pos], choosing distance
     * parameters (and re-encoding the commands' distances for them): `BrotliBuildMetaBlock`.
     * Returns the chosen parameters.
     */
    fun build(
        ringbuffer: ByteArray, pos: Long, mask: Int, params: BrotliEncoderParams, prevByte: Int, prevByte2: Int,
        cmds: BrotliCommands, numCommands: Int, literalContextMode: Int, mb: MetaBlockSplit,
    ): BrotliDistanceParams {
        val origParams = params.dist
        var chosen = origParams
        var ndirectMsb = 0
        var checkOrig = true
        var bestDistCost = 1e99
        val tmp = HistogramDistance()
        val literalCluster = BrotliCluster { HistogramLiteral() }
        val distanceCluster = BrotliCluster { HistogramDistance() }
        for (npostfix in 0..BrotliConstants.MAX_NPOSTFIX) {
            while (ndirectMsb < 16) {
                val ndirect = ndirectMsb shl npostfix
                val newParams = BrotliDistanceParams(npostfix, ndirect, params.largeWindow)
                if (npostfix == origParams.distancePostfixBits && ndirect == origParams.numDirectDistanceCodes) checkOrig = false
                val distCost = computeDistanceCost(cmds, numCommands, origParams, newParams, tmp, distanceCluster)
                if (distCost == null || distCost > bestDistCost) break
                bestDistCost = distCost
                chosen = newParams
                ndirectMsb++
            }
            if (ndirectMsb > 0) ndirectMsb--
            ndirectMsb /= 2
        }
        if (checkOrig) {
            val distCost = computeDistanceCost(cmds, numCommands, origParams, origParams, tmp, distanceCluster)!!
            if (distCost < bestDistCost) chosen = origParams
        }
        recomputeDistancePrefixes(cmds, numCommands, origParams, chosen)

        BrotliHqBlockSplitter.splitBlock(
            cmds, numCommands, ringbuffer, pos, mask, params, mb.literalSplit, mb.commandSplit, mb.distanceSplit,
        )
        val literalTypes = mb.literalSplit.numTypes
        val literalContextModes = IntArray(literalTypes) { literalContextMode }
        val literalHistogramsSize = literalTypes shl BrotliConstants.LITERAL_CONTEXT_BITS
        val literalHistograms = Array(literalHistogramsSize) { HistogramLiteral() }
        val distanceHistogramsSize = mb.distanceSplit.numTypes shl BrotliConstants.DISTANCE_CONTEXT_BITS
        val distanceHistograms = Array(distanceHistogramsSize) { HistogramDistance() }
        mb.commandHistogramsSize = mb.commandSplit.numTypes
        mb.commandHistograms = Array(mb.commandHistogramsSize) { HistogramCommand() }
        BrotliHistograms.buildHistogramsWithContext(
            cmds, numCommands, mb.literalSplit, mb.commandSplit, mb.distanceSplit, ringbuffer, pos, mask.toLong(),
            prevByte, prevByte2, literalContextModes, literalHistograms, mb.commandHistograms, distanceHistograms,
        )

        mb.literalContextMapSize = literalHistogramsSize
        mb.literalContextMap = IntArray(literalHistogramsSize)
        mb.literalHistograms = Array(literalHistogramsSize) { HistogramLiteral() }
        mb.literalHistogramsSize = literalCluster.clusterHistograms(
            literalHistograms, literalHistogramsSize, MAX_NUMBER_OF_HISTOGRAMS, mb.literalHistograms, mb.literalContextMap,
        )

        mb.distanceContextMapSize = distanceHistogramsSize
        mb.distanceContextMap = IntArray(distanceHistogramsSize)
        mb.distanceHistograms = Array(distanceHistogramsSize) { HistogramDistance() }
        mb.distanceHistogramsSize = distanceCluster.clusterHistograms(
            distanceHistograms, distanceHistogramsSize, MAX_NUMBER_OF_HISTOGRAMS, mb.distanceHistograms, mb.distanceContextMap,
        )
        return chosen
    }
}
