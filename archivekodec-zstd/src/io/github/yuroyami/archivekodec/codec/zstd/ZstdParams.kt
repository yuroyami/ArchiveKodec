/*
 * Ported from zstd 1.5.5 (lib/compress: clevels.h, zstd_compress.c).
 *
 * Copyright (c) Meta Platforms, Inc. and affiliates. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification, are
 * permitted provided that the following conditions are met:
 *  - Redistributions of source code must retain the above copyright notice, this list of
 *    conditions and the following disclaimer.
 *  - Redistributions in binary form must reproduce the above copyright notice, this list of
 *    conditions and the following disclaimer in the documentation and/or other materials
 *    provided with the distribution.
 *  - Neither the name Facebook, nor Meta, nor the names of its contributors may be used to
 *    endorse or promote products derived from this software without specific prior written
 *    permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS
 * OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF
 * MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE
 * COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
 * EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE
 * GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
 * NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
 * OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package io.github.yuroyami.archivekodec.codec.zstd

/** zstd's strategies, in its order. */
internal object Strategy {
    const val FAST = 1
    const val DFAST = 2
    const val GREEDY = 3
    const val LAZY = 4
    const val LAZY2 = 5
    const val BTLAZY2 = 6
    const val BTOPT = 7
    const val BTULTRA = 8
    const val BTULTRA2 = 9
}

/** The largest window this encoder uses: 8 MiB, the most RFC 8878 asks every decoder to support. */
internal const val MAX_WINDOW_LOG = 23

/**
 * One level's parameters, as zstd names them: window, chain and hash table sizes (as logs),
 * search depth (log), minimum match, target length and strategy.
 */
internal class ZstdParams(
    val windowLog: Int, val chainLog: Int, val hashLog: Int, val searchLog: Int,
    val minMatch: Int, val targetLength: Int, val strategy: Int,
) {
    /** The match finder keeps the links of 2^[cycleLog] positions; a binary tree has two for each. */
    val cycleLog: Int get() = chainLog - if (strategy >= Strategy.BTLAZY2) 1 else 0

    companion object {
        // zstd's level tables, for inputs above 256 KiB (or of unknown size), up to 256 KiB, up
        // to 128 KiB and up to 16 KiB. Row 0 is the base of the negative levels.
        private val TABLES = arrayOf(
            arrayOf(
                intArrayOf(19, 12, 13, 1, 6, 1, 1), intArrayOf(19, 13, 14, 1, 7, 0, 1), intArrayOf(20, 15, 16, 1, 6, 0, 1),
                intArrayOf(21, 16, 17, 1, 5, 0, 2), intArrayOf(21, 18, 18, 1, 5, 0, 2), intArrayOf(21, 18, 19, 3, 5, 2, 3),
                intArrayOf(21, 18, 19, 3, 5, 4, 4), intArrayOf(21, 19, 20, 4, 5, 8, 4), intArrayOf(21, 19, 20, 4, 5, 16, 5),
                intArrayOf(22, 20, 21, 4, 5, 16, 5), intArrayOf(22, 21, 22, 5, 5, 16, 5), intArrayOf(22, 21, 22, 6, 5, 16, 5),
                intArrayOf(22, 22, 23, 6, 5, 32, 5), intArrayOf(22, 22, 22, 4, 5, 32, 6), intArrayOf(22, 22, 23, 5, 5, 32, 6),
                intArrayOf(22, 23, 23, 6, 5, 32, 6), intArrayOf(22, 22, 22, 5, 5, 48, 7), intArrayOf(23, 23, 22, 5, 4, 64, 7),
                intArrayOf(23, 23, 22, 6, 3, 64, 8), intArrayOf(23, 24, 22, 7, 3, 256, 9), intArrayOf(25, 25, 23, 7, 3, 256, 9),
                intArrayOf(26, 26, 24, 7, 3, 512, 9), intArrayOf(27, 27, 25, 9, 3, 999, 9),
            ),
            arrayOf(
                intArrayOf(18, 12, 13, 1, 5, 1, 1), intArrayOf(18, 13, 14, 1, 6, 0, 1), intArrayOf(18, 14, 14, 1, 5, 0, 2),
                intArrayOf(18, 16, 16, 1, 4, 0, 2), intArrayOf(18, 16, 17, 3, 5, 2, 3), intArrayOf(18, 17, 18, 5, 5, 2, 3),
                intArrayOf(18, 18, 19, 3, 5, 4, 4), intArrayOf(18, 18, 19, 4, 4, 4, 4), intArrayOf(18, 18, 19, 4, 4, 8, 5),
                intArrayOf(18, 18, 19, 5, 4, 8, 5), intArrayOf(18, 18, 19, 6, 4, 8, 5), intArrayOf(18, 18, 19, 5, 4, 12, 6),
                intArrayOf(18, 19, 19, 7, 4, 12, 6), intArrayOf(18, 18, 19, 4, 4, 16, 7), intArrayOf(18, 18, 19, 4, 3, 32, 7),
                intArrayOf(18, 18, 19, 6, 3, 128, 7), intArrayOf(18, 19, 19, 6, 3, 128, 8), intArrayOf(18, 19, 19, 8, 3, 256, 8),
                intArrayOf(18, 19, 19, 6, 3, 128, 9), intArrayOf(18, 19, 19, 8, 3, 256, 9), intArrayOf(18, 19, 19, 10, 3, 512, 9),
                intArrayOf(18, 19, 19, 12, 3, 512, 9), intArrayOf(18, 19, 19, 13, 3, 999, 9),
            ),
            arrayOf(
                intArrayOf(17, 12, 12, 1, 5, 1, 1), intArrayOf(17, 12, 13, 1, 6, 0, 1), intArrayOf(17, 13, 15, 1, 5, 0, 1),
                intArrayOf(17, 15, 16, 2, 5, 0, 2), intArrayOf(17, 17, 17, 2, 4, 0, 2), intArrayOf(17, 16, 17, 3, 4, 2, 3),
                intArrayOf(17, 16, 17, 3, 4, 4, 4), intArrayOf(17, 16, 17, 3, 4, 8, 5), intArrayOf(17, 16, 17, 4, 4, 8, 5),
                intArrayOf(17, 16, 17, 5, 4, 8, 5), intArrayOf(17, 16, 17, 6, 4, 8, 5), intArrayOf(17, 17, 17, 5, 4, 8, 6),
                intArrayOf(17, 18, 17, 7, 4, 12, 6), intArrayOf(17, 18, 17, 3, 4, 12, 7), intArrayOf(17, 18, 17, 4, 3, 32, 7),
                intArrayOf(17, 18, 17, 6, 3, 256, 7), intArrayOf(17, 18, 17, 6, 3, 128, 8), intArrayOf(17, 18, 17, 8, 3, 256, 8),
                intArrayOf(17, 18, 17, 10, 3, 512, 8), intArrayOf(17, 18, 17, 5, 3, 256, 9), intArrayOf(17, 18, 17, 7, 3, 512, 9),
                intArrayOf(17, 18, 17, 9, 3, 512, 9), intArrayOf(17, 18, 17, 11, 3, 999, 9),
            ),
            arrayOf(
                intArrayOf(14, 12, 13, 1, 5, 1, 1), intArrayOf(14, 14, 15, 1, 5, 0, 1), intArrayOf(14, 14, 15, 1, 4, 0, 1),
                intArrayOf(14, 14, 15, 2, 4, 0, 2), intArrayOf(14, 14, 14, 4, 4, 2, 3), intArrayOf(14, 14, 14, 3, 4, 4, 4),
                intArrayOf(14, 14, 14, 4, 4, 8, 5), intArrayOf(14, 14, 14, 6, 4, 8, 5), intArrayOf(14, 14, 14, 8, 4, 8, 5),
                intArrayOf(14, 15, 14, 5, 4, 8, 6), intArrayOf(14, 15, 14, 9, 4, 8, 6), intArrayOf(14, 15, 14, 3, 4, 12, 7),
                intArrayOf(14, 15, 14, 4, 3, 24, 7), intArrayOf(14, 15, 14, 5, 3, 32, 8), intArrayOf(14, 15, 15, 6, 3, 64, 8),
                intArrayOf(14, 15, 15, 7, 3, 256, 8), intArrayOf(14, 15, 15, 5, 3, 48, 9), intArrayOf(14, 15, 15, 6, 3, 128, 9),
                intArrayOf(14, 15, 15, 7, 3, 256, 9), intArrayOf(14, 15, 15, 8, 3, 256, 9), intArrayOf(14, 15, 15, 8, 3, 512, 9),
                intArrayOf(14, 15, 15, 9, 3, 512, 9), intArrayOf(14, 15, 15, 10, 3, 999, 9),
            ),
        )

        /**
         * The parameters of [level] (-7 to 22; 0 means 3) for [size] bytes of input, or of unknown
         * size when -1, with the window shrunk to the input and capped at [MAX_WINDOW_LOG]; with
         * [longDistance], the window is [LDM_WINDOW_LOG] before it shrinks, as `zstd --long`.
         */
        fun of(level: Int, size: Long, longDistance: Boolean = false): ZstdParams {
            val table = when {
                size < 0 -> 0
                else -> (if (size <= 256 * 1024) 1 else 0) + (if (size <= 128 * 1024) 1 else 0) + (if (size <= 16 * 1024) 1 else 0)
            }
            val row = TABLES[table][if (level < 0) 0 else if (level == 0) 3 else level]
            var windowLog = if (longDistance) LDM_WINDOW_LOG else minOf(row[0], MAX_WINDOW_LOG)
            var hashLog = row[2]
            var chainLog = row[1]
            val strategy = row[6]
            val targetLength = if (level < 0) -level else row[5]
            if (size >= 0 && size < (1L shl 30)) {
                val sourceLog = if (size < 64) 6 else highBit((size - 1).toInt()) + 1
                if (windowLog > sourceLog) windowLog = sourceLog
            }
            if (hashLog > windowLog + 1) hashLog = windowLog + 1
            val cycleLog = chainLog - if (strategy >= Strategy.BTLAZY2) 1 else 0
            if (cycleLog > windowLog) chainLog -= cycleLog - windowLog
            if (windowLog < 10) windowLog = 10
            return ZstdParams(windowLog, chainLog, hashLog, row[3], row[4], targetLength, strategy)
        }

        // ZSTD_USE_CDICT_PARAMS_SRCSIZE_CUTOFF and _DICTSIZE_MULTIPLIER, and attachDictSizeCutoffs.
        private const val CDICT_SOURCE_CUTOFF = 128 * 1024
        private const val CDICT_DICTIONARY_MULTIPLIER = 6L
        private val ATTACH_CUTOFFS = intArrayOf(0, 8, 16, 32, 32, 32, 32, 32, 8, 8)

        /**
         * The parameters of [level] for [size] bytes of input after [dictionarySize] bytes of
         * dictionary content in a dictionary of [dictionaryTotal] bytes, as `zstd -D` picks them:
         * an input under 128 KiB or six times the content takes the dictionary's own parameters
         * (sized for the dictionary and a small input), others the level's for input and
         * dictionary together. The window, which the frame declares, covers the input alone when
         * zstd attaches the dictionary's tables, and the input and dictionary when it copies them
         * or loads the dictionary.
         */
        fun ofDictionary(level: Int, size: Long, dictionarySize: Int, dictionaryTotal: Int): ZstdParams {
            val dict = dictionarySize.toLong()
            if (size < CDICT_SOURCE_CUTOFF || size < dict * CDICT_DICTIONARY_MULTIPLIER) {
                // ZSTD_createCDict: an unknown source size becomes dictionary + 500 for the row
                // (500 - 1 after the unsigned wrap) and 513 bytes for the adjustment.
                val total = dictionaryTotal.toLong()
                // `zstd -D` asks for dedicated dictionary search: for greedy to lazy2, rows for
                // the dictionary alone (ZSTD_dedicatedDictSearch_getCParams), when they suit it.
                val dedicated = adjusted(level, total, 0, total)
                val isDedicated = dedicated.strategy in Strategy.GREEDY..Strategy.LAZY2 &&
                    dedicated.hashLog + 2 > dedicated.chainLog && dedicated.chainLog <= 24
                val cdict = if (isDedicated) dedicated else adjusted(level, total + 499, 513, total)
                val attach = isDedicated || size <= ATTACH_CUTOFFS[cdict.strategy] * 1024L
                val windowLog = if (attach) of(level, size).windowLog else adjusted(level, size + dict, size, dict).windowLog
                return ZstdParams(windowLog, cdict.chainLog, cdict.hashLog, cdict.searchLog, cdict.minMatch, cdict.targetLength, cdict.strategy)
            }
            return adjusted(level, size + dict, size, dict)
        }

        /** ZSTD_getParams(level, [size], [dictionarySize]), as ZDICT_analyzeEntropy asks for its statistics; [size] 0 is unknown. */
        fun forStatistics(level: Int, size: Long, dictionarySize: Int): ZstdParams {
            val dict = dictionarySize.toLong()
            if (size > 0) return adjusted(level, size + dict, size, dict)
            // An unknown size: the row of dictionary + 500 bytes, and no adjustment for the source.
            return adjusted(level, if (dict > 0) dict + 499 else -1, -1, dict)
        }

        /** ZSTD_getCParams_internal for a table row of [rowSize] bytes, then ZSTD_adjustCParams_internal for [size] and [dictionarySize]. */
        private fun adjusted(level: Int, rowSize: Long, size: Long, dictionarySize: Long): ZstdParams {
            val table = if (rowSize < 0) 0 else (if (rowSize <= 256 * 1024) 1 else 0) + (if (rowSize <= 128 * 1024) 1 else 0) + (if (rowSize <= 16 * 1024) 1 else 0)
            val row = TABLES[table][if (level < 0) 0 else if (level == 0) 3 else level]
            var windowLog = minOf(row[0], MAX_WINDOW_LOG)
            var hashLog = row[2]
            var chainLog = row[1]
            val strategy = row[6]
            val targetLength = if (level < 0) -level else row[5]
            val total = size + dictionarySize
            if (size >= 0 && total < (1L shl 30)) {
                val sourceLog = if (total < 64) 6 else highBit((total - 1).toInt()) + 1
                if (windowLog > sourceLog) windowLog = sourceLog
            }
            // ZSTD_dictAndWindowLog: tables large enough to reach the dictionary and the window.
            val window = 1L shl windowLog
            val reachLog = when {
                size < 0 -> 32
                dictionarySize == 0L || window >= total -> windowLog
                dictionarySize + window >= 1L shl 31 -> 31
                else -> highBit((dictionarySize + window - 1).toInt()) + 1
            }
            if (hashLog > reachLog + 1) hashLog = reachLog + 1
            val cycleLog = chainLog - if (strategy >= Strategy.BTLAZY2) 1 else 0
            if (cycleLog > reachLog) chainLog -= cycleLog - reachLog
            if (windowLog < 10) windowLog = 10
            return ZstdParams(windowLog, chainLog, hashLog, row[3], row[4], targetLength, strategy)
        }
    }
}
