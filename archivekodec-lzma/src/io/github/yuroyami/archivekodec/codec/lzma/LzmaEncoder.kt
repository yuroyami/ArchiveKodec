package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.util.commonLength
import io.github.yuroyami.archivekodec.codec.ringSize
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

internal const val MATCH_MAX_LENGTH = 273

/**
 * How an encoder searches: the dictionary, the match finder (a binary tree or a hash chain),
 * its nice length and depth, and the parser (optimal, or the fast greedy one with one step of
 * lazy matching). [of] gives xz's presets 0 to 9.
 */
internal class LzmaPreset(
    val dictionarySize: Int,
    val optimal: Boolean,
    val binaryTree: Boolean,
    val niceLength: Int,
    val depth: Int,
) {
    companion object {
        private val DICTIONARIES = intArrayOf(18, 20, 21, 22, 22, 23, 23, 24, 25, 26)
        private val FAST_DEPTHS = intArrayOf(4, 8, 24, 48)

        /** xz's preset [level] (0 to 9), and its `--extreme` variant. */
        fun of(level: Int, extreme: Boolean = false): LzmaPreset {
            require(level in 0..9) { "LZMA level $level is outside 0..9" }
            val dictionary = 1 shl DICTIONARIES[level]
            if (extreme) {
                val nice = if (level == 3 || level == 5) 192 else 273
                return LzmaPreset(dictionary, optimal = true, binaryTree = true, niceLength = nice,
                    depth = if (level == 3 || level == 5) 16 + nice / 2 else 512)
            }
            if (level <= 3) {
                return LzmaPreset(dictionary, optimal = false, binaryTree = false,
                    niceLength = if (level <= 1) 128 else 273, depth = FAST_DEPTHS[level])
            }
            val nice = when (level) {
                4 -> 16
                5 -> 32
                else -> 64
            }
            return LzmaPreset(dictionary, optimal = true, binaryTree = true, niceLength = nice, depth = 16 + nice / 2)
        }

        private val LZIP_DICTIONARIES = intArrayOf(1 shl 16, 1 shl 20, 3 shl 19, 1 shl 21, 3 shl 20, 1 shl 22, 1 shl 23, 1 shl 24, 3 shl 23, 1 shl 25)
        private val LZIP_NICE = intArrayOf(16, 5, 6, 8, 12, 20, 36, 68, 132, 273)

        /**
         * lzip's [level] (0 to 9): from 1 up, the binary tree and the optimal parser with lzip's
         * dictionaries (1 MiB to 32 MiB) and match lengths (5 to 273); 0 is xz's fast preset 0.
         */
        fun lzip(level: Int): LzmaPreset {
            require(level in 0..9) { "lzip level $level is outside 0..9" }
            if (level == 0) return of(0)
            val nice = LZIP_NICE[level]
            return LzmaPreset(LZIP_DICTIONARIES[level], optimal = true, binaryTree = true, niceLength = nice, depth = 16 + nice / 2)
        }

        /** The writers' default without options: xz's own default, preset 6. */
        val DEFAULT: LzmaPreset = of(6)

        /**
         * The streaming sessions' default without options: preset 3, the fast parser over a 4 MiB
         * hash chain at 4 bytes per byte of window, so a session stays near 20 MiB. Preset 6's
         * binary tree would hold about 80 MiB; pass `LzmaOptions()` for it.
         */
        val STREAMING: LzmaPreset = of(3)
    }
}

/**
 * LZMA encoder over an input array. Its [LzmaPreset] chooses the match finder and the parser:
 * the optimal parser prices each choice from the model's probabilities (literal, short rep, the
 * four repeated distances, every match length, and the two-step choices that end in rep 0)
 * over up to 4096 positions and takes the cheapest path; the fast parser takes a repeated
 * distance or the longest match, with one step of lazy matching. Every stream is standard
 * LZMA. The dictionary is the input before the current position, limited to [dictionarySize].
 */
internal class LzmaEncoder(
    private var data: ByteArray,
    private val properties: LzmaProperties,
    private val dictionarySize: Int,
    /** How many bytes of [data] hold input; a streaming encoder [append]s the rest. */
    private var valid: Int = data.size,
    reach: Int = minOf(data.size, dictionarySize),
    private val preset: LzmaPreset = LzmaPreset.DEFAULT,
) {
    val model = LzmaModel(properties)
    private val ringSize = ringSize(maxOf(reach, 16))
    private val finder: LzmaMatchFinder = if (preset.binaryTree) {
        BinaryTreeFinder(data, dictionarySize, ringSize, preset.niceLength, preset.depth)
    } else {
        HashChainFinder(data, dictionarySize, ringSize, preset.niceLength, preset.depth)
    }
    private val pbMask = (1 shl properties.pb) - 1

    /** Input positions in [data] are this much behind the stream's: what [slide] dropped. */
    val ring: Int get() = ringSize

    /** The buffer of input: the bytes before [size]. */
    val input: ByteArray get() = data

    /** Bytes of [data] that hold input. */
    val size: Int get() = valid

    /** Append input after [size]; the caller [slide]s first when it would not fit. */
    fun append(bytes: ByteArray, offset: Int, length: Int) {
        bytes.copyInto(data, valid, offset, offset + length)
        valid += length
    }

    /**
     * Drop the first [ring] bytes of the buffer: positions move back by the ring's size, so the
     * finder's slots, and the position bits the model reads, stay as they were. Links into the
     * dropped bytes end.
     */
    fun slide() {
        data.copyInto(data, 0, ringSize, valid)
        valid -= ringSize
        finder.slide(ringSize)
        if (cachedAt >= 0) cachedAt -= ringSize
    }

    /**
     * Forget the parse decided ahead of the current position, after [model] was reset: its
     * repeated distances no longer hold. The positions the finder already passed are written
     * as literals.
     */
    fun discardPath() {
        optimumCurrent = 0
        optimumEnd = 0
        longestFound = false
        cachedAt = -1
    }

    /**
     * Encode data[[start] until [end]) with [rc]. Stops early, at a symbol boundary, once the
     * encoded size would pass [maxPacked]; returns the position reached. A later call goes on
     * from there with the same model.
     */
    fun encode(rc: RangeEncoder, start: Int, end: Int, maxPacked: Long = Long.MAX_VALUE): Int {
        prices?.refresh()
        var p = start
        while (finder.next < p) finder.skip(valid)
        while (p < end && rc.pendingSize < maxPacked) {
            val posState = p and pbMask
            if (optimumCurrent == optimumEnd && finder.next > p + (if (longestFound || cachedAt == p) 1 else 0)) {
                // The finder passed this position for a parse that was discarded.
                encodeLiteral(rc, p, posState)
                p++
                continue
            }
            val length = if (preset.optimal) optimum(p, end) else fast(p, end)
            when {
                back < 0 -> encodeLiteral(rc, p, posState)
                back < REPS -> if (back == 0 && length == 1) encodeShortRep(rc, posState) else encodeRep(rc, back, length, posState)
                else -> encodeMatch(rc, back - REPS, length, posState)
            }
            p += length
            if (!preset.optimal) while (finder.next < p) finder.skip(valid)
        }
        return p
    }

    // ── The fast parser ──────────────────────────────────────────────────────────────────────

    private var cachedAt = -1
    private var cachedCount = 0
    private val cachedLengths = IntArray(MATCH_MAX_LENGTH + 1)
    private val cachedDistances = IntArray(MATCH_MAX_LENGTH + 1)
    private val fastLengths = IntArray(MATCH_MAX_LENGTH + 1)
    private val fastDistances = IntArray(MATCH_MAX_LENGTH + 1)

    /** The matches at [p] into [lengths] and [distances], clamped to [limit]; their count. */
    private fun matchesAt(p: Int, limit: Int, lengths: IntArray, distances: IntArray): Int {
        var count: Int
        if (cachedAt == p) {
            count = cachedCount
            cachedLengths.copyInto(lengths, 0, 0, count)
            cachedDistances.copyInto(distances, 0, 0, count)
            cachedAt = -1
        } else {
            count = finder.find(valid)
            finder.lengths.copyInto(lengths, 0, 0, count)
            finder.distances.copyInto(distances, 0, 0, count)
        }
        var kept = 0
        while (kept < count) {
            if (lengths[kept] >= limit) {
                lengths[kept++] = limit
                break
            }
            kept++
        }
        count = kept
        while (count > 0 && lengths[count - 1] < MATCH_MIN_LENGTH) count--
        return count
    }

    /** Whether [small] is so much shorter a distance than [big] that it is worth a byte less of match. */
    private fun changePair(small: Int, big: Int): Boolean = (big ushr 7) > small

    /** xz's fast mode: a rep or the longest match, with a look one position ahead. */
    private fun fast(p: Int, end: Int): Int {
        val limit = minOf(MATCH_MAX_LENGTH, end - p)
        var count = matchesAt(p, limit, fastLengths, fastDistances)
        back = -1
        if (limit < 2) return 1
        val nice = preset.niceLength
        var repLength = 0
        var repIndex = 0
        for (i in 0 until REPS) {
            val distance = rep(i)
            if (distance >= p) continue
            val length = matchLength(p - distance - 1, p, limit)
            if (length >= nice) {
                back = i
                return length
            }
            if (length > repLength) { repLength = length; repIndex = i }
        }
        var mainLength = if (count > 0) fastLengths[count - 1] else 0
        var mainDistance = if (count > 0) fastDistances[count - 1] else 0
        if (mainLength >= nice) {
            back = mainDistance + REPS
            return mainLength
        }
        if (mainLength >= 2) {
            while (count > 1 && mainLength == fastLengths[count - 2] + 1 && changePair(fastDistances[count - 2], mainDistance)) {
                count--
                mainLength = fastLengths[count - 1]
                mainDistance = fastDistances[count - 1]
            }
            if (mainLength == 2 && mainDistance >= 0x80) mainLength = 1
        }
        if (repLength >= 2 && (repLength + 1 >= mainLength || (repLength + 2 >= mainLength && mainDistance > (1 shl 9)) ||
                (repLength + 3 >= mainLength && mainDistance > (1 shl 15)))
        ) {
            back = repIndex
            return repLength
        }
        if (mainLength < 2 || limit <= 2) return shortRepOrLiteral(p)
        // Look one position ahead: a longer or nearer match there makes this one a literal.
        val nextCount = matchesAt(p + 1, limit - 1, cachedLengths, cachedDistances)
        cachedAt = p + 1
        cachedCount = nextCount
        if (nextCount > 0) {
            val nextLength = cachedLengths[nextCount - 1]
            val nextDistance = cachedDistances[nextCount - 1]
            if ((nextLength >= mainLength && nextDistance < mainDistance) ||
                (nextLength == mainLength + 1 && !changePair(mainDistance, nextDistance)) ||
                nextLength > mainLength + 1 ||
                (nextLength + 1 >= mainLength && mainLength >= 3 && changePair(nextDistance, mainDistance))
            ) {
                return shortRepOrLiteral(p)
            }
        }
        val least = maxOf(2, mainLength - 1)
        for (i in 0 until REPS) {
            val distance = rep(i)
            if (distance >= p + 1) continue
            if (matchLength(p - distance, p + 1, minOf(least, limit - 1)) >= least) return shortRepOrLiteral(p)
        }
        cachedAt = -1
        back = mainDistance + REPS
        return mainLength
    }

    private fun shortRepOrLiteral(p: Int): Int {
        back = if (p > model.rep0 && data[p] == data[p - model.rep0 - 1] && model.state >= 7) 0 else -1
        return 1
    }

    // ── The optimal parser ───────────────────────────────────────────────────────────────────

    /** The decided symbol: -1 for a literal, 0 to 3 for a repeated distance, else the distance + 4. */
    private var back = -1
    /** The parser's table size; the fast parser of the low levels needs neither the table nor the prices. */
    private val opts = if (preset.optimal) OPTS else 0
    private val prices = if (preset.optimal) LzmaPrices(model, properties) else null
    private val optPrice = IntArray(opts)
    private val optState = IntArray(opts)
    private val optPrev1IsChar = BooleanArray(opts)
    private val optPrev2 = BooleanArray(opts)
    private val optPosPrev2 = IntArray(opts)
    private val optBackPrev2 = IntArray(opts)
    private val optPosPrev = IntArray(opts)
    private val optBackPrev = IntArray(opts)
    private val optBacks = IntArray(opts * REPS)
    private var optimumCurrent = 0
    private var optimumEnd = 0
    private var longestFound = false
    private val matchLengths = IntArray(MATCH_MAX_LENGTH + 1)
    private val matchDistances = IntArray(MATCH_MAX_LENGTH + 1)
    private var pairs = 0
    private val repLengths = IntArray(REPS)
    private val reps = IntArray(REPS)

    /** The matches at the finder's position, clamped to [available] bytes; the longest, or 0. */
    private fun readMatches(available: Int): Int {
        val count = finder.find(valid)
        pairs = 0
        for (i in 0 until count) {
            matchLengths[pairs] = minOf(finder.lengths[i], available)
            matchDistances[pairs] = finder.distances[i]
            pairs++
            if (finder.lengths[i] >= available) break
        }
        return if (pairs == 0) 0 else matchLengths[pairs - 1]
    }

    private fun clampMatches(available: Int): Int {
        var kept = 0
        while (kept < pairs) {
            if (matchLengths[kept] >= available) {
                matchLengths[kept++] = available
                break
            }
            kept++
        }
        pairs = kept
        return if (pairs == 0) 0 else matchLengths[pairs - 1]
    }

    private fun optimum(position: Int, end: Int): Int {
        val prices = prices!!
        if (optimumEnd != optimumCurrent) {
            val length = optPosPrev[optimumCurrent] - optimumCurrent
            back = optBackPrev[optimumCurrent]
            optimumCurrent = optPosPrev[optimumCurrent]
            return length
        }
        optimumCurrent = 0
        optimumEnd = 0
        val available = minOf(end - position, MATCH_MAX_LENGTH)
        val mainLength = if (longestFound) {
            longestFound = false
            clampMatches(available)
        } else {
            readMatches(available)
        }
        if (available < 2) {
            back = -1
            return 1
        }
        val nice = preset.niceLength
        var repMax = 0
        for (i in 0 until REPS) {
            reps[i] = rep(i)
            repLengths[i] = if (reps[i] >= position) 0 else matchLength(position - reps[i] - 1, position, available)
            if (repLengths[i] > repLengths[repMax]) repMax = i
        }
        if (repLengths[repMax] >= nice) {
            back = repMax
            skip(repLengths[repMax] - 1)
            return repLengths[repMax]
        }
        if (mainLength >= nice) {
            back = matchDistances[pairs - 1] + REPS
            skip(mainLength - 1)
            return mainLength
        }
        val current = data[position].toInt() and 0xFF
        val matchByte = if (reps[0] < position) data[position - reps[0] - 1].toInt() and 0xFF else current.inv() and 0xFF
        if (mainLength < 2 && current != matchByte && repLengths[repMax] < 2) {
            back = -1
            return 1
        }
        val state = model.state
        optState[0] = state
        val posState = position and pbMask
        optPrice[1] = prices.isMatch(state, posState, 0) + prices.literal(position, previousByte(position), state >= 7, matchByte, current)
        makeAsChar(1)
        val matchPrice = prices.isMatch(state, posState, 1)
        val repMatchPrice = matchPrice + prices.isRep(state, 1)
        if (matchByte == current) {
            val shortRepPrice = repMatchPrice + prices.shortRep(state, posState)
            if (shortRepPrice <= optPrice[1]) {
                optPrice[1] = shortRepPrice
                makeAsShortRep(1)
            }
        }
        var lenEnd = maxOf(mainLength, repLengths[repMax])
        if (lenEnd < 2) {
            back = optBackPrev[1]
            return 1
        }
        optPosPrev[1] = 0
        for (i in 0 until REPS) optBacks[i] = reps[i]
        for (len in 2..lenEnd) optPrice[len] = INFINITY
        for (i in 0 until REPS) {
            var repLength = repLengths[i]
            if (repLength < 2) continue
            val price = repMatchPrice + prices.pureRep(i, state, posState)
            while (repLength >= 2) {
                val total = price + prices.repLength(repLength - 2, posState)
                if (total < optPrice[repLength]) {
                    optPrice[repLength] = total
                    optPosPrev[repLength] = 0
                    optBackPrev[repLength] = i
                    optPrev1IsChar[repLength] = false
                }
                repLength--
            }
        }
        val normalMatchPrice = matchPrice + prices.isRep(state, 0)
        var len = if (repLengths[0] >= 2) repLengths[0] + 1 else 2
        if (len <= mainLength) {
            var offs = 0
            while (len > matchLengths[offs]) offs++
            while (true) {
                val distance = matchDistances[offs]
                val total = normalMatchPrice + prices.matchLength(len - 2, posState) + prices.distance(distance, len)
                if (total < optPrice[len]) {
                    optPrice[len] = total
                    optPosPrev[len] = 0
                    optBackPrev[len] = distance + REPS
                    optPrev1IsChar[len] = false
                }
                if (len == matchLengths[offs]) {
                    offs++
                    if (offs == pairs) break
                }
                len++
            }
        }
        var cur = 0
        while (true) {
            cur++
            if (cur == lenEnd) return backward(cur)
            val at = position + cur
            val availableHere = minOf(end - at, MATCH_MAX_LENGTH)
            var newLength = readMatches(maxOf(availableHere, 0))
            if (newLength >= nice) {
                longestFound = true
                return backward(cur)
            }
            var posPrev = optPosPrev[cur]
            var curState: Int
            if (optPrev1IsChar[cur]) {
                posPrev--
                curState = if (optPrev2[cur]) {
                    val s = optState[optPosPrev2[cur]]
                    if (optBackPrev2[cur] < REPS) stateAfterRep(s) else stateAfterMatch(s)
                } else {
                    optState[posPrev]
                }
                curState = stateAfterLiteral(curState)
            } else {
                curState = optState[posPrev]
            }
            if (posPrev == cur - 1) {
                curState = if (optBackPrev[cur] == 0) stateAfterShortRep(curState) else stateAfterLiteral(curState)
            } else {
                val pos: Int
                if (optPrev1IsChar[cur] && optPrev2[cur]) {
                    posPrev = optPosPrev2[cur]
                    pos = optBackPrev2[cur]
                    curState = stateAfterRep(curState)
                } else {
                    pos = optBackPrev[cur]
                    curState = if (pos < REPS) stateAfterRep(curState) else stateAfterMatch(curState)
                }
                val from = posPrev * REPS
                if (pos < REPS) {
                    reps[0] = optBacks[from + pos]
                    var i = 1
                    while (i <= pos) { reps[i] = optBacks[from + i - 1]; i++ }
                    while (i < REPS) { reps[i] = optBacks[from + i]; i++ }
                } else {
                    reps[0] = pos - REPS
                    for (i in 1 until REPS) reps[i] = optBacks[from + i - 1]
                }
            }
            optState[cur] = curState
            for (i in 0 until REPS) optBacks[cur * REPS + i] = reps[i]
            val curPrice = optPrice[cur]
            var nextIsChar = false
            val curByte = data[at].toInt() and 0xFF
            val curMatchByte = if (reps[0] < at) data[at - reps[0] - 1].toInt() and 0xFF else curByte.inv() and 0xFF
            val curPosState = at and pbMask
            val curAnd1Price = curPrice + prices.isMatch(curState, curPosState, 0) +
                prices.literal(at, previousByte(at), curState >= 7, curMatchByte, curByte)
            if (curAnd1Price < optPrice[cur + 1]) {
                optPrice[cur + 1] = curAnd1Price
                optPosPrev[cur + 1] = cur
                makeAsChar(cur + 1)
                nextIsChar = true
            }
            val curMatchPrice = curPrice + prices.isMatch(curState, curPosState, 1)
            val curRepMatchPrice = curMatchPrice + prices.isRep(curState, 1)
            if (curMatchByte == curByte && !(optPosPrev[cur + 1] < cur && optBackPrev[cur + 1] == 0)) {
                val shortRepPrice = curRepMatchPrice + prices.shortRep(curState, curPosState)
                if (shortRepPrice <= optPrice[cur + 1]) {
                    optPrice[cur + 1] = shortRepPrice
                    optPosPrev[cur + 1] = cur
                    makeAsShortRep(cur + 1)
                    nextIsChar = true
                }
            }
            val availableFull = minOf(OPTS - 1 - cur, end - at)
            if (availableFull < 2) continue
            val availableNice = minOf(availableFull, nice)
            if (!nextIsChar && curMatchByte != curByte && reps[0] < at) {
                // A literal, then rep 0.
                val limit = minOf(availableFull - 1, nice)
                val length2 = matchLength(at + 1 - reps[0] - 1, at + 1, limit)
                if (length2 >= 2) {
                    val state2 = stateAfterLiteral(curState)
                    val posStateNext = (at + 1) and pbMask
                    val nextRepMatchPrice = curAnd1Price + prices.isMatch(state2, posStateNext, 1) + prices.isRep(state2, 1)
                    val offset = cur + 1 + length2
                    while (lenEnd < offset) optPrice[++lenEnd] = INFINITY
                    val total = nextRepMatchPrice + prices.pureRep(0, state2, posStateNext) + prices.repLength(length2 - 2, posStateNext)
                    if (total < optPrice[offset]) {
                        optPrice[offset] = total
                        optPosPrev[offset] = cur + 1
                        optBackPrev[offset] = 0
                        optPrev1IsChar[offset] = true
                        optPrev2[offset] = false
                    }
                }
            }
            var startLength = 2
            for (repIndex in 0 until REPS) {
                if (reps[repIndex] >= at) continue
                val source = at - reps[repIndex] - 1
                var lengthTest = matchLength(source, at, availableNice)
                if (lengthTest < 2) continue
                val lengthTemp = lengthTest
                val pureRepPrice = curRepMatchPrice + prices.pureRep(repIndex, curState, curPosState)
                while (lengthTest >= 2) {
                    while (lenEnd < cur + lengthTest) optPrice[++lenEnd] = INFINITY
                    val total = pureRepPrice + prices.repLength(lengthTest - 2, curPosState)
                    if (total < optPrice[cur + lengthTest]) {
                        optPrice[cur + lengthTest] = total
                        optPosPrev[cur + lengthTest] = cur
                        optBackPrev[cur + lengthTest] = repIndex
                        optPrev1IsChar[cur + lengthTest] = false
                    }
                    lengthTest--
                }
                lengthTest = lengthTemp
                if (repIndex == 0) startLength = lengthTest + 1
                // The rep, a literal, then rep 0.
                val limit = minOf(availableFull, lengthTest + 1 + nice)
                var length2 = lengthTest + 1
                while (length2 < limit && data[at + length2] == data[source + length2]) length2++
                length2 -= lengthTest + 1
                if (length2 >= 2) {
                    var state2 = stateAfterRep(curState)
                    var posStateNext = (at + lengthTest) and pbMask
                    val charPrice = pureRepPrice + prices.repLength(lengthTest - 2, curPosState) +
                        prices.isMatch(state2, posStateNext, 0) +
                        prices.literal(at + lengthTest, data[at + lengthTest - 1].toInt() and 0xFF, true,
                            data[source + lengthTest].toInt() and 0xFF, data[at + lengthTest].toInt() and 0xFF)
                    state2 = stateAfterLiteral(state2)
                    posStateNext = (at + lengthTest + 1) and pbMask
                    val nextRepMatchPrice = charPrice + prices.isMatch(state2, posStateNext, 1) + prices.isRep(state2, 1)
                    val offset = cur + lengthTest + 1 + length2
                    while (lenEnd < offset) optPrice[++lenEnd] = INFINITY
                    val total = nextRepMatchPrice + prices.pureRep(0, state2, posStateNext) + prices.repLength(length2 - 2, posStateNext)
                    if (total < optPrice[offset]) {
                        optPrice[offset] = total
                        optPosPrev[offset] = cur + lengthTest + 1
                        optBackPrev[offset] = 0
                        optPrev1IsChar[offset] = true
                        optPrev2[offset] = true
                        optPosPrev2[offset] = cur
                        optBackPrev2[offset] = repIndex
                    }
                }
            }
            if (newLength > availableNice) {
                newLength = availableNice
                var kept = 0
                while (newLength > matchLengths[kept]) kept++
                matchLengths[kept] = newLength
                pairs = kept + 1
            }
            if (newLength >= startLength) {
                val normalPrice = curMatchPrice + prices.isRep(curState, 0)
                while (lenEnd < cur + newLength) optPrice[++lenEnd] = INFINITY
                var offs = 0
                while (startLength > matchLengths[offs]) offs++
                var curBack = matchDistances[offs]
                var lengthTest = startLength
                while (true) {
                    val total = normalPrice + prices.matchLength(lengthTest - 2, curPosState) + prices.distance(curBack, lengthTest)
                    if (total < optPrice[cur + lengthTest]) {
                        optPrice[cur + lengthTest] = total
                        optPosPrev[cur + lengthTest] = cur
                        optBackPrev[cur + lengthTest] = curBack + REPS
                        optPrev1IsChar[cur + lengthTest] = false
                    }
                    if (lengthTest == matchLengths[offs]) {
                        // The match, a literal, then rep 0.
                        val source = at - curBack - 1
                        val limit = minOf(availableFull, lengthTest + 1 + nice)
                        var length2 = lengthTest + 1
                        while (length2 < limit && data[at + length2] == data[source + length2]) length2++
                        length2 -= lengthTest + 1
                        if (length2 >= 2) {
                            var state2 = stateAfterMatch(curState)
                            var posStateNext = (at + lengthTest) and pbMask
                            val charPrice = total + prices.isMatch(state2, posStateNext, 0) +
                                prices.literal(at + lengthTest, data[at + lengthTest - 1].toInt() and 0xFF, true,
                                    data[source + lengthTest].toInt() and 0xFF, data[at + lengthTest].toInt() and 0xFF)
                            state2 = stateAfterLiteral(state2)
                            posStateNext = (posStateNext + 1) and pbMask
                            val nextRepMatchPrice = charPrice + prices.isMatch(state2, posStateNext, 1) + prices.isRep(state2, 1)
                            val offset = cur + lengthTest + 1 + length2
                            while (lenEnd < offset) optPrice[++lenEnd] = INFINITY
                            val total2 = nextRepMatchPrice + prices.pureRep(0, state2, posStateNext) + prices.repLength(length2 - 2, posStateNext)
                            if (total2 < optPrice[offset]) {
                                optPrice[offset] = total2
                                optPosPrev[offset] = cur + lengthTest + 1
                                optBackPrev[offset] = 0
                                optPrev1IsChar[offset] = true
                                optPrev2[offset] = true
                                optPosPrev2[offset] = cur
                                optBackPrev2[offset] = curBack + REPS
                            }
                        }
                        offs++
                        if (offs == pairs) break
                        curBack = matchDistances[offs]
                    }
                    lengthTest++
                }
            }
        }
    }

    /** Reverse the chosen path into forward links, and return its first step. */
    private fun backward(end: Int): Int {
        optimumEnd = end
        var cur = end
        var posMem = optPosPrev[cur]
        var backMem = optBackPrev[cur]
        do {
            if (optPrev1IsChar[cur]) {
                makeAsChar(posMem)
                optPosPrev[posMem] = posMem - 1
                if (optPrev2[cur]) {
                    optPrev1IsChar[posMem - 1] = false
                    optPosPrev[posMem - 1] = optPosPrev2[cur]
                    optBackPrev[posMem - 1] = optBackPrev2[cur]
                }
            }
            val posPrev = posMem
            val backCur = backMem
            backMem = optBackPrev[posPrev]
            posMem = optPosPrev[posPrev]
            optBackPrev[posPrev] = backCur
            optPosPrev[posPrev] = cur
            cur = posPrev
        } while (cur != 0)
        back = optBackPrev[0]
        optimumCurrent = optPosPrev[0]
        return optimumCurrent
    }

    private fun makeAsChar(i: Int) {
        optBackPrev[i] = -1
        optPrev1IsChar[i] = false
    }

    private fun makeAsShortRep(i: Int) {
        optBackPrev[i] = 0
        optPrev1IsChar[i] = false
    }

    private fun skip(count: Int) {
        repeat(count) { finder.skip(valid) }
    }

    private fun previousByte(p: Int): Int = if (p > 0) data[p - 1].toInt() and 0xFF else 0

    private fun matchLength(a: Int, b: Int, limit: Int): Int = commonLength(data, a, b, limit)

    // ── Symbols ─────────────────────────────────────────────────────────────────────────────

    private fun rep(i: Int): Int = when (i) { 0 -> model.rep0; 1 -> model.rep1; 2 -> model.rep2; else -> model.rep3 }

    private fun encodeLiteral(rc: RangeEncoder, p: Int, posState: Int) {
        val state = model.state
        rc.bit(model.isMatch, (state shl 4) + posState, 0)
        val previous = previousByte(p)
        val lpMask = (1 shl properties.lp) - 1
        val base = 0x300 * (((p and lpMask) shl properties.lc) + (previous ushr (8 - properties.lc)))
        val value = data[p].toInt() and 0xFF
        val literals = model.literals
        var m = 1
        if (state >= 7) {
            val matchByte = data[p - model.rep0 - 1].toInt() and 0xFF
            var matched = true
            for (i in 7 downTo 0) {
                val bit = (value ushr i) and 1
                if (matched) {
                    val matchBit = (matchByte ushr i) and 1
                    rc.bit(literals, base + ((1 + matchBit) shl 8) + m, bit)
                    matched = matchBit == bit
                } else {
                    rc.bit(literals, base + m, bit)
                }
                m = m shl 1 or bit
            }
        } else {
            rc.bitTree(literals, base, 8, value)
        }
        model.state = stateAfterLiteral(state)
    }

    private fun encodeMatch(rc: RangeEncoder, distance: Int, length: Int, posState: Int) {
        val state = model.state
        rc.bit(model.isMatch, (state shl 4) + posState, 1)
        rc.bit(model.isRep, state, 0)
        model.length.encode(rc, length - MATCH_MIN_LENGTH, posState)
        encodeDistance(rc, distance, length - MATCH_MIN_LENGTH)
        model.rep3 = model.rep2; model.rep2 = model.rep1; model.rep1 = model.rep0; model.rep0 = distance
        model.state = stateAfterMatch(state)
        prices?.matchEncoded(distance)
    }

    /** The end-of-stream marker: a match at distance 0xFFFFFFFF. */
    fun encodeEndMarker(rc: RangeEncoder, position: Int) {
        val state = model.state
        val posState = position and pbMask
        rc.bit(model.isMatch, (state shl 4) + posState, 1)
        rc.bit(model.isRep, state, 0)
        model.length.encode(rc, 0, posState)
        encodeDistance(rc, -1, 0)
    }

    private fun encodeDistance(rc: RangeEncoder, distance: Int, length: Int) {
        val slot = positionSlot(distance)
        rc.bitTree(model.posSlot, minOf(length, LEN_TO_POS_STATES - 1) shl 6, 6, slot)
        if (slot < 4) return
        val footerBits = (slot ushr 1) - 1
        val base = (2 or (slot and 1)) shl footerBits
        val reduced = distance - base
        if (slot < END_POS_MODEL_INDEX) {
            rc.reverseBitTree(model.posSpecial, base - slot, footerBits, reduced)
        } else {
            rc.directBits(reduced ushr ALIGN_BITS, footerBits - ALIGN_BITS)
            rc.reverseBitTree(model.align, 0, ALIGN_BITS, reduced and ((1 shl ALIGN_BITS) - 1))
        }
    }

    private fun encodeRep(rc: RangeEncoder, index: Int, length: Int, posState: Int) {
        val state = model.state
        rc.bit(model.isMatch, (state shl 4) + posState, 1)
        rc.bit(model.isRep, state, 1)
        if (index == 0) {
            rc.bit(model.isRepG0, state, 0)
            rc.bit(model.isRep0Long, (state shl 4) + posState, 1)
        } else {
            rc.bit(model.isRepG0, state, 1)
            val distance = rep(index)
            if (index == 1) {
                rc.bit(model.isRepG1, state, 0)
            } else {
                rc.bit(model.isRepG1, state, 1)
                rc.bit(model.isRepG2, state, index - 2)
                if (index == 3) model.rep3 = model.rep2
                model.rep2 = model.rep1
            }
            model.rep1 = model.rep0
            model.rep0 = distance
        }
        model.repLength.encode(rc, length - MATCH_MIN_LENGTH, posState)
        model.state = stateAfterRep(state)
        prices?.lengthEncoded()
    }

    private fun encodeShortRep(rc: RangeEncoder, posState: Int) {
        val state = model.state
        rc.bit(model.isMatch, (state shl 4) + posState, 1)
        rc.bit(model.isRep, state, 1)
        rc.bit(model.isRepG0, state, 0)
        rc.bit(model.isRep0Long, (state shl 4) + posState, 0)
        model.state = stateAfterShortRep(state)
    }

    companion object {
        private const val REPS = 4
        private const val OPTS = 1 shl 12
        private const val INFINITY = 1 shl 30

        /** The distance slot of an unsigned distance: two per power of two above 4. */
        fun positionSlot(distance: Int): Int {
            if (distance in 0..3) return distance
            val n = 31 - distance.countLeadingZeroBits()
            return (n shl 1) or ((distance ushr (n - 1)) and 1)
        }

        fun newBuilder(capacity: Int) = ByteArrayBuilder(maxOf(64, capacity))
    }
}

/**
 * The cost, in sixteenths of a bit, of each LZMA symbol under the current probabilities. The
 * tables for lengths, distances and the align bits are refreshed as matches are encoded, as
 * the LZMA SDK does, since computing them per symbol would cost more than the search.
 */
internal class LzmaPrices(private val model: LzmaModel, private val properties: LzmaProperties) {
    private val posStates = 1 shl properties.pb
    private val lengthPrices = IntArray(posStates * LENGTHS)
    private val repLengthPrices = IntArray(posStates * LENGTHS)
    private val slotPrices = IntArray(LEN_TO_POS_STATES * SLOTS)
    private val distancePrices = IntArray(LEN_TO_POS_STATES * FULL_DISTANCES)
    private val alignPrices = IntArray(1 shl ALIGN_BITS)
    private var matches = 0
    private var aligned = 0
    private var lengths = 0

    fun refresh() {
        fillLengths(model.length, lengthPrices)
        fillLengths(model.repLength, repLengthPrices)
        fillDistances()
        fillAlign()
        matches = 0
        aligned = 0
        lengths = 0
    }

    fun matchEncoded(distance: Int) {
        lengthEncoded()
        if (++matches >= 128) {
            fillDistances()
            matches = 0
        }
        if (distance >= FULL_DISTANCES && ++aligned >= 16) {
            fillAlign()
            aligned = 0
        }
    }

    fun lengthEncoded() {
        if (++lengths >= 64) {
            fillLengths(model.length, lengthPrices)
            fillLengths(model.repLength, repLengthPrices)
            lengths = 0
        }
    }

    fun isMatch(state: Int, posState: Int, bit: Int): Int = price(model.isMatch[(state shl 4) + posState], bit)

    fun isRep(state: Int, bit: Int): Int = price(model.isRep[state], bit)

    fun shortRep(state: Int, posState: Int): Int =
        price(model.isRepG0[state], 0) + price(model.isRep0Long[(state shl 4) + posState], 0)

    fun pureRep(index: Int, state: Int, posState: Int): Int = if (index == 0) {
        price(model.isRepG0[state], 0) + price(model.isRep0Long[(state shl 4) + posState], 1)
    } else {
        price(model.isRepG0[state], 1) + if (index == 1) {
            price(model.isRepG1[state], 0)
        } else {
            price(model.isRepG1[state], 1) + price(model.isRepG2[state], index - 2)
        }
    }

    fun matchLength(length: Int, posState: Int): Int = lengthPrices[posState * LENGTHS + length]

    fun repLength(length: Int, posState: Int): Int = repLengthPrices[posState * LENGTHS + length]

    fun distance(distance: Int, length: Int): Int {
        val lenState = minOf(length - MATCH_MIN_LENGTH, LEN_TO_POS_STATES - 1)
        return if (distance < FULL_DISTANCES) {
            distancePrices[lenState * FULL_DISTANCES + distance]
        } else {
            slotPrices[lenState * SLOTS + LzmaEncoder.positionSlot(distance)] + alignPrices[distance and ((1 shl ALIGN_BITS) - 1)]
        }
    }

    fun literal(position: Int, previous: Int, matched: Boolean, matchByte: Int, symbol: Int): Int {
        val lpMask = (1 shl properties.lp) - 1
        val base = 0x300 * (((position and lpMask) shl properties.lc) + (previous ushr (8 - properties.lc)))
        val literals = model.literals
        var total = 0
        var m = 1
        var same = matched
        for (i in 7 downTo 0) {
            val bit = (symbol ushr i) and 1
            if (same) {
                val matchBit = (matchByte ushr i) and 1
                total += price(literals[base + ((1 + matchBit) shl 8) + m], bit)
                same = matchBit == bit
            } else {
                total += price(literals[base + m], bit)
            }
            m = m shl 1 or bit
        }
        return total
    }

    private fun fillLengths(lengthModel: LengthModel, out: IntArray) {
        val choice0 = price(lengthModel.choice[0], 0)
        val choice1 = price(lengthModel.choice[0], 1)
        val mid = choice1 + price(lengthModel.choice[1], 0)
        val high = choice1 + price(lengthModel.choice[1], 1)
        for (posState in 0 until posStates) {
            val at = posState * LENGTHS
            for (i in 0 until 8) out[at + i] = choice0 + tree(lengthModel.low, posState shl 3, 3, i)
            for (i in 8 until 16) out[at + i] = mid + tree(lengthModel.mid, posState shl 3, 3, i - 8)
            for (i in 16 until LENGTHS) out[at + i] = high + tree(lengthModel.high, 0, 8, i - 16)
        }
    }

    private fun fillDistances() {
        for (lenState in 0 until LEN_TO_POS_STATES) {
            val slots = lenState * SLOTS
            for (slot in 0 until SLOTS) {
                slotPrices[slots + slot] = tree(model.posSlot, lenState shl 6, 6, slot) +
                    if (slot >= END_POS_MODEL_INDEX) ((slot ushr 1) - 1 - ALIGN_BITS) shl 4 else 0
            }
            val distances = lenState * FULL_DISTANCES
            for (d in 0 until 4) distancePrices[distances + d] = slotPrices[slots + d]
            for (d in 4 until FULL_DISTANCES) {
                val slot = LzmaEncoder.positionSlot(d)
                val footerBits = (slot ushr 1) - 1
                val base = (2 or (slot and 1)) shl footerBits
                distancePrices[distances + d] = slotPrices[slots + slot] + reverseTree(model.posSpecial, base - slot, footerBits, d - base)
            }
        }
    }

    private fun fillAlign() {
        for (i in alignPrices.indices) alignPrices[i] = reverseTree(model.align, 0, ALIGN_BITS, i)
    }

    private fun tree(probs: ShortArray, offset: Int, bits: Int, symbol: Int): Int {
        var total = 0
        var m = 1
        for (i in bits - 1 downTo 0) {
            val bit = (symbol ushr i) and 1
            total += price(probs[offset + m], bit)
            m = m shl 1 or bit
        }
        return total
    }

    private fun reverseTree(probs: ShortArray, offset: Int, bits: Int, symbol: Int): Int {
        var total = 0
        var m = 1
        for (i in 0 until bits) {
            val bit = (symbol ushr i) and 1
            total += price(probs[offset + m], bit)
            m = m shl 1 or bit
        }
        return total
    }

    companion object {
        private const val LENGTHS = 272
        private const val SLOTS = 64

        /** -log2(p) in sixteenths of a bit for p = (i * 16 + 8) / 2048, computed in integers. */
        private val PRICES = IntArray(128).also { table ->
            for (i in table.indices) {
                var w = ((i shl 4) + 8).toLong()
                var bits = 0
                repeat(4) {
                    w *= w
                    bits = bits shl 1
                    while (w >= (1L shl 16)) {
                        w = w ushr 1
                        bits++
                    }
                }
                table[i] = (11 shl 4) - 15 - bits
            }
        }

        fun price(probability: Short, bit: Int): Int {
            val p = probability.toInt()
            return PRICES[(if (bit == 0) p else (1 shl PROB_BITS) - p) ushr 4]
        }
    }
}
