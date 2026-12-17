package io.github.yuroyami.archivekodec.codec.huffcdic

import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * The HUFF/CDIC encoder behind [HuffCdic.encode].
 *
 * 1. Candidates: the repeated substrings of a sample of the book, from a suffix array sorted to
 *    the longest phrase length and its longest-common-prefix intervals. Each interval is one
 *    substring with its count; the best by estimated saving are kept.
 * 2. Selection: the sample is parsed optimally (a shortest path over code lengths) against the
 *    phrases, a Huffman code is built from the uses, and a phrase that costs more in the dictionary
 *    than it saves over its parse by the other phrases is dropped. This repeats until stable.
 * 3. The whole book is parsed once more for the final uses and the final code, of at most 32 bits,
 *    which the decoder needs to be complete: the 256 single bytes are always phrases, so the
 *    longest code has at least 8 bits and the zero padding of a record never decodes as a code.
 * 4. Phrases are stored as HUFF/CDIC data of shorter phrases where that is smaller, nested at most
 *    [MAX_NEST] deep, and every record is parsed optimally and written.
 *
 * Integer arithmetic only, and every choice breaks ties by index, so the output is deterministic.
 */
internal class HuffCdicEncoder(private val records: List<ByteArray>, private val options: HuffCdicOptions) {
    private val maxLen = options.maxPhraseLength

    /** The phrases: indices 0 to 255 are the single bytes. */
    private var phrases = ArrayList<ByteArray>()

    /** The code length of each phrase in bits, estimated until the final code. */
    private var codeLen = IntArray(0)

    fun encode(): HuffCdic.Encoded {
        var total = 0L
        for (r in records) total += r.size
        for (b in 0 until 256) phrases += byteArrayOf(b.toByte())

        val sample = sample(total)
        val segments = sample.second
        val data = sample.first
        if (data.isNotEmpty()) {
            selectCandidates(data)
            refine(data, segments, total)
        } else {
            codeLen = IntArray(256) { 8 }
        }

        // The whole book, for the final uses and code.
        var trie = PhraseTrie(phrases, maxLen)
        val uses = LongArray(phrases.size)
        for (r in records) parse(r, 0, r.size, trie, null, -1) { uses[it]++ }
        keep(BooleanArray(phrases.size) { it < 256 || uses[it] > 0 }, uses)
        val lengths = huffmanLengths(LongArray(phrases.size) { if (uses[it] > 0) uses[it] else 1L })

        // Order the phrases by code length, as the canonical code numbers them.
        val order = phrases.indices.sortedWith(compareBy({ lengths[it] }, { it }))
        phrases = ArrayList(order.map { phrases[it] })
        codeLen = IntArray(order.size) { lengths[order[it]] }
        val code = Code(codeLen)
        trie = PhraseTrie(phrases, maxLen)

        val stored = storePhrases(trie)
        val out = ArrayList<ByteArray>(records.size)
        for (r in records) {
            val bits = BitWriter(r.size / 2 + 16)
            parse(r, 0, r.size, trie, null, -1) { bits.write(code.codes[it], codeLen[it]) }
            out += bits.finish()
        }
        return HuffCdic.Encoded(code.huffRecord(), cdicRecords(stored), out)
    }

    /** The sample the phrase search reads, and where each record's share of it starts. */
    private fun sample(total: Long): Pair<ByteArray, IntArray> {
        val budget = options.sampleSize.toLong()
        val parts = records.map { r -> if (total <= budget) r.size else (r.size * budget / total).toInt() }
        val data = ByteArray(parts.sum())
        val starts = IntArray(parts.size + 1)
        var at = 0
        for ((i, r) in records.withIndex()) {
            starts[i] = at
            r.copyInto(data, at, 0, parts[i])
            at += parts[i]
        }
        starts[parts.size] = at
        return data to starts
    }

    /** Step 1: the repeated substrings of [data] with the largest estimated saving. */
    private fun selectCandidates(data: ByteArray) {
        val n = data.size
        val byteCount = LongArray(256)
        for (b in data) byteCount[b.toInt() and 0xFF]++
        val litCost = IntArray(256) { if (byteCount[it] == 0L) 16 else bitLength(n / byteCount[it]) + 1 }
        codeLen = litCost.copyOf()
        val limit = (options.maxPhrases.toLong() * 2).coerceAtMost(n.toLong()).toInt()
        if (limit == 0) return

        val sa = suffixArray(data)
        // The longest common prefix of neighbouring suffixes, up to maxLen.
        val lcp = IntArray(n + 1)
        for (j in 1 until n) {
            val a = sa[j - 1]
            val b = sa[j]
            val max = minOf(maxLen, n - a, n - b)
            var k = 0
            while (k < max && data[a + k] == data[b + k]) k++
            lcp[j] = k
        }

        val heap = CandidateHeap(limit)
        // The internal nodes of the suffix tree, bottom up: each is a substring and its count.
        val stackLcp = IntArray(maxLen + 2)
        val stackLb = IntArray(maxLen + 2)
        var top = 0
        for (j in 1..n) {
            val l = if (j < n) lcp[j] else 0
            var lb = j - 1
            while (l < stackLcp[top]) {
                val tl = stackLcp[top]
                val tlb = stackLb[top]
                top--
                val count = (j - 1) - tlb + 1
                if (tl >= 2) {
                    val pos = sa[tlb]
                    var lits = 0L
                    for (k in 0 until tl) lits += litCost[data[pos + k].toInt() and 0xFF]
                    val phraseCost = bitLength(n.toLong() / count) + 2
                    val score = count * (lits - phraseCost) - 8L * (tl + 4)
                    if (score > 0) heap.offer(score, pos, tl)
                }
                lb = tlb
            }
            if (l > stackLcp[top]) {
                top++
                stackLcp[top] = l
                stackLb[top] = lb
            }
        }

        for (k in heap.sortedDescending()) phrases += data.copyOfRange(heap.pos[k], heap.pos[k] + heap.len[k])
        // A first guess at the phrases' code lengths; the first parse replaces it with a real code.
        codeLen = IntArray(phrases.size) { if (it < 256) litCost[it] else FIRST_GUESS }
    }

    /** Step 2: parse the sample, build the code, drop the phrases that do not pay. */
    private fun refine(data: ByteArray, starts: IntArray, total: Long) {
        val scale = (total / data.size).coerceIn(1L, 1L shl 20)
        for (round in 0 until ROUNDS) {
            var trie = PhraseTrie(phrases, maxLen)
            val uses = LongArray(phrases.size)
            for (s in 0 until starts.size - 1) parse(data, starts[s], starts[s + 1], trie, null, -1) { uses[it]++ }
            keep(BooleanArray(phrases.size) { it < 256 || uses[it] > 0 }, uses)
            val lengths = huffmanLengths(LongArray(phrases.size) { if (uses[it] > 0) uses[it] else 1L })
            codeLen = lengths
            trie = PhraseTrie(phrases, maxLen)

            val benefit = LongArray(phrases.size) { Long.MAX_VALUE }
            for (p in 256 until phrases.size) {
                val phrase = phrases[p]
                var alt = 0L
                parse(phrase, 0, phrase.size, trie, null, p) { alt += codeLen[it] }
                val storedBytes = minOf(phrase.size.toLong(), (alt + 7) / 8) + 4
                benefit[p] = uses[p] * (alt - codeLen[p]) * scale - 8 * storedBytes
            }
            // Drop the worst phrases, but only a share of the dictionary at a time: the benefits
            // assume the other phrases stay, so dropping them all at once overshoots.
            val ranked = (256 until phrases.size).sortedWith(compareBy({ benefit[it] }, { it }))
            val losers = ranked.count { benefit[it] <= 0 }
            val step = maxOf(losers.coerceAtMost(ranked.size * DROP_SHARE / 100), ranked.size - options.maxPhrases, 0)
            if (step == 0 && round > 0) break
            val keepers = BooleanArray(phrases.size) { true }
            for (k in 0 until step) keepers[ranked[k]] = false
            keep(keepers, uses)
        }
    }

    /** Keep the phrases [keepers] marks, with their code lengths and [uses]. */
    private fun keep(keepers: BooleanArray, uses: LongArray) {
        val next = ArrayList<ByteArray>()
        val lens = ArrayList<Int>()
        var w = 0
        for (p in phrases.indices) {
            if (!keepers[p]) continue
            next += phrases[p]
            lens += codeLen[p]
            uses[w++] = uses[p]
        }
        phrases = next
        codeLen = IntArray(lens.size) { lens[it] }
    }

    /**
     * Parse [data] from [from] to [to] into phrases of the least total code length, and pass each
     * phrase to [emit] in order. A phrase is used only if [usable] allows it, and never [exclude].
     * Long data is parsed in blocks, so the work arrays stay small.
     */
    private inline fun parse(data: ByteArray, from: Int, to: Int, trie: PhraseTrie, usable: BooleanArray?, exclude: Int, emit: (Int) -> Unit) {
        var start = from
        while (start < to) {
            val end = if (to - start > BLOCK) start + BLOCK else to
            val size = end - start
            val cost = costScratch(size + 1)
            val choice = choiceScratch(size)
            cost[size] = 0
            for (i in end - 1 downTo start) {
                var best = Int.MAX_VALUE
                var pick = -1
                var node = PhraseTrie.ROOT
                val limit = minOf(maxLen, end - i)
                var k = 0
                while (k < limit) {
                    node = trie.child(node, data[i + k])
                    if (node < 0) break
                    k++
                    val p = trie.phraseAt(node)
                    if (p >= 0 && p != exclude && (usable == null || usable[p])) {
                        val c = codeLen[p] + cost[i - start + k]
                        if (c <= best) {
                            best = c
                            pick = p
                        }
                    }
                }
                cost[i - start] = best
                choice[i - start] = pick
            }
            var i = start
            while (i < end) {
                val p = choice[i - start]
                emit(p)
                i += phrases[p].size
            }
            start = end
        }
    }

    private var costBuffer = IntArray(0)
    private var choiceBuffer = IntArray(0)

    private fun costScratch(size: Int): IntArray {
        if (costBuffer.size < size) costBuffer = IntArray(size)
        return costBuffer
    }

    private fun choiceScratch(size: Int): IntArray {
        if (choiceBuffer.size < size) choiceBuffer = IntArray(size)
        return choiceBuffer
    }

    /** A stored phrase: its bytes as the CDIC holds them, and whether they are the phrase itself. */
    private class Stored(val bytes: ByteArray, val plain: Boolean)

    /** Step 4: each phrase as its bytes, or as HUFF/CDIC data of shorter phrases when smaller. */
    private fun storePhrases(trie: PhraseTrie): List<Stored> {
        val stored = arrayOfNulls<Stored>(phrases.size)
        val nest = IntArray(phrases.size)
        val usable = BooleanArray(phrases.size)
        val order = phrases.indices.sortedWith(compareBy({ phrases[it].size }, { it }))
        val code = Code(codeLen)
        for (p in order) {
            val phrase = phrases[p]
            if (phrase.size > 1 && options.compressPhrases) {
                var bits = 0L
                var depth = 0
                parse(phrase, 0, phrase.size, trie, usable, p) {
                    bits += codeLen[it]
                    if (nest[it] > depth) depth = nest[it]
                }
                if ((bits + 7) / 8 < phrase.size) {
                    val writer = BitWriter(phrase.size)
                    parse(phrase, 0, phrase.size, trie, usable, p) { writer.write(code.codes[it], codeLen[it]) }
                    stored[p] = Stored(writer.finish(), false)
                    nest[p] = depth + 1
                }
            }
            if (stored[p] == null) stored[p] = Stored(phrase, true)
            usable[p] = nest[p] < MAX_NEST
        }
        return stored.map { it!! }
    }

    /** The CDIC records: as many phrases each as a power of two allows within 64 KiB. */
    private fun cdicRecords(stored: List<Stored>): List<ByteArray> {
        var bits = 14
        while (bits > 0 && !fits(stored, 1 shl bits)) bits--
        val per = 1 shl bits
        val out = ArrayList<ByteArray>()
        var first = 0
        while (first < stored.size) {
            val last = minOf(first + per, stored.size)
            val b = ByteArrayBuilder(1 shl 16)
            b.append(ascii("CDIC"))
            b.append(u32(16))
            b.append(u32(stored.size))
            b.append(u32(bits))
            var offset = (last - first) * 2
            for (p in first until last) {
                b.append(u16(offset))
                offset += 2 + stored[p].bytes.size
            }
            for (p in first until last) {
                b.append(u16(stored[p].bytes.size or (if (stored[p].plain) 0x8000 else 0)))
                b.append(stored[p].bytes)
            }
            out += b.toByteArray()
            first = last
        }
        return out
    }

    private fun fits(stored: List<Stored>, per: Int): Boolean {
        var first = 0
        while (first < stored.size) {
            val last = minOf(first + per, stored.size)
            var size = 16L + (last - first) * 2L
            for (p in first until last) size += 2 + stored[p].bytes.size
            if (size > 0xFFFF) return false
            first = last
        }
        return true
    }

    /**
     * The MOBI form of a canonical Huffman code: the canonical code with every bit inverted, so
     * shorter codes are larger, and the phrases numbered in code order within each length. Phrase
     * `i` of length `l` has code `storedMax[l] - i`.
     */
    private class Code(lengths: IntArray) {
        val codes = LongArray(lengths.size)
        private val count = IntArray(33)
        private val low = LongArray(33)
        private val high = LongArray(33)
        private val storedMax = LongArray(33)

        init {
            for (l in lengths) count[l]++
            var next = 0L
            val base = IntArray(33) { -1 }
            for ((i, l) in lengths.withIndex()) if (base[l] < 0) base[l] = i
            for (l in 1..32) {
                next = (next + count[l - 1]) shl 1
                high[l] = (1L shl l) - 1 - next
                low[l] = if (count[l] > 0) high[l] - count[l] + 1 else 1L shl l
                storedMax[l] = if (count[l] > 0) base[l] + high[l] else 0
            }
            for ((i, l) in lengths.withIndex()) codes[i] = storedMax[l] - i
        }

        /** The HUFF record: its header, the cache and base tables big-endian, then both again little-endian. */
        fun huffRecord(): ByteArray {
            val cache = IntArray(256)
            for (top in 0 until 256) {
                var entry = -1L
                for (l in 1..8) {
                    if (count[l] == 0) continue
                    val prefix = (top ushr (8 - l)).toLong()
                    if (prefix in low[l]..high[l]) entry = (storedMax[l] shl 8) or 0x80L or l.toLong()
                }
                if (entry < 0) {
                    for (l in 9..32) {
                        if (count[l] == 0) continue
                        if (top.toLong() in (low[l] ushr (l - 8))..(high[l] ushr (l - 8))) {
                            entry = l.toLong()
                            break
                        }
                    }
                }
                // A complete code covers every top byte; this guards the decoder's checks anyway.
                cache[top] = if (entry < 0) 32 else entry.toInt()
            }
            val base = IntArray(64)
            for (l in 1..32) {
                base[(l - 1) * 2] = low[l].toInt()
                base[(l - 1) * 2 + 1] = storedMax[l].toInt()
            }
            val b = ByteArrayBuilder(HUFF_SIZE)
            b.append(ascii("HUFF"))
            for (v in intArrayOf(24, 24, 24 + 1024, 24 + 1280, 24 + 2304)) b.append(u32(v))
            for (v in cache) b.append(u32(v))
            for (v in base) b.append(u32(v))
            for (v in cache) b.append(u32le(v))
            for (v in base) b.append(u32le(v))
            return b.toByteArray()
        }
    }

    /** Bits written most significant first, the last byte padded with zeros. */
    private class BitWriter(capacity: Int) {
        private val out = ByteArrayBuilder(capacity)
        private var acc = 0L
        private var n = 0

        fun write(code: Long, length: Int) {
            acc = (acc shl length) or (code and ((1L shl length) - 1))
            n += length
            while (n >= 8) {
                n -= 8
                out.append((acc ushr n).toByte())
            }
            acc = acc and ((1L shl n) - 1)
        }

        fun finish(): ByteArray {
            if (n > 0) out.append((acc shl (8 - n)).toByte())
            n = 0
            acc = 0
            return out.toByteArray()
        }
    }

    /** The phrases in a trie: child links in one open-addressed table, the root's in an array. */
    private class PhraseTrie(phrases: List<ByteArray>, maxLen: Int) {
        private val rootChild = IntArray(256) { -1 }
        private val keys: LongArray
        private val values: IntArray
        private val mask: Int
        private var phraseOf: IntArray
        private var nodes = 1

        init {
            var total = 0L
            for (p in phrases) total += minOf(p.size, maxLen)
            var capacity = 16
            while (capacity < total * 2) capacity = capacity shl 1
            keys = LongArray(capacity) { -1L }
            values = IntArray(capacity)
            mask = capacity - 1
            phraseOf = IntArray((total + 1).toInt()) { -1 }
            for ((id, p) in phrases.withIndex()) {
                var node = ROOT
                for (b in p) {
                    var next = child(node, b)
                    if (next < 0) {
                        next = nodes++
                        put(node, b, next)
                    }
                    node = next
                }
                phraseOf[node] = id
            }
        }

        fun phraseAt(node: Int): Int = phraseOf[node]

        fun child(node: Int, b: Byte): Int {
            if (node == ROOT) return rootChild[b.toInt() and 0xFF]
            val key = (node.toLong() shl 8) or (b.toLong() and 0xFF)
            var slot = hash(key)
            while (true) {
                val k = keys[slot]
                if (k == key) return values[slot]
                if (k == -1L) return -1
                slot = (slot + 1) and mask
            }
        }

        private fun put(node: Int, b: Byte, child: Int) {
            if (node == ROOT) {
                rootChild[b.toInt() and 0xFF] = child
                return
            }
            val key = (node.toLong() shl 8) or (b.toLong() and 0xFF)
            var slot = hash(key)
            while (keys[slot] != -1L) slot = (slot + 1) and mask
            keys[slot] = key
            values[slot] = child
        }

        private fun hash(key: Long): Int = ((key * -0x61c8864680b583ebL) ushr 32).toInt() and mask

        companion object {
            const val ROOT = 0
        }
    }

    /** The best [capacity] candidates by score: a min-heap on (score, position, length). */
    private class CandidateHeap(private val capacity: Int) {
        val score = LongArray(capacity)
        val pos = IntArray(capacity)
        val len = IntArray(capacity)
        private var size = 0

        private fun less(a: Int, b: Int): Boolean =
            if (score[a] != score[b]) score[a] < score[b] else if (pos[a] != pos[b]) pos[a] > pos[b] else len[a] > len[b]

        private fun lessThan(s: Long, p: Int, l: Int, b: Int): Boolean =
            if (s != score[b]) s < score[b] else if (p != pos[b]) p > pos[b] else l > len[b]

        fun offer(s: Long, p: Int, l: Int) {
            if (size == capacity) {
                if (lessThan(s, p, l, 0)) return
                score[0] = s
                pos[0] = p
                len[0] = l
                down(0)
                return
            }
            var i = size++
            score[i] = s
            pos[i] = p
            len[i] = l
            while (i > 0) {
                val parent = (i - 1) / 2
                if (!less(i, parent)) break
                swap(i, parent)
                i = parent
            }
        }

        private fun down(start: Int) {
            var i = start
            while (true) {
                val l = 2 * i + 1
                if (l >= size) return
                var m = l
                if (l + 1 < size && less(l + 1, l)) m = l + 1
                if (!less(m, i)) return
                swap(i, m)
                i = m
            }
        }

        private fun swap(a: Int, b: Int) {
            val s = score[a]; score[a] = score[b]; score[b] = s
            val p = pos[a]; pos[a] = pos[b]; pos[b] = p
            val l = len[a]; len[a] = len[b]; len[b] = l
        }

        /** The slots from best to worst. */
        fun sortedDescending(): List<Int> = (0 until size).sortedWith { a, b -> if (less(a, b)) 1 else if (less(b, a)) -1 else 0 }
    }

    /**
     * The suffix array of [data], sorted by the first [maxLen] bytes only (prefix doubling with
     * radix sorts); suffixes equal that far keep an arbitrary but fixed order.
     */
    private fun suffixArray(data: ByteArray): IntArray {
        val n = data.size
        val sa = IntArray(n)
        var rank = IntArray(n)
        var tmp = IntArray(n)
        val cnt = IntArray(maxOf(257, n + 2))
        for (b in data) cnt[(b.toInt() and 0xFF) + 1]++
        for (i in 1..256) cnt[i] += cnt[i - 1]
        for (i in 0 until n) sa[cnt[data[i].toInt() and 0xFF]++] = i
        var classes = 0
        for (j in 0 until n) {
            if (j == 0 || data[sa[j]] != data[sa[j - 1]]) classes++
            rank[sa[j]] = classes
        }
        var h = 1
        while (h < maxLen && classes < n) {
            // Order by the second half: suffixes too short for it first, then by its rank.
            var k = 0
            for (i in maxOf(0, n - h) until n) tmp[k++] = i
            for (j in 0 until n) if (sa[j] >= h) tmp[k++] = sa[j] - h
            // Stable counting sort by the first half.
            cnt.fill(0, 0, classes + 2)
            for (i in 0 until n) cnt[rank[i]]++
            for (c in 1..classes) cnt[c] += cnt[c - 1]
            for (j in n - 1 downTo 0) {
                val i = tmp[j]
                sa[--cnt[rank[i]]] = i
            }
            classes = 0
            for (j in 0 until n) {
                val a = sa[j]
                if (j == 0) {
                    classes = 1
                } else {
                    val b = sa[j - 1]
                    val ra = if (a + h < n) rank[a + h] else 0
                    val rb = if (b + h < n) rank[b + h] else 0
                    if (rank[a] != rank[b] || ra != rb) classes++
                }
                tmp[a] = classes
            }
            val t = rank
            rank = tmp
            tmp = t
            h = h shl 1
        }
        return sa
    }

    internal companion object {
        const val ROUNDS = 16
        const val FIRST_GUESS = 12
        const val DROP_SHARE = 20
        const val BLOCK = 1 shl 16
        const val MAX_NEST = 16
        const val HUFF_SIZE = 24 + 2 * (1024 + 256)

        fun bitLength(v: Long): Int = 64 - v.countLeadingZeroBits()

        /**
         * Huffman code lengths for [weights] (all positive and below 2^42, at least two symbols and
         * fewer than 2^21), none longer than 32 bits, filling the code space exactly. Ties break by index.
         */
        fun huffmanLengths(weights: LongArray): IntArray {
            val n = weights.size
            val order = LongArray(n) { (weights[it] shl 21) or it.toLong() }
            order.sort()
            val leaf = IntArray(n) { (order[it] and 0x1FFFFF).toInt() }
            val nodeWeight = LongArray(2 * n)
            val parent = IntArray(2 * n)
            for (i in 0 until n) nodeWeight[i] = weights[leaf[i]]
            // Two queues: the sorted leaves 0 until n, and the internal nodes n until next.
            var li = 0
            var ni = n
            var next = n
            fun pick(): Int = if (li < n && (ni >= next || nodeWeight[li] <= nodeWeight[ni])) li++ else ni++
            while (next < 2 * n - 1) {
                val a = pick()
                val b = pick()
                nodeWeight[next] = nodeWeight[a] + nodeWeight[b]
                parent[a] = next
                parent[b] = next
                next++
            }
            val depth = IntArray(2 * n - 1)
            for (i in 2 * n - 3 downTo 0) depth[i] = depth[parent[i]] + 1
            val lengths = IntArray(n)
            var longest = 0
            for (i in 0 until n) {
                lengths[leaf[i]] = depth[i]
                if (depth[i] > longest) longest = depth[i]
            }
            if (longest <= 32) return lengths

            // Clamp to 32 bits and restore Kraft equality, then give the shortest codes to the heaviest phrases.
            val count = LongArray(33)
            for (l in lengths) count[minOf(l, 32)]++
            val full = 1L shl 32
            var kraft = 0L
            for (l in 1..32) kraft += count[l] shl (32 - l)
            while (kraft > full) {
                var l = 31
                while (count[l] == 0L) l--
                count[l]--
                count[l + 1]++
                kraft -= 1L shl (31 - l)
            }
            while (kraft < full) {
                val gap = full - kraft
                var l = 32
                while (count[l] == 0L || (1L shl (32 - l)) > gap) l--
                count[l]--
                count[l - 1]++
                kraft += 1L shl (32 - l)
            }
            var l = 1
            for (i in n - 1 downTo 0) {
                while (count[l] == 0L) l++
                count[l]--
                lengths[leaf[i]] = l
            }
            return lengths
        }

        fun ascii(s: String): ByteArray = ByteArray(s.length) { s[it].code.toByte() }
        fun u16(v: Int): ByteArray = byteArrayOf((v ushr 8).toByte(), v.toByte())
        fun u32(v: Int): ByteArray = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun u32le(v: Int): ByteArray = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
    }
}
