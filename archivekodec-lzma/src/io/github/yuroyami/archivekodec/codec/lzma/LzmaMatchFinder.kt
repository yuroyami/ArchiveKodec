package io.github.yuroyami.archivekodec.codec.lzma

/**
 * A match finder over an encoder's window, visited in order: [find] or [skip] each position
 * once, from [next]. [find] leaves the matches at [next] in [lengths] and [distances] (distance
 * minus one), in rising length, each the nearest of its length: hash heads of 2 and 3 bytes for
 * the short ones, then the chain or tree of 4-byte hashes. Matches reach no further back than
 * [dictionarySize] and the [ring] of positions the finder keeps.
 */
internal abstract class LzmaMatchFinder(
    protected val data: ByteArray,
    protected val dictionarySize: Int,
    ring: Int,
    /** A match this long is taken without looking for a longer one. */
    val niceLength: Int,
    protected val depth: Int,
) {
    protected val ringMask = ring - 1
    private val maxDelta = minOf(dictionarySize, ring - 1)
    private val hash2 = IntArray(1 shl HASH2_BITS) { -1 }
    private val hash3 = IntArray(1 shl HASH3_BITS) { -1 }
    protected val hash4Bits = (31 - ring.countLeadingZeroBits() - 1).coerceIn(16, 20)
    protected val head = IntArray(1 shl hash4Bits) { -1 }

    /** The next position to [find] or [skip]. */
    var next = 0

    val lengths = IntArray(MATCH_MAX_LENGTH + 1)
    val distances = IntArray(MATCH_MAX_LENGTH + 1)

    /** How many matches the last [find] left. */
    var count = 0
        protected set

    /** The matches at [next], with input up to [valid]; then the next position. */
    fun find(valid: Int): Int {
        val p = next++
        count = 0
        val available = valid - p
        if (available < 4) return 0
        val limit = minOf(niceLength, available)
        val word = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8) or
            ((data[p + 2].toInt() and 0xFF) shl 16)
        val h2 = (word and 0xFFFF).let { (it * -1640531535) ushr (32 - HASH2_BITS) }
        val h3 = (word * -1640531535) ushr (32 - HASH3_BITS)
        val h4 = ((word or ((data[p + 3].toInt() and 0xFF) shl 24)) * -1640531535) ushr (32 - hash4Bits)
        val d2 = hash2[h2]
        val d3 = hash3[h3]
        val current = head[h4]
        hash2[h2] = p
        hash3[h3] = p
        head[h4] = p
        var longest = 1
        if (d2 >= 0 && p - d2 <= maxDelta && data[d2] == data[p] && data[d2 + 1] == data[p + 1]) {
            longest = 2
            add(2, p - d2 - 1)
        }
        if (d3 >= 0 && d3 != d2 && p - d3 <= maxDelta && data[d3] == data[p] && data[d3 + 1] == data[p + 1] &&
            data[d3 + 2] == data[p + 2]
        ) {
            longest = 3
            add(3, p - d3 - 1)
        }
        if (count > 0) {
            val candidate = p - distances[count - 1] - 1
            longest = longestFrom(candidate, p, longest, limit)
            lengths[count - 1] = longest
            if (longest == limit) {
                insert(p, current, limit)
                extend(p, available)
                return count
            }
        }
        search(p, current, limit, longest)
        extend(p, available)
        return count
    }

    /** Pass over the position at [next] without searching it, with input up to [valid]. */
    fun skip(valid: Int) {
        val p = next++
        val available = valid - p
        if (available < 4) return
        val word = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8) or
            ((data[p + 2].toInt() and 0xFF) shl 16)
        hash2[(word and 0xFFFF).let { (it * -1640531535) ushr (32 - HASH2_BITS) }] = p
        hash3[(word * -1640531535) ushr (32 - HASH3_BITS)] = p
        val h4 = ((word or ((data[p + 3].toInt() and 0xFF) shl 24)) * -1640531535) ushr (32 - hash4Bits)
        val current = head[h4]
        head[h4] = p
        insert(p, current, minOf(niceLength, available))
    }

    /** Positions move back by [drop], a multiple of the ring; links to dropped ones end. */
    open fun slide(drop: Int) {
        next -= drop
        for (table in listOf(hash2, hash3, head)) {
            for (i in table.indices) table[i] = if (table[i] < drop) -1 else table[i] - drop
        }
    }

    /** Add [p] to the chain or tree after [current], the previous position with its hash, without searching. */
    protected abstract fun insert(p: Int, current: Int, limit: Int)

    /** Add [p] and record the matches longer than [longest] it finds, up to [limit]. */
    protected abstract fun search(p: Int, current: Int, limit: Int, longest: Int)

    protected fun add(length: Int, distance: Int) {
        lengths[count] = length
        distances[count] = distance
        count++
    }

    protected fun inReach(p: Int, candidate: Int): Boolean = candidate >= 0 && p - candidate <= maxDelta

    /** The length of the match of [candidate] at [p], known to be at least [known], up to [limit]. */
    protected fun longestFrom(candidate: Int, p: Int, known: Int, limit: Int): Int {
        var length = known
        while (length < limit && data[candidate + length] == data[p + length]) length++
        return length
    }

    /** A match that reached the nice length is followed to its end, up to the longest LZMA match. */
    private fun extend(p: Int, available: Int) {
        if (count == 0 || lengths[count - 1] != niceLength) return
        val candidate = p - distances[count - 1] - 1
        lengths[count - 1] = longestFrom(candidate, p, niceLength, minOf(MATCH_MAX_LENGTH, available))
    }

    private companion object {
        const val HASH2_BITS = 10
        const val HASH3_BITS = 16
    }
}

/** Hash chains of the 4-byte hashes: each position links to the previous one with its hash. */
internal class HashChainFinder(data: ByteArray, dictionarySize: Int, ring: Int, niceLength: Int, depth: Int) :
    LzmaMatchFinder(data, dictionarySize, ring, niceLength, depth) {
    private val chain = IntArray(ring) { -1 }

    override fun insert(p: Int, current: Int, limit: Int) {
        chain[p and ringMask] = current
    }

    override fun search(p: Int, current: Int, limit: Int, longest: Int) {
        chain[p and ringMask] = current
        var best = longest
        var candidate = current
        var left = depth
        while (inReach(p, candidate) && left-- > 0) {
            if (data[candidate + best] == data[p + best]) {
                val length = longestFrom(candidate, p, 0, limit)
                if (length > best) {
                    best = length
                    add(length, p - candidate - 1)
                    if (length == limit) return
                }
            }
            candidate = chain[candidate and ringMask]
        }
    }

    override fun slide(drop: Int) {
        super.slide(drop)
        for (i in chain.indices) chain[i] = if (chain[i] < drop) -1 else chain[i] - drop
    }
}

/**
 * Binary trees of the 4-byte hashes, as the LZMA SDK's bt4: each position is the root of a tree
 * of the earlier positions with its hash, ordered by the bytes that follow, so a search walks
 * one path of it and finds the longest matches at every length.
 */
internal class BinaryTreeFinder(data: ByteArray, dictionarySize: Int, ring: Int, niceLength: Int, depth: Int) :
    LzmaMatchFinder(data, dictionarySize, ring, niceLength, depth) {
    private val son = IntArray(2 * ring) { -1 }

    override fun insert(p: Int, current: Int, limit: Int) = walk(p, current, limit, Int.MAX_VALUE)

    override fun search(p: Int, current: Int, limit: Int, longest: Int) = walk(p, current, limit, longest)

    /** Insert [p] at the root and walk the tree, recording matches longer than [longest]. */
    private fun walk(p: Int, current: Int, limit: Int, longest: Int) {
        val slot = (p and ringMask) shl 1
        var ptr0 = slot + 1
        var ptr1 = slot
        var len0 = 0
        var len1 = 0
        var best = longest
        var candidate = current
        var left = depth
        while (true) {
            if (!inReach(p, candidate) || left-- == 0) {
                son[ptr0] = -1
                son[ptr1] = -1
                return
            }
            val pair = (candidate and ringMask) shl 1
            var length = minOf(len0, len1)
            if (data[candidate + length] == data[p + length]) {
                length = longestFrom(candidate, p, length + 1, limit)
                if (length > best) {
                    best = length
                    add(length, p - candidate - 1)
                }
                if (length == limit) {
                    son[ptr1] = son[pair]
                    son[ptr0] = son[pair + 1]
                    return
                }
            }
            if ((data[candidate + length].toInt() and 0xFF) < (data[p + length].toInt() and 0xFF)) {
                son[ptr1] = candidate
                ptr1 = pair + 1
                candidate = son[ptr1]
                len1 = length
            } else {
                son[ptr0] = candidate
                ptr0 = pair
                candidate = son[ptr0]
                len0 = length
            }
        }
    }

    override fun slide(drop: Int) {
        super.slide(drop)
        for (i in son.indices) son[i] = if (son[i] < drop) -1 else son[i] - drop
    }
}
