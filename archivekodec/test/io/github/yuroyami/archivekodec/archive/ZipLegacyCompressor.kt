package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.checksum.Crc32

/**
 * Test-only compressors for ZIP's legacy methods, written from PKWARE APPNOTE 6.3.10 sections
 * 5.1 to 5.3, since no free tool writes them: Shrink (1), Reduce (2 to 5) and Implode (6) with
 * either window and either tree count. They exist to drive the decoders through their code
 * paths (Shrink's code-size steps, partial clears and the code being defined; every Reduce
 * factor and follower-set size; every Implode variant and the long-length byte), not to
 * compress well. Info-ZIP's `unzip -t` accepts the Shrink and Implode output, which is how
 * the decoders' reading is checked against a decoder other than their own; Reduce has no such
 * tool, so its decoder is checked against PKZIP 0.92's streams as well.
 */
internal object ZipLegacyCompressor {
    /** Bits least significant first, as every legacy method writes them. */
    private class Bits {
        private val out = ArrayList<Byte>()
        private var acc = 0L
        private var count = 0
        fun write(value: Int, n: Int) {
            acc = acc or ((value.toLong() and ((1L shl n) - 1)) shl count)
            count += n
            while (count >= 8) {
                out.add(acc.toByte())
                acc = acc ushr 8
                count -= 8
            }
        }
        fun bytes(): ByteArray {
            if (count > 0) out.add(acc.toByte())
            count = 0
            acc = 0
            return out.toByteArray()
        }
    }

    /**
     * Shrink [data]. The code size steps up (256 then 1) when a code needs more bits; when no code
     * is free, 256 then 2 clears the leaves, as PKZIP does. [clearEvery] also clears after that
     * many new codes, which the note allows at any time.
     */
    fun shrink(data: ByteArray, clearEvery: Int = Int.MAX_VALUE): ByteArray {
        val bits = Bits()
        if (data.isEmpty()) return bits.bytes()
        val parent = IntArray(8192) { -1 }
        val suffix = IntArray(8192)
        val codes = HashMap<Int, Int>()
        var size = 9
        var added = 0
        // The lowest free code: codes are only freed by a clear, which starts the search over.
        var lowest = 257
        fun emit(code: Int) {
            while (code >= (1 shl size)) {
                bits.write(256, size)
                bits.write(1, size)
                size++
            }
            bits.write(code, size)
        }
        fun clear() {
            bits.write(256, size)
            bits.write(2, size)
            val isParent = BooleanArray(8192)
            for (c in 257 until 8192) if (parent[c] >= 257) isParent[parent[c]] = true
            for (c in 257 until 8192) if (parent[c] != -1 && !isParent[c]) {
                codes.remove((parent[c] shl 8) or suffix[c])
                parent[c] = -1
            }
            lowest = 257
        }
        fun free(): Int {
            while (lowest < 8192 && parent[lowest] != -1) lowest++
            return if (lowest < 8192) lowest else -1
        }
        var current = data[0].toInt() and 0xFF
        for (i in 1 until data.size) {
            val b = data[i].toInt() and 0xFF
            val found = codes[(current shl 8) or b]
            if (found != null) {
                current = found
                continue
            }
            emit(current)
            if (added >= clearEvery) {
                clear()
                added = 0
            }
            var code = free()
            if (code < 0) {
                clear()
                code = free()
            }
            if (code >= 0) {
                // A code whose prefix a clear has just freed is kept anyway, as PKZIP keeps it.
                codes[(current shl 8) or b] = code
                parent[code] = current
                suffix[code] = b
                added++
            }
            current = b
        }
        emit(current)
        return bits.bytes()
    }

    /** One match or literal of the LZ77 stage: [length] 0 for the literal [value]. */
    private class Token(val length: Int, val distance: Int, val value: Int)

    /** Greedy LZ77 over [data], matches of [minimum] to [maximum] bytes reaching up to [window] back. */
    private fun parse(data: ByteArray, minimum: Int, maximum: Int, window: Int, accept: (Int, Int) -> Boolean = { _, _ -> true }): List<Token> {
        val tokens = ArrayList<Token>()
        val heads = HashMap<Int, ArrayList<Int>>()
        fun key(i: Int) = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
        var i = 0
        fun index(at: Int) { if (at + 1 < data.size) heads.getOrPut(key(at)) { ArrayList() }.add(at) }
        while (i < data.size) {
            var bestLength = 0
            var bestDistance = 0
            if (i + 1 < data.size) {
                val candidates = heads[key(i)]
                if (candidates != null) {
                    var tried = 0
                    for (k in candidates.indices.reversed()) {
                        val from = candidates[k]
                        val distance = i - from
                        if (distance > window || ++tried > 64) break
                        var n = 0
                        while (n < maximum && i + n < data.size && data[from + n] == data[i + n]) n++
                        if (n > bestLength && n >= minimum && accept(n, distance)) {
                            bestLength = n
                            bestDistance = distance
                        }
                    }
                }
            }
            if (bestLength >= minimum) {
                tokens.add(Token(bestLength, bestDistance, 0))
                repeat(bestLength) { index(i++) }
            } else {
                tokens.add(Token(0, 0, data[i].toInt() and 0xFF))
                index(i++)
            }
        }
        return tokens
    }

    /**
     * Reduce [data] with compression [factor] 1 to 4 (ZIP method factor + 1). [followers] caps
     * each follower set, 0 to 32, so small caps reach every index width.
     */
    fun reduce(data: ByteArray, factor: Int, followers: Int = 32): ByteArray {
        require(factor in 1..4 && followers in 0..32)
        val lengthBits = 8 - factor
        val lengthMask = (1 shl lengthBits) - 1
        val maxLength = lengthMask + 255 + 3
        val maxDistance = 1 shl (8 + factor)
        // A pair with V = 0 would read as a literal DLE: length 3 needs a distance past 256.
        val tokens = parse(data, 3, maxLength, maxDistance) { n, d -> !(n == 3 && d <= 256) }
        // The first stage: bytes, DLE escapes and distance-length pairs.
        val stage = ArrayList<Int>()
        for (t in tokens) {
            if (t.length == 0) {
                stage.add(t.value)
                if (t.value == 144) stage.add(0)
                continue
            }
            val high = (t.distance - 1) ushr 8
            val coded = t.length - 3
            stage.add(144)
            stage.add((high shl lengthBits) or minOf(coded, lengthMask))
            if (coded >= lengthMask) stage.add(coded - lengthMask)
            stage.add((t.distance - 1) and 0xFF)
        }
        // Follower sets: the most frequent followers of each byte in the first stage's output.
        val pairs = Array(256) { IntArray(256) }
        var previous = 0
        for (b in stage) {
            pairs[previous][b]++
            previous = b
        }
        val sets = Array(256) { p ->
            (0 until 256).filter { pairs[p][it] > 0 }.sortedByDescending { pairs[p][it] }.take(followers).toIntArray()
        }
        val bits = Bits()
        for (p in 255 downTo 0) {
            bits.write(sets[p].size, 6)
            for (b in sets[p]) bits.write(b, 8)
        }
        previous = 0
        for (b in stage) {
            val set = sets[previous]
            if (set.isEmpty()) {
                bits.write(b, 8)
            } else {
                val index = set.indexOf(b)
                if (index < 0) {
                    bits.write(1, 1)
                    bits.write(b, 8)
                } else {
                    bits.write(0, 1)
                    bits.write(index, indexBits(set.size))
                }
            }
            previous = b
        }
        return bits.bytes()
    }

    private fun indexBits(n: Int): Int = when {
        n > 16 -> 5
        n > 8 -> 4
        n > 4 -> 3
        n > 2 -> 2
        else -> 1
    }

    /** Implode [data]: [largeWindow] is flag bit 1 (8 KiB), [literalTree] flag bit 2. */
    fun implode(data: ByteArray, largeWindow: Boolean, literalTree: Boolean): ByteArray {
        val minimum = if (literalTree) 3 else 2
        val lowBits = if (largeWindow) 7 else 6
        val tokens = parse(data, minimum, minimum + 63 + 255, if (largeWindow) 8192 else 4096)
        val literalCounts = IntArray(256)
        val lengthCounts = IntArray(64)
        val distanceCounts = IntArray(64)
        for (t in tokens) {
            if (t.length == 0) literalCounts[t.value]++ else {
                lengthCounts[minOf(t.length - minimum, 63)]++
                distanceCounts[(t.distance - 1) ushr lowBits]++
            }
        }
        val bits = Bits()
        val literals = if (literalTree) Code(literalCounts).also { it.write(bits) } else null
        val lengths = Code(lengthCounts).also { it.write(bits) }
        val distances = Code(distanceCounts).also { it.write(bits) }
        for (t in tokens) {
            if (t.length == 0) {
                bits.write(1, 1)
                if (literals != null) literals.put(bits, t.value) else bits.write(t.value, 8)
                continue
            }
            bits.write(0, 1)
            bits.write((t.distance - 1) and ((1 shl lowBits) - 1), lowBits)
            distances.put(bits, (t.distance - 1) ushr lowBits)
            val coded = t.length - minimum
            lengths.put(bits, minOf(coded, 63))
            if (coded >= 63) bits.write(coded - 63, 8)
        }
        return bits.bytes()
    }

    /** A complete Shannon-Fano code over every symbol, from Huffman lengths of at most 16 bits. */
    private class Code(counts: IntArray) {
        val lengths: IntArray = lengthsOf(counts)
        private val codes = IntArray(lengths.size)

        init {
            // APPNOTE 5.3.8: sort by length, ties in symbol order; from the last up, each code
            // is the next one's plus the next one's step; then the bits are reversed.
            val order = lengths.indices.sortedWith(compareBy({ lengths[it] }, { it }))
            var code = 0
            var step = 0
            var last = 0
            for (i in order.indices.reversed()) {
                code += step
                val length = lengths[order[i]]
                if (length != last) {
                    last = length
                    step = 1 shl (16 - length)
                }
                codes[order[i]] = code
            }
            for (s in codes.indices) {
                val length = lengths[s]
                val top = codes[s] ushr (16 - length)
                var reversed = 0
                for (b in 0 until length) if (top and (1 shl b) != 0) reversed = reversed or (1 shl (length - 1 - b))
                codes[s] = reversed
            }
        }

        fun put(bits: Bits, symbol: Int) = bits.write(codes[symbol], lengths[symbol])

        /** The lengths as runs of at most 16, a byte each, after a byte of their number less one. */
        fun write(bits: Bits) {
            val runs = ArrayList<Int>()
            var i = 0
            while (i < lengths.size) {
                var n = 1
                while (n < 16 && i + n < lengths.size && lengths[i + n] == lengths[i]) n++
                runs.add(((n - 1) shl 4) or (lengths[i] - 1))
                i += n
            }
            bits.write(runs.size - 1, 8)
            for (r in runs) bits.write(r, 8)
        }

        private companion object {
            /** Huffman code lengths of [counts] plus one each, halving the counts until none passes 16. */
            fun lengthsOf(counts: IntArray): IntArray {
                var weights = LongArray(counts.size) { counts[it] + 1L }
                while (true) {
                    val lengths = huffman(weights)
                    if (lengths.max() <= 16) return lengths
                    weights = LongArray(weights.size) { (weights[it] + 1) / 2 }
                }
            }

            fun huffman(weights: LongArray): IntArray {
                val n = weights.size
                val parent = IntArray(2 * n - 1)
                val weight = LongArray(2 * n - 1).also { weights.copyInto(it) }
                val alive = ArrayList<Int>((0 until n).toList())
                var next = n
                while (alive.size > 1) {
                    alive.sortWith(compareBy({ weight[it] }, { it }))
                    val a = alive.removeAt(0)
                    val b = alive.removeAt(0)
                    weight[next] = weight[a] + weight[b]
                    parent[a] = next
                    parent[b] = next
                    alive.add(next++)
                }
                return IntArray(n) { s ->
                    var depth = 0
                    var at = s
                    while (at != next - 1) { at = parent[at]; depth++ }
                    depth
                }
            }
        }
    }

    /**
     * A one-entry ZIP of [payload] made by [method] with general purpose [flags], for [data],
     * declaring [size] bytes; version needed 1.0, as PKZIP 1.x wrote.
     */
    fun zip(name: String, method: Int, flags: Int, payload: ByteArray, data: ByteArray, size: Int = data.size): ByteArray {
        val out = ArrayList<Byte>()
        fun u16(v: Int) { out.add(v.toByte()); out.add((v ushr 8).toByte()) }
        fun u32(v: Long) { for (i in 0 until 4) out.add((v ushr (8 * i)).toByte()) }
        fun bytes(b: ByteArray) { for (x in b) out.add(x) }
        val n = name.encodeToByteArray()
        val crc = Crc32.of(data)
        u32(0x04034b50); u16(10); u16(flags); u16(method); u16(0); u16(0x21); u32(crc)
        u32(payload.size.toLong()); u32(size.toLong()); u16(n.size); u16(0)
        bytes(n); bytes(payload)
        val directory = out.size
        u32(0x02014b50); u16(10); u16(10); u16(flags); u16(method); u16(0); u16(0x21); u32(crc)
        u32(payload.size.toLong()); u32(size.toLong()); u16(n.size); u16(0); u16(0); u16(0); u16(0); u32(0); u32(0)
        bytes(n)
        val directorySize = out.size - directory
        u32(0x06054b50); u16(0); u16(0); u16(1); u16(1); u32(directorySize.toLong()); u32(directory.toLong()); u16(0)
        return out.toByteArray()
    }
}
