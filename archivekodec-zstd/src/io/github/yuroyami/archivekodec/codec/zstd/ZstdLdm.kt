/*
 * Ported from zstd 1.5.5 (lib/compress: zstd_ldm.c, zstd_ldm_geartab.h).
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

import io.github.yuroyami.archivekodec.checksum.XxHash64

// Long-distance matching (`zstd --long`): positions are cut where a gear rolling hash meets a
// mask, the 64 bytes before each cut are hashed into buckets, and a cut whose bytes were seen
// before, anywhere in the window, becomes a match of at least 64 bytes. The matches feed the
// level's parser: below btopt they are taken as they come and the parser fills the gaps; from
// btopt they are offered to the optimal parser as candidates.

/** zstd's window of a frame with long-distance matching, as `zstd --long` (ZSTD_LDM_DEFAULT_WINDOW_LOG). */
internal const val LDM_WINDOW_LOG = 27

private const val LDM_BUCKET_SIZE_LOG = 3
private const val LDM_MIN_MATCH_LENGTH = 64
private const val LDM_HASH_RLOG = 7
private const val LDM_HASHLOG_MIN = 6
private const val LDM_BATCH_SIZE = 64
private const val LDM_MAX_CHUNK = 1 shl 20
private const val HASH_READ_SIZE = 8

/** zstd's first window index: index = position + 2 (ZSTD_WINDOW_START_INDEX). */
private const val START_INDEX = 2

/** The gear hash's byte table, zstd_ldm_geartab.h's ZSTD_ldm_gearTab. */
private val GEAR = longArrayOf(
    -0xA4708D3A08888A4L, -0x7B6CA0D994853BEEL, -0x49B85256358CF334L, -0x4F9A44B4EEB04E22L,
    0x34584E7E8C3A9FD0L, 0x4E97E17C6AE26B05L, 0x3A03D743BC99A604L, -0x3132FBDBDD3BFBB1L,
    0x76DE76C58524259EL, -0x637AD709A4521536L, -0x79A9C8F91DF68AD7L, 0x2902475FA375D889L,
    -0x504CD568C65A141AL, -0x31D8EB25C77C19C7L, 0x21EAF821722E69EL, 0x37B628620B628L,
    0x49A8D455D88CAF5L, -0x7AA928EE196A7EC0L, 0x4F7AE74FC605C1FL, -0x7D60F3CB9742C5E0L,
    0x4FFDC885C625179EL, -0x7B8C21FB75C250E5L, 0x51008822B05646B2L, 0x69D75D12B2D1CC5FL,
    -0x7362B5E6EA6EAB44L, -0x3C33EF0B5442BFFDL, -0x2F9223E313468C6FL, -0x41B71918127FCFD2L,
    0x3481DB31CEE03547L, -0x533C0983255E2DF0L, 0x65CB771D8C7F96CCL, -0x714D8E88FAA8DC23L,
    -0x38766AF2BB326B42L, -0x6CB01523C8FF4ED5L, 0x5E485F11EDBDF182L, 0x1E2E2A46FD64767AL,
    0x2969CA71D82EFA7CL, -0x62B9166CA14445D2L, -0x1FA94981FA197DD5L, -0x6B28C0AA8C62FC60L,
    -0x328FEF424964A5FDL, 0x455EF9FCD79B82F4L, -0x79634AB578B63E9FL, 0x38D1A4FA6185D225L,
    -0x4B8AE9906B441645L, -0x5BEBCAB78DF6A60FL, 0x7AED4780BA6B26BAL, -0x2F31D9BBC61FDCEEL,
    -0x7BC9928B9F872AF8L, -0x573168C38D12E842L, 0x21C323A29A430B01L, -0x669D29E81C507F12L,
    -0x54F316E2637308A5L, 0x530E8EE6D19A4DBCL, 0x2EF68C0CF53F5D72L, -0x3FC597E9BF57AAFAL,
    0x496E4E9F9C310967L, 0x78580472B59B14A0L, 0x273824C23B388577L, 0x66BF923AD45CB553L,
    0x47AE1A5A2492BA86L, 0x35E304569E229659L, 0x4765182A46870B6FL, 0x6CBAB625E9099412L,
    -0x225365D1A67ADD3FL, 0x7172086E666624F2L, -0x20AFFC35AFC487C9L, -0x773F3E2487A9C2F7L,
    0x58D51865ACFC289DL, 0x177671AEC65224F1L, -0x486275DBE169829L, 0x2BE1E101CAD9A49AL,
    0x6625682F6E29186BL, 0x399553457AC06E50L, 0x35DFFB4C23ABB74L, 0x429DB2591F54AADEL,
    -0x3AD7FD57FC82EFF7L, 0x6ACB27381F0B25F3L, -0xBA1DAAE11B07DC5L, -0x74F15D266A7F3D09L,
    0x3BED519CBCB4E1E1L, 0xFF452823DBB010AL, -0x62BD129EB0C22D99L, 0x5B9313C06257C57BL,
    -0x5EEB47FF74A1EBBEL, -0x3E01CEE3EE3EC2B5L, 0x66E8763EA34C5568L, -0x7467D50E3D9D0FA3L,
    -0x11778905558A0449L, -0x759D5B2F2E8D44D6L, -0x3EC26B5C48BB6569L, 0x6DBBBA9DC15D037CL,
    -0x3879EFE0E26D1F0FL, -0x28797E56F85F4865L, -0x9E550D69D365447L, 0x2CFD16FCD3CB7AD9L,
    -0x7973A498BB9DB2DFL, 0x25E650899C74DDD7L, -0x45FBD50B583C8B9DL, 0x4EB1A539465A3ECAL,
    -0x41F6240FC4FA2A36L, 0x774E5A362B5472BAL, 0x47A1221229D183CDL, 0x504B0CA18EF5A2DFL,
    -0x200420421DBA9147L, 0x46CD2B2FBEE34634L, -0xD5107017E62673DL, 0x357F5276D4599D61L,
    0x24A5483879C453E3L, 0x88026889192B4B9L, 0x28DA96671782DBECL, 0x4EF37C40588E9AAAL,
    -0x77C846F9AE43604DL, -0x3E9B08BE2C0F1A2AL, -0x43ECA5F58FB48F46L, 0x69CD868F7622ADAL,
    -0x43C845761F463F55L, 0x47C14A01323552F6L, 0x4F00794BACEE98BBL, 0x7107DE7D637A69D5L,
    -0x775086C4490DDAA2L, -0xC39B99478664A68L, -0x3D7739E95580C4A7L, -0x7E359C30BD035C03L,
    -0x7727A531C95D98B5L, 0xD056BD3792389E7L, -0x1AA3C693B1622CD3L, -0x4104AFBA8E193F5AL,
    -0x6954CDEEA16E1734L, -0x407534E72170C72FL, 0x66DAE58801672606L, -0x7CC49FE878DCE805L,
    -0x4783E90D2E36D79CL, -0x2489958B1A749964L, -0x769A607A39EBE842L, -0x3725527A9FEE15F4L,
    0x76A4B565B6FE7EAEL, -0x5B962F7A09DC8CEEL, -0x550FC9A97C5C1694L, 0x4DBB746F8424F7B8L,
    0x638755AF4E4ACC1L, 0x3D7807F5BDE64486L, 0x17BE6D8F5BBB7639L, 0x903F0CD44DC35DCL,
    0x67B672EAFDF1196CL, -0x5989006C12B37D0FL, 0x521D1004C5053D9DL, 0x37BA9AD09CCC9202L,
    -0x7B1AB2D6855304AFL, 0xA0B4B776A143445L, 0x820D471E20B348EL, 0x1874383CB83D46DCL,
    -0x681211385E101EE4L, -0x4CCF1AF4E423BD56L, 0x1DD91955CE70E032L, -0x5AEB324770D6C62BL,
    0x2791233FD90DB9D3L, 0x7B670A4CC50F7A9BL, 0x77C07D2A05C6DFA5L, -0x1C887499B92F5906L,
    -0x4C637125B84A98B7L, -0x6CC12BB7522410D8L, -0x507B95095482F40CL, 0xE5AF208EB666E49L,
    0x5E6622F73534CD6AL, 0x297DAECA42EF5B6EL, -0x79D2510C2CAAC65AL, -0x1978DDB67071E157L,
    -0x67E3ACF6C23F2A8EL, -0x5F64F404079040BL, 0x30B1E96166219F15L, 0x70E7D466BDC4FB83L,
    0x5A66736E35F2A8E9L, -0x3224A62D483E4511L, -0x29382DB82D92766AL, -0x15B1C6153721E45DL,
    0x539C8BB19FA3AFF2L, 0x9F90E4C5FD508D8L, -0x5CB1A6A90450CC7BL, 0x2E2F8E151D3EF375L,
    0x173691E9B83FAEC1L, -0x47A572A940FE9C87L, -0x7C7DC7ED98BF751DL, -0x46F06FE4423FF693L,
    0x7C6AD32933BCEC65L, 0x76BB5E2F2C8AD595L, 0x390F851A6CF46D28L, -0x3C19F9B25E3D258EL,
    -0x3AD5F3EFE305AC77L, -0x2871507B5C043AD0L, 0x3781B9E2288B997EL, 0x73C2F6DEA83D05C4L,
    0x4228E364C5B5ED7L, -0x6285C120F25BC6EFL, -0x71230125DB9798AAL, 0x5E7667A7B7A9B3A1L,
    0x4C4F389FA143791DL, -0x4F743EFDC2583224L, 0x7AB4BE3AE529B1CCL, 0x754E6132DBE74FF9L,
    0x71635442A839DF45L, 0x2F6FB1643FBE52DEL, -0x69E1F5BD30857E89L, -0xC4BA27C27610D16L,
    -0x11C21B30B591C165L, -0x3297B7ABD3CD6A19L, -0x1B311E99B38799D1L, -0x66B8AB74B8B3973CL,
    0x25D73777A5ED8B0BL, 0xC915B1D636B7FCL, 0x21C2BA75D9B0D2DAL, 0x5F6B5DCF608A64A1L,
    -0x230CCCDAA006A8F4L, 0x633B922418CED4EEL, -0x3EC9221F4FFB4CB6L, 0x58CC83B05D4B2F5AL,
    0x5EB424DDA28E42D2L, 0x62DF47369739CD98L, -0x4B1F4BDB7A1B31E9L, 0x16E1F0C1F9A8D1E7L,
    -0x713C6E98F8A9F141L, 0x62BA6E2DF2CC9DB3L, -0x34060B008827C5EAL, 0x78D9D7D07D2BBCC4L,
    -0x10AAB31E1FD3BE0CL, -0x728A7EED813306B3L, -0x564ACCC934C375FBL, 0x38C42C0BF45C4F91L,
    0x640893CDF4488863L, -0x7F13CB43A8A15A98L, 0x39F324F5B48EAA40L, -0x162612E07100AD81L,
    -0x6DDB03FA733A5DECL, -0x4545FF4FB30188BFL, 0x309A9F120FCF52AFL, -0x5AA70C139A9D9DEEL,
    0x424BEC8B7ADABE2FL, 0x41622513A6AEA433L, -0x47725D2ACDB35868L, -0x2D788CC4DBAAD75CL,
    -0x65BB96819297513DL, 0x7B1093BE2F49BB28L, 0x50BBEC632E3D8AADL, 0x6CD90723E1EA8283L,
    -0x7684618BCE4FD40DL, 0x219EFDCB338A7047L, 0x3B0311F0A27C0656L, -0x24E8406E3F246919L,
    -0x732B0294B17A5A4EL, -0x54F8EFAB459BF63L, 0x40D6FE831FA9DFD9L, -0x50CA7214528286E2L,
    -0x1472F1DA59A1C1A8L, -0x44342C20EB1F7A80L, 0xCF751F27ECDAB2BL, 0x2B4DA14F2613D8F4L,
)

/** The parameters of long-distance matching for a window of 2^[windowLog], as ZSTD_ldm_adjustParameters derives them. */
internal class LdmParams(val windowLog: Int) {
    val minMatchLength = LDM_MIN_MATCH_LENGTH
    val hashLog = maxOf(LDM_HASHLOG_MIN, windowLog - LDM_HASH_RLOG)
    val hashRateLog = if (windowLog < hashLog) 0 else windowLog - hashLog
    val bucketSizeLog = minOf(LDM_BUCKET_SIZE_LOG, hashLog)
}

/** Long-distance matches of one block, as zstd's rawSeqStore_t: literals, then a match, each. */
internal class RawSeqStore(capacity: Int) {
    val litLength = IntArray(capacity)
    val matchLength = IntArray(capacity)
    val offset = IntArray(capacity)
    var size = 0
    var pos = 0
    var posInSequence = 0

    fun reset() { size = 0; pos = 0; posInSequence = 0 }

    /** Move forward [nbBytes], ZSTD_ldm_skipRawSeqStoreBytes. */
    fun skipBytes(nbBytes: Int) {
        var currPos = posInSequence + nbBytes
        while (currPos != 0 && pos < size) {
            val length = litLength[pos] + matchLength[pos]
            if (currPos >= length) {
                currPos -= length
                pos++
            } else {
                posInSequence = currPos
                break
            }
        }
        if (currPos == 0 || pos == size) posInSequence = 0
    }

    /** Skip [srcSize] bytes, dropping a match cut below [minMatch], ZSTD_ldm_skipSequences. */
    fun skipSequences(srcSize: Int, minMatch: Int) {
        var remaining = srcSize
        while (remaining > 0 && pos < size) {
            if (remaining <= litLength[pos]) {
                litLength[pos] -= remaining
                return
            }
            remaining -= litLength[pos]
            litLength[pos] = 0
            if (remaining < matchLength[pos]) {
                matchLength[pos] -= remaining
                if (matchLength[pos] < minMatch) {
                    if (pos + 1 < size) litLength[pos + 1] += matchLength[pos]
                    pos++
                }
                return
            }
            remaining -= matchLength[pos]
            matchLength[pos] = 0
            pos++
        }
    }
}

/** zstd's long-distance match finder (zstd_ldm.c): a gear hash picks positions, buckets of 2^bucketSizeLog remember them. */
internal class LongDistanceMatcher(private var data: ByteArray, private val params: LdmParams) {
    private val entryOffset = IntArray(1 shl params.hashLog) // window index, 0 when empty
    private val entryChecksum = IntArray(1 shl params.hashLog)
    private val bucketOffsets = ByteArray(1 shl (params.hashLog - params.bucketSizeLog))
    private val entsPerBucket = 1 shl params.bucketSizeLog
    private val hashMask = (1L shl (params.hashLog - params.bucketSizeLog)) - 1
    private val stopMask: Long
    private var rolling = 0L
    private val splits = IntArray(LDM_BATCH_SIZE)
    private var numSplits = 0
    private var lowLimit = START_INDEX
    private var dictLimit = START_INDEX

    /** The sequences of the block being compressed; a block holds at most one per 64 bytes. */
    val sequences = RawSeqStore(MAX_BLOCK_SIZE / params.minMatchLength + 1)

    init {
        // ZSTD_ldm_gear_init: hashRateLog bits set, as high as the minimum match lets them.
        val maxBitsInMask = minOf(params.minMatchLength, 64)
        val hashRateLog = params.hashRateLog
        stopMask = if (hashRateLog in 1..maxBitsInMask) {
            ((1L shl hashRateLog) - 1) shl (maxBitsInMask - hashRateLog)
        } else {
            (1L shl hashRateLog) - 1
        }
    }

    /** See [ZstdParser.move]. */
    fun move(data: ByteArray, by: Int) {
        this.data = data
        if (by == 0) return
        for (i in entryOffset.indices) entryOffset[i] = maxOf(0, entryOffset[i] - by)
        lowLimit = maxOf(START_INDEX, lowLimit - by)
        dictLimit = maxOf(START_INDEX, dictLimit - by)
    }

    /** ZSTD_ldm_gear_feed: hash up to [size] bytes from [ip], noting cuts until there are LDM_BATCH_SIZE; returns the bytes hashed. */
    private fun gearFeed(ip: Int, size: Int): Int {
        var hash = rolling
        val mask = stopMask
        var n = 0
        while (n < size) {
            hash = (hash shl 1) + GEAR[data[ip + n].toInt() and 0xFF]
            n++
            if (hash and mask == 0L) {
                splits[numSplits++] = n
                if (numSplits == LDM_BATCH_SIZE) break
            }
        }
        rolling = hash
        return n
    }

    /** ZSTD_ldm_insertEntry: the bucket's next slot, round robin. */
    private fun insertEntry(hash: Int, offset: Int, checksum: Int) {
        val slot = bucketOffsets[hash].toInt() and 0xFF
        val at = (hash shl params.bucketSizeLog) + slot
        entryOffset[at] = offset
        entryChecksum[at] = checksum
        bucketOffsets[hash] = ((slot + 1) and (entsPerBucket - 1)).toByte()
    }

    /** ZSTD_ldm_fillHashTable: remember the cuts of the dictionary data[[start] until [end]). */
    fun fillHashTable(start: Int, end: Int) {
        val minMatchLength = params.minMatchLength
        rolling = 0xFFFFFFFFL
        var ip = start
        while (ip < end) {
            numSplits = 0
            val hashed = gearFeed(ip, end - ip)
            for (n in 0 until numSplits) {
                if (ip + splits[n] >= start + minMatchLength) {
                    val split = ip + splits[n] - minMatchLength
                    val xxhash = XxHash64.hash(data, split, minMatchLength)
                    insertEntry((xxhash and hashMask).toInt(), split + START_INDEX, (xxhash ushr 32).toInt())
                }
            }
            ip += hashed
        }
    }

    /** ZSTD_ldm_generateSequences: the long-distance matches of data[[start] until [end]) into [sequences]. */
    fun generateSequences(start: Int, end: Int) {
        val seqs = sequences
        seqs.reset()
        val maxDist = 1L shl params.windowLog
        var leftoverSize = 0
        var chunkStart = start
        while (chunkStart < end && seqs.size < seqs.litLength.size) {
            val chunkEnd = if (end - chunkStart < LDM_MAX_CHUNK) end else chunkStart + LDM_MAX_CHUNK
            // ZSTD_window_enforceMaxDist: forget what the window no longer reaches.
            val blockEndIdx = chunkEnd.toLong() + START_INDEX
            if (blockEndIdx > maxDist) {
                val newLowLimit = (blockEndIdx - maxDist).toInt()
                if (lowLimit < newLowLimit) lowLimit = newLowLimit
                if (dictLimit < lowLimit) dictLimit = lowLimit
            }
            val prevSize = seqs.size
            val newLeftoverSize = generateInternal(chunkStart, chunkEnd)
            if (prevSize < seqs.size) {
                seqs.litLength[prevSize] += leftoverSize
                leftoverSize = newLeftoverSize
            } else {
                leftoverSize += chunkEnd - chunkStart
            }
            chunkStart = chunkEnd
        }
    }

    /** ZSTD_ldm_generateSequences_internal on one chunk; returns the literals after its last match. */
    private fun generateInternal(istart: Int, iend: Int): Int {
        val minMatchLength = params.minMatchLength
        val lowestIndex = dictLimit
        val lowPrefix = dictLimit - START_INDEX
        val ilimit = iend - HASH_READ_SIZE
        var anchor = istart
        var ip = istart
        val seqs = sequences
        if (iend - istart < minMatchLength) return iend - anchor

        // ZSTD_ldm_gear_init, then ZSTD_ldm_gear_reset over the first minMatchLength bytes,
        // which in zstd 1.5.5 does not store its hash back, so the state stays as initialized.
        rolling = 0xFFFFFFFFL
        ip += minMatchLength

        while (ip < ilimit) {
            numSplits = 0
            val hashed = gearFeed(ip, ilimit - ip)
            var n = 0
            while (n < numSplits) {
                val split = ip + splits[n] - minMatchLength
                val xxhash = XxHash64.hash(data, split, minMatchLength)
                val hash = (xxhash and hashMask).toInt()
                val checksum = (xxhash ushr 32).toInt()
                val newOffset = split + START_INDEX
                n++

                // A cut inside the last match is only remembered.
                if (split < anchor) {
                    insertEntry(hash, newOffset, checksum)
                    continue
                }

                var forwardMatchLength = 0
                var backwardMatchLength = 0
                var bestMatchLength = 0
                var bestOffset = 0
                val bucket = hash shl params.bucketSizeLog
                for (cur in bucket until bucket + entsPerBucket) {
                    val curOffset = entryOffset[cur]
                    if (entryChecksum[cur] != checksum || curOffset <= lowestIndex) continue
                    val pMatch = curOffset - START_INDEX
                    val curForward = matchCount(data, split, pMatch, iend)
                    if (curForward < minMatchLength) continue
                    // ZSTD_ldm_countBackwardsMatch, down to the anchor and the prefix.
                    var curBackward = 0
                    while (split - curBackward > anchor && pMatch - curBackward > lowPrefix &&
                        data[split - curBackward - 1] == data[pMatch - curBackward - 1]
                    ) curBackward++
                    val curTotal = curForward + curBackward
                    if (curTotal > bestMatchLength) {
                        bestMatchLength = curTotal
                        forwardMatchLength = curForward
                        backwardMatchLength = curBackward
                        bestOffset = curOffset
                    }
                }

                if (bestOffset == 0) {
                    insertEntry(hash, newOffset, checksum)
                    continue
                }

                val s = seqs.size
                if (s == seqs.litLength.size) return iend - anchor // zstd fails the frame; never reached
                seqs.litLength[s] = split - backwardMatchLength - anchor
                seqs.matchLength[s] = forwardMatchLength + backwardMatchLength
                seqs.offset[s] = newOffset - bestOffset
                seqs.size = s + 1

                insertEntry(hash, newOffset, checksum)
                anchor = split + forwardMatchLength

                // A match past the bytes hashed is a repeating pattern: continue after it
                // (zstd's gear reset here also leaves the state as it was).
                if (anchor > ip + hashed) {
                    ip = anchor - hashed
                    break
                }
            }
            ip += hashed
        }
        return iend - anchor
    }
}

/**
 * ZSTD_ldm_blockCompress below btopt: data[[start] until [end]) as the long-distance matches of
 * [ldm] with [parser]'s sequences between them, into [store]. The optimal parser takes the
 * matches as candidates instead ([OptimalParser.ldm]).
 */
internal fun ldmBlockCompress(ldm: RawSeqStore, parser: ZstdParser, store: SequenceStore, data: ByteArray, start: Int, end: Int, minMatch: Int) {
    var ip = start
    while (ldm.pos < ldm.size && ip < end) {
        // maybeSplitSequence: the next match, cut at the block's end.
        val remaining = end - ip
        val litLength = ldm.litLength[ldm.pos]
        var matchLength = ldm.matchLength[ldm.pos]
        var offset = ldm.offset[ldm.pos]
        if (remaining >= litLength + matchLength) {
            ldm.pos++
        } else {
            if (remaining <= litLength) {
                offset = 0
            } else {
                matchLength = remaining - litLength
                if (matchLength < minMatch) offset = 0
            }
            ldm.skipSequences(remaining, minMatch)
        }
        if (offset == 0) break

        parser.limitTableUpdate(ip)
        parser.fillFastTables(ip)
        parser.parse(store, ip, ip + litLength)
        ip += litLength
        store.addLongMatch(offset, matchLength)
        ip += matchLength
    }
    parser.limitTableUpdate(ip)
    parser.fillFastTables(ip)
    parser.parse(store, ip, end)
}

/** ZSTD_optLdm_t: the optimal parser's view of the block's long-distance matches, read from a copy of their position. */
internal class OptLdm {
    private var seqs: RawSeqStore? = null
    private var pos = 0
    private var posInSequence = 0
    private var startPosInBlock = 0
    private var endPosInBlock = 0
    private var offset = 0

    /** Start a block of [blockSize] bytes on [store] (null: none), as ZSTD_compressBlock_opt_generic does. */
    fun start(store: RawSeqStore?, blockSize: Int) {
        seqs = store
        pos = store?.pos ?: 0
        posInSequence = store?.posInSequence ?: 0
        startPosInBlock = 0; endPosInBlock = 0; offset = 0
        nextMatch(0, blockSize)
    }

    private fun exhausted(): Boolean { val s = seqs; return s == null || s.size == 0 || pos >= s.size }

    /** ZSTD_optLdm_skipRawSeqStoreBytes. */
    private fun skip(nbBytes: Int) {
        val s = seqs ?: return
        var currPos = posInSequence + nbBytes
        while (currPos != 0 && pos < s.size) {
            val length = s.litLength[pos] + s.matchLength[pos]
            if (currPos >= length) {
                currPos -= length
                pos++
            } else {
                posInSequence = currPos
                break
            }
        }
        if (currPos == 0 || pos == s.size) posInSequence = 0
    }

    /** ZSTD_opt_getNextMatchAndUpdateSeqStore. */
    private fun nextMatch(currPosInBlock: Int, blockBytesRemaining: Int) {
        if (exhausted()) {
            startPosInBlock = Int.MAX_VALUE; endPosInBlock = Int.MAX_VALUE
            return
        }
        val s = seqs!!
        val litLength = s.litLength[pos]
        val matchLength = s.matchLength[pos]
        val currBlockEndPos = currPosInBlock + blockBytesRemaining
        val literalsBytesRemaining = if (posInSequence < litLength) litLength - posInSequence else 0
        val matchBytesRemaining = if (literalsBytesRemaining == 0) matchLength - (posInSequence - litLength) else matchLength
        if (literalsBytesRemaining >= blockBytesRemaining) {
            startPosInBlock = Int.MAX_VALUE; endPosInBlock = Int.MAX_VALUE
            skip(blockBytesRemaining)
            return
        }
        startPosInBlock = currPosInBlock + literalsBytesRemaining
        endPosInBlock = startPosInBlock + matchBytesRemaining
        offset = s.offset[pos]
        if (endPosInBlock > currBlockEndPos) {
            endPosInBlock = currBlockEndPos
            skip(currBlockEndPos - currPosInBlock)
        } else {
            skip(literalsBytesRemaining + matchBytesRemaining)
        }
    }

    /**
     * ZSTD_optLdm_processMatchCandidate: add the long-distance match covering [currPosInBlock]
     * to the [count] matches in [lengths] and [values] when it is longer; returns the new count.
     */
    fun process(lengths: IntArray, values: IntArray, count: Int, currPosInBlock: Int, remainingBytes: Int): Int {
        if (exhausted()) return count
        if (currPosInBlock >= endPosInBlock) {
            if (currPosInBlock > endPosInBlock) skip(currPosInBlock - endPosInBlock)
            nextMatch(currPosInBlock, remainingBytes)
        }
        // ZSTD_optLdm_maybeAddMatch
        if (currPosInBlock < startPosInBlock || currPosInBlock >= endPosInBlock) return count
        val candidateMatchLength = endPosInBlock - currPosInBlock
        if (candidateMatchLength < 3) return count
        if (count == 0 || (candidateMatchLength > lengths[count - 1] && count < OPT_NUM)) {
            lengths[count] = candidateMatchLength
            values[count] = offset + 3
            return count + 1
        }
        return count
    }
}
