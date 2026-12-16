package io.github.yuroyami.archivekodec.codec.lz4

import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.readI32Le

/**
 * The LZ4 levels 3 to 12 of `lz4 -3` to `lz4 -12`, which write ordinary LZ4 blocks with more
 * search: levels 3 to 9 parse with a hash chain of 4 to 256 candidates per position and look
 * ahead for a wider match before committing to one (as LZ4HC does), and levels 10 to 12 choose
 * each block's sequences with an optimal parser over the byte cost of each literal and match.
 */
internal object Lz4Hc {
    const val MIN_LEVEL = 3
    const val MAX_LEVEL = 12
    private const val MIN_MATCH = 4
    private const val MF_LIMIT = 12
    private const val LAST_LITERALS = 5
    private const val OPTIMAL_ML = 18 // 15 + MIN_MATCH - 1: the longest match length in the token alone
    private const val OPT_NUM = 4096
    private const val INFINITE = Int.MAX_VALUE / 2

    /** One block, [offset] to [offset] + [length], with matches back to [matcher]'s low limit. */
    fun blockCompress(data: ByteArray, offset: Int, length: Int, level: Int, matcher: Matcher): ByteArray {
        val end = offset + length
        val out = ByteArrayBuilder(maxOf(16, length / 2))
        if (length < MF_LIMIT + 1) {
            lastLiterals(out, data, offset, end)
            return out.toByteArray()
        }
        if (level <= 9) hashChain(data, offset, end, out, matcher) else optimal(data, offset, end, out, matcher, level)
        return out.toByteArray()
    }

    /** A matcher for [level], whose searches reach back to [lowLimit] and at most 64 KiB. */
    fun matcher(data: ByteArray, level: Int, lowLimit: Int): Matcher = Matcher(
        data,
        when (level) {
            10 -> 96
            11 -> 512
            12 -> 16384
            else -> 1 shl (level - 1)
        },
        lowLimit,
    )

    private fun hashChain(data: ByteArray, start: Int, end: Int, out: ByteArrayBuilder, m: Matcher) {
        val mfLimit = end - MF_LIMIT
        val matchLimit = end - LAST_LITERALS
        var anchor = start
        var ip = start
        outer@ while (ip < mfLimit) {
            var ml = m.longest(ip, matchLimit)
            if (ml < MIN_MATCH) {
                ip++
                continue
            }
            var ref = ip - m.distance
            var start0 = ip
            var ref0 = ref
            var ml0 = ml
            // Look for a match that starts inside this one and ends after it.
            search2@ while (true) {
                var ml2 = ml
                var start2 = 0
                var ref2 = 0
                if (ip + ml < mfLimit) {
                    ml2 = m.wider(ip + ml - 2, ip, matchLimit, ml)
                    start2 = m.start
                    ref2 = m.reference
                }
                if (ml2 == ml) {
                    anchor = sequence(out, data, anchor, ip, ip - ref, ml)
                    ip += ml
                    continue@outer
                }
                if (start0 < ip && start2 < ip + ml0) {
                    // The first match was skipped, and the second starts inside it: keep the first.
                    ip = start0
                    ref = ref0
                    ml = ml0
                }
                if (start2 - ip < 3) {
                    // The first match is too short to keep before the second.
                    ml = ml2
                    ip = start2
                    ref = ref2
                    continue@search2
                }
                search3@ while (true) {
                    if (start2 - ip < OPTIMAL_ML) {
                        var newMl = minOf(ml, OPTIMAL_ML)
                        if (ip + newMl > start2 + ml2 - MIN_MATCH) newMl = start2 - ip + ml2 - MIN_MATCH
                        val correction = newMl - (start2 - ip)
                        if (correction > 0) {
                            start2 += correction
                            ref2 += correction
                            ml2 -= correction
                        }
                    }
                    var ml3 = ml2
                    var start3 = 0
                    var ref3 = 0
                    if (start2 + ml2 < mfLimit) {
                        ml3 = m.wider(start2 + ml2 - 3, start2, matchLimit, ml2)
                        start3 = m.start
                        ref3 = m.reference
                    }
                    if (ml3 == ml2) {
                        // No third match: write the first, cut to end where the second starts, then the second.
                        if (start2 < ip + ml) ml = start2 - ip
                        anchor = sequence(out, data, anchor, ip, ip - ref, ml)
                        ip = start2
                        anchor = sequence(out, data, anchor, ip, ip - ref2, ml2)
                        ip += ml2
                        continue@outer
                    }
                    if (start3 < ip + ml + 3) {
                        // Too little room for the second match between the first and the third.
                        if (start3 >= ip + ml) {
                            if (start2 < ip + ml) {
                                val correction = ip + ml - start2
                                start2 += correction
                                ref2 += correction
                                ml2 -= correction
                                if (ml2 < MIN_MATCH) {
                                    start2 = start3
                                    ref2 = ref3
                                    ml2 = ml3
                                }
                            }
                            anchor = sequence(out, data, anchor, ip, ip - ref, ml)
                            ip = start3
                            ref = ref3
                            ml = ml3
                            start0 = start2
                            ref0 = ref2
                            ml0 = ml2
                            continue@search2
                        }
                        start2 = start3
                        ref2 = ref3
                        ml2 = ml3
                        continue@search3
                    }
                    // Three ascending matches: write the first, cut short where the second starts.
                    if (start2 < ip + ml) {
                        if (start2 - ip < OPTIMAL_ML) {
                            if (ml > OPTIMAL_ML) ml = OPTIMAL_ML
                            if (ip + ml > start2 + ml2 - MIN_MATCH) ml = start2 - ip + ml2 - MIN_MATCH
                            val correction = ml - (start2 - ip)
                            if (correction > 0) {
                                start2 += correction
                                ref2 += correction
                                ml2 -= correction
                            }
                        } else {
                            ml = start2 - ip
                        }
                    }
                    anchor = sequence(out, data, anchor, ip, ip - ref, ml)
                    ip = start2
                    ref = ref2
                    ml = ml2
                    start2 = start3
                    ref2 = ref3
                    ml2 = ml3
                    continue@search3
                }
            }
        }
        lastLiterals(out, data, anchor, end)
    }

    /**
     * The optimal parse, a window of up to 4096 positions at a time: the cheapest way, in output
     * bytes, to reach each position by a literal or by any length of the longest match found at
     * an earlier position. A match of [sufficient] bytes or more is taken as soon as it is found.
     */
    private fun optimal(data: ByteArray, start: Int, end: Int, out: ByteArrayBuilder, m: Matcher, level: Int) {
        val sufficient = when (level) {
            10 -> 64
            11 -> 128
            else -> OPT_NUM
        }
        val mfLimit = end - MF_LIMIT
        val matchLimit = end - LAST_LITERALS
        val size = OPT_NUM + sufficient + 1
        val price = IntArray(size)
        val literals = IntArray(size) // the length of the literal run ending at each position
        val length = IntArray(size) // the length of the match ending at each position, or 0 after a literal
        val distance = IntArray(size)
        val pathPositions = IntArray(size)
        var anchor = start
        var ip = start
        while (ip < mfLimit) {
            val firstLength = m.longest(ip, matchLimit)
            if (firstLength < MIN_MATCH) {
                ip++
                continue
            }
            if (firstLength >= sufficient) {
                anchor = sequence(out, data, anchor, ip, m.distance, firstLength)
                ip += firstLength
                continue
            }
            price[0] = 0
            literals[0] = ip - anchor
            length[0] = 0
            var last = 0 // the furthest position with a price
            var reach = 0 // the furthest position a match reaches
            var k = 0
            var endAt: Int
            var matchLength = firstLength
            var matchDistance = m.distance
            while (true) {
                if (k > 0) {
                    matchLength = 0
                    if (ip + k < mfLimit) {
                        matchLength = m.longest(ip + k, matchLimit)
                        matchDistance = m.distance
                        if (matchLength >= sufficient) {
                            endAt = k // end the window here; the next one starts with this match
                            break
                        }
                    }
                }
                if (matchLength >= MIN_MATCH) {
                    val target = k + matchLength
                    while (last < target) price[++last] = INFINITE
                    val base = price[k]
                    for (ml in MIN_MATCH..matchLength) {
                        val cost = base + matchPrice(ml)
                        if (cost < price[k + ml]) {
                            price[k + ml] = cost
                            literals[k + ml] = 0
                            length[k + ml] = ml
                            distance[k + ml] = matchDistance
                        }
                    }
                    if (target > reach) reach = target
                }
                if (k + 1 > last) price[++last] = INFINITE
                val run = literals[k]
                val cost = price[k] + literalPrice(run + 1) - literalPrice(run)
                if (cost < price[k + 1]) {
                    price[k + 1] = cost
                    literals[k + 1] = run + 1
                    length[k + 1] = 0
                }
                k++
                if (k >= reach || k >= OPT_NUM) {
                    endAt = k
                    break
                }
            }
            // Walk back from the end to the start of the window, then write the matches in order.
            var count = 0
            var position = endAt
            while (position > 0) {
                if (length[position] > 0) {
                    pathPositions[count++] = position
                    position -= length[position]
                } else {
                    position--
                }
            }
            while (count > 0) {
                val matchEnd = pathPositions[--count]
                val ml = length[matchEnd]
                anchor = sequence(out, data, anchor, ip + matchEnd - ml, distance[matchEnd], ml)
            }
            ip += endAt
        }
        lastLiterals(out, data, anchor, end)
    }

    private fun literalPrice(run: Int): Int = if (run < 15) run else run + 1 + (run - 15) / 255

    private fun matchPrice(ml: Int): Int = if (ml - MIN_MATCH < 15) 3 else 4 + (ml - MIN_MATCH - 15) / 255

    /** Write the literals from [anchor] and a match at [position]; return the new anchor. */
    private fun sequence(out: ByteArrayBuilder, data: ByteArray, anchor: Int, position: Int, distance: Int, ml: Int): Int {
        check(ml >= MIN_MATCH && position >= anchor && distance in 1..0xFFFF) { "lz4hc: invalid sequence" }
        val literalLength = position - anchor
        val extra = ml - MIN_MATCH
        out.append((((if (literalLength >= 15) 15 else literalLength) shl 4) or (if (extra >= 15) 15 else extra)).toByte())
        length(out, literalLength)
        out.append(data, anchor, literalLength)
        out.append(distance.toByte())
        out.append((distance ushr 8).toByte())
        length(out, extra)
        return position + ml
    }

    private fun lastLiterals(out: ByteArrayBuilder, data: ByteArray, anchor: Int, end: Int) {
        val literalLength = end - anchor
        out.append(((if (literalLength >= 15) 15 else literalLength) shl 4).toByte())
        length(out, literalLength)
        out.append(data, anchor, literalLength)
    }

    private fun length(out: ByteArrayBuilder, value: Int) {
        if (value < 15) return
        var rest = value - 15
        while (rest >= 255) {
            out.append(255.toByte())
            rest -= 255
        }
        out.append(rest.toByte())
    }

    /**
     * A hash chain over the 4-byte prefixes of [data]: the latest position of each hash, and for
     * each position the distance to the one before it with the same hash, within 64 KiB.
     */
    internal class Matcher(private val data: ByteArray, private val attempts: Int, private val lowLimit: Int) {
        private val head = IntArray(1 shl HASH_LOG) { -1 }
        private val chain = IntArray(WINDOW)
        private var next = lowLimit

        /** The distance of the last [longest] match. */
        var distance: Int = 0
            private set

        /** The start and reference of the last [wider] match. */
        var start: Int = 0
            private set
        var reference: Int = 0
            private set

        private fun insertUpTo(target: Int) {
            while (next < target) {
                val hash = hash(readI32Le(data, next))
                val previous = head[hash]
                val gap = if (previous < 0) 0 else next - previous
                chain[next and MASK] = if (gap > MAX_DISTANCE) 0 else gap
                head[hash] = next
                next++
            }
        }

        /** The longest match at [ip] that ends by [matchLimit], or 0; its distance goes to [distance]. */
        fun longest(ip: Int, matchLimit: Int): Int {
            insertUpTo(ip)
            val low = maxOf(lowLimit, ip - MAX_DISTANCE)
            val maximum = matchLimit - ip
            val word = readI32Le(data, ip)
            var best = MIN_MATCH - 1
            var candidate = head[hash(word)]
            var left = attempts
            while (candidate >= low && left-- > 0) {
                if (candidate < ip && data[candidate + best] == data[ip + best] && readI32Le(data, candidate) == word) {
                    val found = matchLength(candidate, ip, maximum)
                    if (found > best) {
                        best = found
                        distance = ip - candidate
                        if (found == maximum) break
                    }
                }
                val gap = chain[candidate and MASK]
                if (gap == 0) break
                candidate -= gap
            }
            return if (best >= MIN_MATCH) best else 0
        }

        /**
         * The longest match that covers [ip], extended back no further than [lowIp], if it is
         * longer than [longest]; else [longest]. Its start and reference go to [start] and [reference].
         */
        fun wider(ip: Int, lowIp: Int, matchLimit: Int, longest: Int): Int {
            insertUpTo(ip)
            val low = maxOf(lowLimit, ip - MAX_DISTANCE)
            val maximum = matchLimit - ip
            val word = readI32Le(data, ip)
            var best = longest
            var candidate = head[hash(word)]
            var left = attempts
            while (candidate >= low && left-- > 0) {
                if (candidate < ip && readI32Le(data, candidate) == word) {
                    val forward = matchLength(candidate, ip, maximum)
                    var back = 0
                    while (ip - back > lowIp && candidate - back > lowLimit && data[ip - back - 1] == data[candidate - back - 1]) back++
                    if (forward + back > best) {
                        best = forward + back
                        start = ip - back
                        reference = candidate - back
                    }
                }
                val gap = chain[candidate and MASK]
                if (gap == 0) break
                candidate -= gap
            }
            return best
        }

        /** The first four bytes match; the match ends within [maximum] bytes of [second]. */
        private fun matchLength(first: Int, second: Int, maximum: Int): Int {
            var length = MIN_MATCH
            while (length <= maximum - 4) {
                val different = readI32Le(data, first + length) xor readI32Le(data, second + length)
                if (different != 0) return length + (different.countTrailingZeroBits() ushr 3)
                length += 4
            }
            while (length < maximum && data[first + length] == data[second + length]) length++
            return length
        }

        private fun hash(word: Int): Int = (word * -1640531535) ushr (32 - HASH_LOG)

        private companion object {
            const val HASH_LOG = 15
            const val WINDOW = 1 shl 16
            const val MASK = WINDOW - 1
            const val MAX_DISTANCE = 0xFFFF
        }
    }
}
