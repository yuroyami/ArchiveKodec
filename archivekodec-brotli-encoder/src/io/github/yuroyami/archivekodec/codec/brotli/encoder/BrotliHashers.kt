/*
 * Ported from brotli 1.1.0 (c/enc: hash.h and its hash_*_inc.h).
 *
 * Copyright 2010 Google Inc. All Rights Reserved.
 * Copyright 2018 Google Inc. All Rights Reserved. (hash_rolling_inc.h, hash_composite_inc.h)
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

import io.github.yuroyami.archivekodec.util.hash64
import io.github.yuroyami.archivekodec.codec.brotli.BrotliBytes
import io.github.yuroyami.archivekodec.codec.brotli.BrotliDictionary
import io.github.yuroyami.archivekodec.codec.brotli.BrotliFastLog

/** The best match found so far: hash.h's `HasherSearchResult`. */
internal class HasherSearchResult {
    var len = 0
    var distance = 0L
    var score = 0L
    var lenCodeDelta = 0

    /** Copy all fields of [o]. */
    fun copyFrom(o: HasherSearchResult) {
        len = o.len
        distance = o.distance
        score = o.score
        lenCodeDelta = o.lenCodeDelta
    }
}

/**
 * A match finder over the ring buffer: hash.h's `Hasher` with its per-type functions. Positions
 * are brotli's (wrapped) stream positions; [store] and [findLongestMatch] read the ring buffer
 * at (position and mask).
 */
internal abstract class BrotliHasher {
    /** Static dictionary lookups and hits: `dict_num_lookups`, `dict_num_matches`. */
    var dictNumLookups = 0L
    var dictNumMatches = 0L

    /** Bytes a hash reads: `HashTypeLength`. */
    abstract val hashTypeLength: Int

    /** Bytes [store] needs past its position: `StoreLookahead`. */
    abstract val storeLookahead: Int

    /** Reset the tables for a new stream (contents equal to brotli's for any read entry): `Prepare`. */
    abstract fun prepare()

    /**
     * `Prepare` with the size of the first block and the ring buffer it starts: [prepare] for
     * every hasher but the rolling one, which starts its hash from the first bytes.
     */
    open fun prepare(inputSize: Int, data: ByteArray) = prepare()

    /** Index position [ix]: `Store`. */
    abstract fun store(data: ByteArray, mask: Int, ix: Long)

    /** Index positions [start] until [end]: `StoreRange`. */
    fun storeRange(data: ByteArray, mask: Int, start: Long, end: Long) {
        var i = start
        while (i < end) {
            store(data, mask, i)
            ++i
        }
    }

    /** Index the three positions before [position], which needed the new block: `StitchToPreviousBlock`. */
    open fun stitchToPreviousBlock(numBytes: Int, position: Long, data: ByteArray, mask: Int) {
        if (numBytes >= hashTypeLength - 1 && position >= 3) {
            store(data, mask, position - 3)
            store(data, mask, position - 2)
            store(data, mask, position - 1)
        }
    }

    /** Derive the extra distance candidates from the last two distances: `PrepareDistanceCache`. */
    open fun prepareDistanceCache(distCache: IntArray) {}

    /**
     * Look for a match at [curIx] better than [out] and index [curIx]: `FindLongestMatch`.
     * [maxBackward] bounds ring buffer distances, [dictionaryDistance] is where dictionary
     * distances start and [maxDistance] is the largest encodable distance.
     */
    abstract fun findLongestMatch(
        data: ByteArray, mask: Int, distCache: IntArray, curIx: Long, maxLength: Int,
        maxBackward: Long, dictionaryDistance: Long, maxDistance: Long, out: HasherSearchResult,
    )

    /** Try the one or two dictionary words hashed for the bytes at [at]: `SearchInStaticDictionary`. */
    protected fun searchInStaticDictionary(
        data: ByteArray, at: Int, maxLength: Int, maxBackward: Long, maxDistance: Long,
        out: HasherSearchResult, shallow: Boolean,
    ) {
        if (dictNumMatches < (dictNumLookups ushr 7)) return
        val words = BrotliEncoderDictionary.hashWords
        val lengths = BrotliEncoderDictionary.hashLengths
        var key = BrotliEncoderDictionary.hash(data, at, 14) shl 1
        val n = if (shallow) 1 else 2
        for (i in 0 until n) {
            ++dictNumLookups
            val len = lengths[key]
            if (len != 0 && testStaticDictionaryItem(len, words[key], data, at, maxLength, maxBackward, maxDistance, out)) {
                ++dictNumMatches
            }
            ++key
        }
    }

    /** Whether word [wordIdx] of length [len], possibly cut, beats [out]: `TestStaticDictionaryItem`. */
    private fun testStaticDictionaryItem(
        len: Int, wordIdx: Int, data: ByteArray, at: Int, maxLength: Int, maxBackward: Long, maxDistance: Long,
        out: HasherSearchResult,
    ): Boolean {
        if (len > maxLength) return false
        val dict = BrotliDictionary.data
        val offset = BrotliDictionary.OFFSETS[len] + len * wordIdx
        var matchlen = 0
        while (matchlen < len && data[at + matchlen] == dict[offset + matchlen]) ++matchlen
        if (matchlen + CUTOFF_TRANSFORMS_COUNT <= len || matchlen == 0) return false
        val cut = len - matchlen
        val transformId = (cut shl 2) + ((CUTOFF_TRANSFORMS ushr (cut * 6)) and 0x3F).toInt()
        val backward = maxBackward + 1 + wordIdx + (transformId.toLong() shl BrotliDictionary.SIZE_BITS[len])
        if (backward > maxDistance) return false
        val score = backwardReferenceScore(matchlen, backward)
        if (score < out.score) return false
        out.len = matchlen
        out.lenCodeDelta = len - matchlen
        out.distance = backward
        out.score = score
        return true
    }

    /** Scoring and hashing constants of hash.h. */
    companion object {
        const val HASH_MUL_32 = 0x1E35A7BD
        const val HASH_MUL_64 = 0x1FE35A7BD3579BD3L
        const val LITERAL_BYTE_SCORE = 135L
        const val DISTANCE_BIT_PENALTY = 30L
        const val SCORE_BASE = DISTANCE_BIT_PENALTY * 8 * 8
        private const val CUTOFF_TRANSFORMS_COUNT = 10
        private const val CUTOFF_TRANSFORMS = 0x071B520ADA2D3200L

        /** `BackwardReferenceScore`. */
        fun backwardReferenceScore(copyLength: Int, backward: Long): Long =
            SCORE_BASE + LITERAL_BYTE_SCORE * copyLength - DISTANCE_BIT_PENALTY * BrotliFastLog.log2FloorNonZero(backward)

        /** `BackwardReferenceScoreUsingLastDistance`. */
        fun backwardReferenceScoreUsingLastDistance(copyLength: Int): Long =
            LITERAL_BYTE_SCORE * copyLength + SCORE_BASE + 15

        /** `BackwardReferencePenaltyUsingLastDistance`. */
        fun backwardReferencePenaltyUsingLastDistance(distanceShortCode: Int): Long =
            39L + ((0x1CA10 ushr (distanceShortCode and 0xE)) and 0xE)

        /** Fill entries 4 and up of [distCache] from entries 0 and 1: `PrepareDistanceCache`. */
        fun prepareDistanceCache(distCache: IntArray, numDistances: Int) {
            if (numDistances > 4) {
                val last = distCache[0]
                distCache[4] = last - 1
                distCache[5] = last + 1
                distCache[6] = last - 2
                distCache[7] = last + 2
                distCache[8] = last - 3
                distCache[9] = last + 3
                if (numDistances > 10) {
                    val next = distCache[1]
                    distCache[10] = next - 1
                    distCache[11] = next + 1
                    distCache[12] = next - 2
                    distCache[13] = next + 2
                    distCache[14] = next - 3
                    distCache[15] = next + 3
                }
            }
        }

        /** The hasher for [params]: `HasherSetup`'s type switch (qualities 2 to 9; H35, H55 and H65 for large windows). */
        fun create(params: BrotliEncoderParams): BrotliHasher {
            val h = params.chooseHasher()
            return when (h.type) {
                2 -> HasherQuickly(bucketBits = 16, sweepBits = 0, hashLen = 5, useDictionary = true)
                3 -> HasherQuickly(bucketBits = 16, sweepBits = 1, hashLen = 5, useDictionary = false)
                4 -> HasherQuickly(bucketBits = 17, sweepBits = 2, hashLen = 5, useDictionary = true)
                54 -> HasherQuickly(bucketBits = 20, sweepBits = 2, hashLen = 7, useDictionary = false)
                5 -> HasherLongestMatch(h.bucketBits, h.blockBits, h.numLastDistancesToCheck)
                6 -> HasherLongestMatch64(h.blockBits, h.numLastDistancesToCheck)
                40 -> HasherForgetfulChain(numBanks = 1, bankBits = 16, numLastDistancesToCheck = 4, params.quality)
                41 -> HasherForgetfulChain(numBanks = 1, bankBits = 16, numLastDistancesToCheck = 10, params.quality)
                42 -> HasherForgetfulChain(numBanks = 512, bankBits = 9, numLastDistancesToCheck = 16, params.quality)
                35 -> HasherComposite(
                    HasherQuickly(bucketBits = 16, sweepBits = 1, hashLen = 5, useDictionary = false), HasherRolling(jump = 4),
                )
                55 -> HasherComposite(
                    HasherQuickly(bucketBits = 20, sweepBits = 2, hashLen = 7, useDictionary = false), HasherRolling(jump = 4),
                )
                65 -> HasherComposite(HasherLongestMatch64(h.blockBits, h.numLastDistancesToCheck), HasherRolling(jump = 1))
                else -> throw IllegalArgumentException("no brotli hasher of type ${h.type}")
            }
        }
    }
}

/**
 * One position per bucket (or a sweep of 2^[sweepBits] buckets) keyed by [hashLen] bytes:
 * hash_longest_match_quickly_inc.h, as brotli instantiates it for H2, H3, H4 and H54.
 */
internal class HasherQuickly(
    private val bucketBits: Int, sweepBits: Int, hashLen: Int, private val useDictionary: Boolean,
) : BrotliHasher() {
    private val bucketMask = (1 shl bucketBits) - 1
    private val sweep = 1 shl sweepBits
    private val sweepMask = (sweep - 1) shl 3
    private val hashShift = 64 - 8 * hashLen
    private val buckets = IntArray(1 shl bucketBits)

    override val hashTypeLength get() = 8
    override val storeLookahead get() = 8

    /** `HashBytes`. */
    private fun hashBytes(data: ByteArray, p: Int): Int =
        hash64(data, p, hashShift, (HASH_MUL_64 ushr 32).toInt(), HASH_MUL_64.toInt(), bucketBits)

    override fun prepare() = buckets.fill(0)

    override fun store(data: ByteArray, mask: Int, ix: Long) {
        val key = hashBytes(data, ix.toInt() and mask)
        if (sweep == 1) {
            buckets[key] = ix.toInt()
        } else {
            val off = ix.toInt() and sweepMask
            buckets[(key + off) and bucketMask] = ix.toInt()
        }
    }

    override fun findLongestMatch(
        data: ByteArray, mask: Int, distCache: IntArray, curIx: Long, maxLength: Int,
        maxBackward: Long, dictionaryDistance: Long, maxDistance: Long, out: HasherSearchResult,
    ) {
        val bestLenIn = out.len
        val curIxMasked = curIx.toInt() and mask
        var compareChar = data[curIxMasked + bestLenIn]
        val key = hashBytes(data, curIxMasked)
        val minScore = out.score
        var bestScore = out.score
        var bestLen = bestLenIn
        val cachedBackward = distCache[0].toLong()
        out.lenCodeDelta = 0
        if (cachedBackward in 1..curIx) {
            val prevIx = (curIx - cachedBackward).toInt() and mask
            if (compareChar == data[prevIx + bestLen]) {
                val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
                if (len >= 4) {
                    val score = backwardReferenceScoreUsingLastDistance(len)
                    if (bestScore < score) {
                        out.len = len
                        out.distance = cachedBackward
                        out.score = score
                        if (sweep == 1) {
                            buckets[key] = curIx.toInt()
                            return
                        }
                        bestLen = len
                        bestScore = score
                        compareChar = data[curIxMasked + len]
                    }
                }
            }
        }
        var keyOut = 0
        if (sweep == 1) {
            val prev = buckets[key].toLong() and 0xFFFFFFFFL
            buckets[key] = curIx.toInt()
            val backward = curIx - prev
            val prevIx = prev.toInt() and mask
            if (compareChar != data[prevIx + bestLenIn]) return
            if (backward <= 0 || backward > maxBackward) return
            val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
            if (len >= 4) {
                val score = backwardReferenceScore(len, backward)
                if (bestScore < score) {
                    out.len = len
                    out.distance = backward
                    out.score = score
                    return
                }
            }
        } else {
            keyOut = (key + ((curIx.toInt() and sweepMask))) and bucketMask
            for (i in 0 until sweep) {
                val prev = buckets[(key + (i shl 3)) and bucketMask].toLong() and 0xFFFFFFFFL
                val backward = curIx - prev
                val prevIx = prev.toInt() and mask
                if (compareChar != data[prevIx + bestLen]) continue
                if (backward <= 0 || backward > maxBackward) continue
                val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
                if (len >= 4) {
                    val score = backwardReferenceScore(len, backward)
                    if (bestScore < score) {
                        bestLen = len
                        out.len = len
                        compareChar = data[curIxMasked + len]
                        bestScore = score
                        out.score = score
                        out.distance = backward
                    }
                }
            }
        }
        if (useDictionary && minScore == out.score) {
            searchInStaticDictionary(data, curIxMasked, maxLength, dictionaryDistance, maxDistance, out, shallow = true)
        }
        if (sweep != 1) buckets[keyOut] = curIx.toInt()
    }
}

/**
 * Per bucket, a ring of the last 2^[blockBits] positions with the same 4-byte hash:
 * hash_longest_match_inc.h (H5).
 */
internal class HasherLongestMatch(
    bucketBits: Int, private val blockBits: Int, private val numLastDistancesToCheck: Int,
) : BrotliHasher() {
    private val hashShift = 32 - bucketBits
    private val blockSize = 1 shl blockBits
    private val blockMask = blockSize - 1
    private val num = IntArray(1 shl bucketBits)
    private val buckets = IntArray((1 shl bucketBits) shl blockBits)

    override val hashTypeLength get() = 4
    override val storeLookahead get() = 4

    /** `HashBytes`. */
    private fun hashBytes(data: ByteArray, p: Int): Int = (BrotliBytes.load32(data, p) * HASH_MUL_32) ushr hashShift

    override fun prepare() = num.fill(0)

    override fun store(data: ByteArray, mask: Int, ix: Long) {
        val key = hashBytes(data, ix.toInt() and mask)
        val minorIx = num[key] and blockMask
        buckets[minorIx + (key shl blockBits)] = ix.toInt()
        num[key] = (num[key] + 1) and 0xFFFF
    }

    override fun prepareDistanceCache(distCache: IntArray) = prepareDistanceCache(distCache, numLastDistancesToCheck)

    override fun findLongestMatch(
        data: ByteArray, mask: Int, distCache: IntArray, curIx: Long, maxLength: Int,
        maxBackward: Long, dictionaryDistance: Long, maxDistance: Long, out: HasherSearchResult,
    ) {
        val curIxMasked = curIx.toInt() and mask
        val minScore = out.score
        var bestScore = out.score
        var bestLen = out.len
        out.len = 0
        out.lenCodeDelta = 0
        for (i in 0 until numLastDistancesToCheck) {
            val backward = distCache[i].toLong()
            if (backward <= 0 || backward > curIx) continue
            if (backward > maxBackward) continue
            val prevIx = (curIx - backward).toInt() and mask
            if (curIxMasked + bestLen > mask || prevIx + bestLen > mask ||
                data[curIxMasked + bestLen] != data[prevIx + bestLen]
            ) continue
            val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
            if (len >= 3 || (len == 2 && i < 2)) {
                var score = backwardReferenceScoreUsingLastDistance(len)
                if (bestScore < score) {
                    if (i != 0) score -= backwardReferencePenaltyUsingLastDistance(i)
                    if (bestScore < score) {
                        bestScore = score
                        bestLen = len
                        out.len = bestLen
                        out.distance = backward
                        out.score = bestScore
                    }
                }
            }
        }
        val key = hashBytes(data, curIxMasked)
        val bucket = key shl blockBits
        val n = num[key]
        val down = if (n > blockSize) n - blockSize else 0
        var i = n
        while (i > down) {
            --i
            val prev = buckets[bucket + (i and blockMask)].toLong() and 0xFFFFFFFFL
            val backward = curIx - prev
            if (backward < 0 || backward > maxBackward) break
            val prevIx = prev.toInt() and mask
            if (curIxMasked + bestLen > mask || prevIx + bestLen > mask ||
                data[curIxMasked + bestLen] != data[prevIx + bestLen]
            ) continue
            val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
            if (len >= 4) {
                val score = backwardReferenceScore(len, backward)
                if (bestScore < score) {
                    bestScore = score
                    bestLen = len
                    out.len = bestLen
                    out.distance = backward
                    out.score = bestScore
                }
            }
        }
        buckets[bucket + (n and blockMask)] = curIx.toInt()
        num[key] = (n + 1) and 0xFFFF
        if (minScore == out.score) {
            searchInStaticDictionary(data, curIxMasked, maxLength, dictionaryDistance, maxDistance, out, shallow = false)
        }
    }
}

/**
 * [HasherLongestMatch] keyed by 5 bytes into 2^15 buckets, checking 4 bytes before measuring:
 * hash_longest_match64_inc.h (H6).
 */
internal class HasherLongestMatch64(
    private val blockBits: Int, private val numLastDistancesToCheck: Int,
) : BrotliHasher() {
    private val blockSize = 1 shl blockBits
    private val blockMask = blockSize - 1
    private val hashMulHigh = ((HASH_MUL_64 shl (64 - 5 * 8)) ushr 32).toInt()
    private val hashMulLow = (HASH_MUL_64 shl (64 - 5 * 8)).toInt()
    private val num = IntArray(1 shl BUCKET_BITS)
    private val buckets = IntArray((1 shl BUCKET_BITS) shl blockBits)

    override val hashTypeLength get() = 8
    override val storeLookahead get() = 8

    /** `HashBytes`. */
    private fun hashBytes(data: ByteArray, p: Int): Int = hash64(data, p, 0, hashMulHigh, hashMulLow, BUCKET_BITS)

    override fun prepare() = num.fill(0)

    override fun store(data: ByteArray, mask: Int, ix: Long) {
        val key = hashBytes(data, ix.toInt() and mask)
        val minorIx = num[key] and blockMask
        num[key] = (num[key] + 1) and 0xFFFF
        buckets[minorIx + (key shl blockBits)] = ix.toInt()
    }

    override fun prepareDistanceCache(distCache: IntArray) = prepareDistanceCache(distCache, numLastDistancesToCheck)

    override fun findLongestMatch(
        data: ByteArray, mask: Int, distCache: IntArray, curIx: Long, maxLength: Int,
        maxBackward: Long, dictionaryDistance: Long, maxDistance: Long, out: HasherSearchResult,
    ) {
        val curIxMasked = curIx.toInt() and mask
        val minScore = out.score
        var bestScore = out.score
        var bestLen = out.len
        out.len = 0
        out.lenCodeDelta = 0
        for (i in 0 until numLastDistancesToCheck) {
            val backward = distCache[i].toLong()
            if (backward <= 0 || backward > curIx) continue
            if (backward > maxBackward) continue
            val prevIx = (curIx - backward).toInt() and mask
            if (curIxMasked + bestLen > mask || prevIx + bestLen > mask ||
                data[curIxMasked + bestLen] != data[prevIx + bestLen]
            ) continue
            val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
            if (len >= 3 || (len == 2 && i < 2)) {
                var score = backwardReferenceScoreUsingLastDistance(len)
                if (bestScore < score) {
                    if (i != 0) score -= backwardReferencePenaltyUsingLastDistance(i)
                    if (bestScore < score) {
                        bestScore = score
                        bestLen = len
                        out.len = bestLen
                        out.distance = backward
                        out.score = bestScore
                    }
                }
            }
        }
        val key = hashBytes(data, curIxMasked)
        val bucket = key shl blockBits
        val n = num[key]
        val down = if (n > blockSize) n - blockSize else 0
        val first4 = BrotliBytes.load32(data, curIxMasked)
        val maxLengthM4 = maxLength - 4
        var i = n
        while (i > down) {
            --i
            val prev = buckets[bucket + (i and blockMask)].toLong() and 0xFFFFFFFFL
            val backward = curIx - prev
            if (backward < 0 || backward > maxBackward) break
            val prevIx = prev.toInt() and mask
            if (curIxMasked + bestLen > mask || prevIx + bestLen > mask ||
                data[curIxMasked + bestLen] != data[prevIx + bestLen]
            ) continue
            if (first4 != BrotliBytes.load32(data, prevIx)) continue
            val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx + 4, curIxMasked + 4, maxLengthM4) + 4
            val score = backwardReferenceScore(len, backward)
            if (bestScore < score) {
                bestScore = score
                bestLen = len
                out.len = bestLen
                out.distance = backward
                out.score = bestScore
            }
        }
        buckets[bucket + (n and blockMask)] = curIx.toInt()
        num[key] = (n + 1) and 0xFFFF
        if (minScore == out.score) {
            searchInStaticDictionary(data, curIxMasked, maxLength, dictionaryDistance, maxDistance, out, shallow = false)
        }
    }

    /** Fixed table size of H6. */
    private companion object {
        const val BUCKET_BITS = 15
    }
}

/**
 * Hash chains of 4-byte keys whose nodes live in [numBanks] banks of 2^[bankBits] slots, the
 * oldest slots reused: hash_forgetful_chain_inc.h (H40, H41, H42).
 */
internal class HasherForgetfulChain(
    private val numBanks: Int, private val bankBits: Int, private val numLastDistancesToCheck: Int, quality: Int,
) : BrotliHasher() {
    private val bankSize = 1 shl bankBits
    private val maxHops = (if (quality > 6) 7 else 8) shl (quality - 4)
    private val addr = IntArray(BUCKET_SIZE)
    private val head = IntArray(BUCKET_SIZE)
    private val tinyHash = ByteArray(65536)
    private val slotDelta = IntArray(numBanks * bankSize)
    private val slotNext = IntArray(numBanks * bankSize)
    private val freeSlotIdx = IntArray(numBanks)

    override val hashTypeLength get() = 4
    override val storeLookahead get() = 4

    /** `HashBytes`. */
    private fun hashBytes(data: ByteArray, p: Int): Int = (BrotliBytes.load32(data, p) * HASH_MUL_32) ushr (32 - BUCKET_BITS)

    override fun prepare() {
        addr.fill(0xCCCCCCCC.toInt())
        head.fill(0)
        tinyHash.fill(0)
        freeSlotIdx.fill(0)
    }

    override fun store(data: ByteArray, mask: Int, ix: Long) {
        val key = hashBytes(data, ix.toInt() and mask)
        val bank = key and (numBanks - 1)
        val idx = freeSlotIdx[bank] and (bankSize - 1)
        freeSlotIdx[bank] = (freeSlotIdx[bank] + 1) and 0xFFFF
        var delta = ix - (addr[key].toLong() and 0xFFFFFFFFL)
        tinyHash[ix.toInt() and 0xFFFF] = key.toByte()
        if (delta < 0 || delta > 0xFFFF) delta = 0xFFFF
        val slot = (bank shl bankBits) + idx
        slotDelta[slot] = delta.toInt()
        slotNext[slot] = head[key]
        addr[key] = ix.toInt()
        head[key] = idx
    }

    override fun prepareDistanceCache(distCache: IntArray) = prepareDistanceCache(distCache, numLastDistancesToCheck)

    override fun findLongestMatch(
        data: ByteArray, mask: Int, distCache: IntArray, curIx: Long, maxLength: Int,
        maxBackward: Long, dictionaryDistance: Long, maxDistance: Long, out: HasherSearchResult,
    ) {
        val curIxMasked = curIx.toInt() and mask
        val minScore = out.score
        var bestScore = out.score
        var bestLen = out.len
        val key = hashBytes(data, curIxMasked)
        val tiny = key.toByte()
        out.len = 0
        out.lenCodeDelta = 0
        for (i in 0 until numLastDistancesToCheck) {
            val backward = distCache[i].toLong()
            val prev = curIx - backward
            if (i > 0 && tinyHash[prev.toInt() and 0xFFFF] != tiny) continue
            if (backward <= 0 || backward > curIx || backward > maxBackward) continue
            val prevIx = prev.toInt() and mask
            val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
            if (len >= 2) {
                var score = backwardReferenceScoreUsingLastDistance(len)
                if (bestScore < score) {
                    if (i != 0) score -= backwardReferencePenaltyUsingLastDistance(i)
                    if (bestScore < score) {
                        bestScore = score
                        bestLen = len
                        out.len = bestLen
                        out.distance = backward
                        out.score = bestScore
                    }
                }
            }
        }
        val bankBase = (key and (numBanks - 1)) shl bankBits
        var backward = 0L
        var hops = maxHops
        var delta = curIx - (addr[key].toLong() and 0xFFFFFFFFL)
        var slot = head[key]
        while (hops-- > 0) {
            val last = slot
            if (delta < 0) break
            backward += delta
            if (backward > maxBackward) break
            val prevIx = (curIx - backward).toInt() and mask
            slot = slotNext[bankBase + last]
            delta = slotDelta[bankBase + last].toLong()
            if (curIxMasked + bestLen > mask || prevIx + bestLen > mask ||
                data[curIxMasked + bestLen] != data[prevIx + bestLen]
            ) continue
            val len = BrotliBytes.findMatchLengthWithLimit(data, prevIx, curIxMasked, maxLength)
            if (len >= 4) {
                val score = backwardReferenceScore(len, backward)
                if (bestScore < score) {
                    bestScore = score
                    bestLen = len
                    out.len = bestLen
                    out.distance = backward
                    out.score = bestScore
                }
            }
        }
        store(data, mask, curIx)
        if (out.score == minScore) {
            searchInStaticDictionary(data, curIxMasked, maxLength, dictionaryDistance, maxDistance, out, shallow = false)
        }
    }

    /** Fixed table size of H40 to H42. */
    private companion object {
        const val BUCKET_BITS = 15
        const val BUCKET_SIZE = 1 shl BUCKET_BITS
    }
}

/**
 * Two hashers searched one after the other, the second improving on the first's match:
 * hash_composite_inc.h, as brotli instantiates it for large windows (H35, H55, H65).
 */
internal class HasherComposite(private val a: BrotliHasher, private val b: BrotliHasher) : BrotliHasher() {
    override val hashTypeLength get() = maxOf(a.hashTypeLength, b.hashTypeLength)
    override val storeLookahead get() = maxOf(a.storeLookahead, b.storeLookahead)

    override fun prepare() {
        a.prepare()
        b.prepare()
    }

    override fun prepare(inputSize: Int, data: ByteArray) {
        a.prepare(inputSize, data)
        b.prepare(inputSize, data)
    }

    override fun store(data: ByteArray, mask: Int, ix: Long) {
        a.store(data, mask, ix)
        b.store(data, mask, ix)
    }

    override fun stitchToPreviousBlock(numBytes: Int, position: Long, data: ByteArray, mask: Int) {
        a.stitchToPreviousBlock(numBytes, position, data, mask)
        b.stitchToPreviousBlock(numBytes, position, data, mask)
    }

    override fun prepareDistanceCache(distCache: IntArray) {
        a.prepareDistanceCache(distCache)
        b.prepareDistanceCache(distCache)
    }

    override fun findLongestMatch(
        data: ByteArray, mask: Int, distCache: IntArray, curIx: Long, maxLength: Int,
        maxBackward: Long, dictionaryDistance: Long, maxDistance: Long, out: HasherSearchResult,
    ) {
        a.findLongestMatch(data, mask, distCache, curIx, maxLength, maxBackward, dictionaryDistance, maxDistance, out)
        b.findLongestMatch(data, mask, distCache, curIx, maxLength, maxBackward, dictionaryDistance, maxDistance, out)
    }
}

/**
 * A rolling hash over 32-byte chunks (every [jump]th byte), one position per bucket, for
 * matches far back: hash_rolling_inc.h, as brotli instantiates it for HROLLING_FAST ([jump] 4)
 * and HROLLING ([jump] 1). It indexes positions as the search passes them, not through [store],
 * and searches no dictionary.
 */
internal class HasherRolling(private val jump: Int) : BrotliHasher() {
    private val table = IntArray(NUM_BUCKETS).also { it.fill(INVALID_POS) }
    private var state = 0
    private var nextIx = 0L
    private val factorRemove: Int = run {
        var f = 1
        var i = 0
        while (i < CHUNK_LEN) {
            f *= FACTOR
            i += jump
        }
        f
    }

    override val hashTypeLength get() = 4
    override val storeLookahead get() = 4

    /** The table is filled once, by `Initialize`; `Prepare` only restarts the hash. */
    override fun prepare() {}

    override fun prepare(inputSize: Int, data: ByteArray) = prepareAt(inputSize.toLong(), data, 0)

    /** `Prepare` over the [inputSize] bytes of [data] from [start]: too few leave the hash as it was. */
    private fun prepareAt(inputSize: Long, data: ByteArray, start: Int) {
        if (inputSize < CHUNK_LEN) return
        var h = 0
        var i = 0
        while (i < CHUNK_LEN) {
            h = FACTOR * h + (data[start + i].toInt() and 0xFF) + 1
            i += jump
        }
        state = h
    }

    override fun store(data: ByteArray, mask: Int, ix: Long) {}

    /** Restart the hash at [position], rounded up to a multiple of [jump]: `StitchToPreviousBlock`. */
    override fun stitchToPreviousBlock(numBytes: Int, position: Long, data: ByteArray, mask: Int) {
        var pos = position
        var available = numBytes.toLong()
        if ((pos and (jump - 1).toLong()) != 0L) {
            val diff = jump - (pos and (jump - 1).toLong())
            available = if (diff > available) 0 else available - diff
            pos += diff
        }
        val posMasked = pos and mask.toLong()
        if (available > mask - posMasked) available = mask - posMasked
        prepareAt(available, data, posMasked.toInt())
        nextIx = pos
    }

    override fun findLongestMatch(
        data: ByteArray, mask: Int, distCache: IntArray, curIx: Long, maxLength: Int,
        maxBackward: Long, dictionaryDistance: Long, maxDistance: Long, out: HasherSearchResult,
    ) {
        if ((curIx and (jump - 1).toLong()) != 0L) return
        if (maxLength < CHUNK_LEN) return
        val curIxMasked = curIx.toInt() and mask
        var pos = nextIx
        while (pos <= curIx) {
            val code = state and MASK
            val rem = data[pos.toInt() and mask].toInt() and 0xFF
            val add = data[(pos + CHUNK_LEN).toInt() and mask].toInt() and 0xFF
            state = FACTOR * state + (add + 1) - factorRemove * (rem + 1)
            if (code < NUM_BUCKETS) {
                val found = table[code]
                table[code] = pos.toInt()
                if (pos == curIx && found != INVALID_POS) {
                    // 32-bit, as brotli's table: distances up to 4 GiB work past 4 GiB of input.
                    val backward = (curIx - (found.toLong() and 0xFFFFFFFFL)) and 0xFFFFFFFFL
                    if (backward <= maxBackward) {
                        val foundMasked = found and mask
                        val len = BrotliBytes.findMatchLengthWithLimit(data, foundMasked, curIxMasked, maxLength)
                        if (len >= 4 && len > out.len) {
                            val score = backwardReferenceScore(len, backward)
                            if (score > out.score) {
                                out.len = len
                                out.distance = backward
                                out.score = score
                                out.lenCodeDelta = 0
                            }
                        }
                    }
                }
            }
            pos += jump
        }
        nextIx = curIx + jump
    }

    /** hash.h's HROLLING parameters. */
    private companion object {
        const val CHUNK_LEN = 32
        const val NUM_BUCKETS = 16777216
        const val MASK = NUM_BUCKETS * 64 - 1
        const val FACTOR = 69069
        const val INVALID_POS = -1
    }
}
