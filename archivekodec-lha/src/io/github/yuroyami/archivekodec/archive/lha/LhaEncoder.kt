package io.github.yuroyami.archivekodec.archive.lha

import io.github.yuroyami.archivekodec.codec.huffman.LengthLimitedHuffman
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * The `-lh5-`, `-lh6-` and `-lh7-` encoder: LZ77 over a window of 2^[dictBits] bytes (13, 15 or
 * 16), found by hash chains with one step of lazy matching, then coded in blocks of static
 * Huffman codes, as [LhNew] reads them: each block's symbol count, the code-length code, the
 * literal and length code (run-length coded through the code-length code), the offset code, then
 * the symbols. Written from the format as Lhasa's decoder reads it; Lhasa has no encoder.
 */
internal class LhaEncoder(private val dictBits: Int) {
    private val window = 1 shl dictBits
    private val mask = window - 1
    private val np = dictBits + 1
    private val pbit = if (dictBits <= 13) 4 else 5
    private val head = IntArray(1 shl HASH_BITS)
    private val previous = IntArray(window)
    private val codes = IntArray(BLOCK)
    private val distances = IntArray(BLOCK)
    private var count = 0
    private val out = BitOut()
    private val workspace = LengthLimitedHuffman.Workspace()
    private var data = ByteArray(0)
    private var matchLength = 0
    private var matchDistance = 0

    /** Encode [input] whole and return the member's compressed bytes. */
    fun encode(input: ByteArray): ByteArray {
        data = input
        head.fill(-1)
        count = 0
        val n = input.size
        var p = 0
        var pending = false
        var pendingLength = 0
        var pendingDistance = 0
        while (p < n) {
            find(p, n)
            insert(p, n)
            if (pending) {
                if (matchLength > pendingLength) {
                    // The match one byte on is longer: the byte before it goes as a literal.
                    literal(input[p - 1].toInt() and 0xFF)
                    pendingLength = matchLength
                    pendingDistance = matchDistance
                    p++
                } else {
                    match(pendingLength, pendingDistance)
                    val end = p - 1 + pendingLength
                    for (q in p + 1 until end) insert(q, n)
                    p = end
                    pending = false
                }
            } else if (matchLength >= MIN_MATCH) {
                if (matchLength >= NICE) {
                    match(matchLength, matchDistance)
                    val end = p + matchLength
                    for (q in p + 1 until end) insert(q, n)
                    p = end
                } else {
                    pending = true
                    pendingLength = matchLength
                    pendingDistance = matchDistance
                    p++
                }
            } else {
                literal(input[p].toInt() and 0xFF)
                p++
            }
        }
        if (pending) match(pendingLength, pendingDistance)
        if (count > 0) block()
        data = ByteArray(0)
        return out.finish()
    }

    private fun hash(p: Int): Int {
        val d = data
        val v = (d[p].toInt() and 0xFF) or ((d[p + 1].toInt() and 0xFF) shl 8) or ((d[p + 2].toInt() and 0xFF) shl 16)
        return (v * -0x61c88647) ushr (32 - HASH_BITS)
    }

    private fun insert(p: Int, n: Int) {
        if (p + 2 >= n) return
        val h = hash(p)
        previous[p and mask] = head[h]
        head[h] = p
    }

    /** The longest match at [p] (before [p] is inserted) into [matchLength] and [matchDistance]. */
    private fun find(p: Int, n: Int) {
        matchLength = 0
        val limit = minOf(MAX_MATCH, n - p)
        if (limit < MIN_MATCH) return
        val d = data
        var best = MIN_MATCH - 1
        var candidate = head[hash(p)]
        var left = DEPTH
        while (candidate >= 0 && left-- > 0) {
            val distance = p - candidate
            if (distance > window) break
            if (d[candidate + best] == d[p + best] && d[candidate] == d[p] && d[candidate + 1] == d[p + 1]) {
                var l = 2
                while (l < limit && d[candidate + l] == d[p + l]) l++
                if (l > best) {
                    best = l
                    matchLength = l
                    matchDistance = distance
                    if (l == limit) break
                }
            }
            candidate = previous[candidate and mask]
        }
        // A three-byte match far back costs more than its literals.
        if (matchLength == MIN_MATCH && matchDistance > FAR) matchLength = 0
    }

    private fun literal(b: Int) {
        codes[count] = b
        distances[count] = 0
        if (++count == BLOCK) block()
    }

    private fun match(length: Int, distance: Int) {
        codes[count] = 256 + length - MIN_MATCH
        distances[count] = distance - 1
        if (++count == BLOCK) block()
    }

    // ---- Blocks ----

    private fun block() {
        val codeFreq = IntArray(NC)
        val offsetFreq = IntArray(np)
        for (i in 0 until count) {
            val c = codes[i]
            codeFreq[c]++
            if (c >= 256) offsetFreq[bitLength(distances[i])]++
        }
        out.bits(count, 16)

        val codeLengths = lengths(codeFreq)
        val codeSingle = single(codeFreq)
        if (codeSingle >= 0) {
            out.bits(0, TBIT)
            out.bits(0, TBIT)
            out.bits(0, CBIT)
            out.bits(codeSingle, CBIT)
        } else {
            val tempFreq = IntArray(NT)
            val n = used(codeLengths)
            walk(codeLengths, n) { symbol, _, _ -> tempFreq[symbol]++ }
            val tempLengths = lengths(tempFreq)
            val tempCodes = canonical(tempLengths)
            writeTemp(tempFreq, tempLengths)
            out.bits(n, CBIT)
            walk(codeLengths, n) { symbol, extra, extraBits ->
                out.bits(tempCodes[symbol], tempLengths[symbol])
                if (extraBits > 0) out.bits(extra, extraBits)
            }
        }
        val codeCodes = canonical(codeLengths)

        val offsetLengths = lengths(offsetFreq)
        val offsetSingle = single(offsetFreq)
        if (offsetSingle >= 0 || offsetFreq.all { it == 0 }) {
            out.bits(0, pbit)
            out.bits(maxOf(offsetSingle, 0), pbit)
        } else {
            val n = used(offsetLengths)
            out.bits(n, pbit)
            for (i in 0 until n) length(offsetLengths[i])
        }
        val offsetCodes = canonical(offsetLengths)

        for (i in 0 until count) {
            val c = codes[i]
            out.bits(codeCodes[c], codeLengths[c])
            if (c >= 256) {
                val v = distances[i]
                val bits = bitLength(v)
                out.bits(offsetCodes[bits], offsetLengths[bits])
                if (bits > 1) out.bits(v and ((1 shl (bits - 1)) - 1), bits - 1)
            }
        }
        count = 0
    }

    /** Code lengths for [freq]: none for an unused alphabet, and none for a single symbol, which the block writes alone. */
    private fun lengths(freq: IntArray): IntArray =
        if (freq.count { it > 0 } < 2) IntArray(freq.size) else LengthLimitedHuffman.codeLengths(freq, MAX_LENGTH, workspace)

    private fun single(freq: IntArray): Int {
        var symbol = -1
        for (i in freq.indices) {
            if (freq[i] > 0) {
                if (symbol >= 0) return -1
                symbol = i
            }
        }
        return symbol
    }

    private fun used(lengths: IntArray): Int {
        var n = lengths.size
        while (n > 0 && lengths[n - 1] == 0) n--
        return n
    }

    /** The code-length code: its count, the lengths, and after the third the count of zeros that follow it (0 to 3). */
    private fun writeTemp(freq: IntArray, lengths: IntArray) {
        val symbol = single(freq)
        if (symbol >= 0) {
            out.bits(0, TBIT)
            out.bits(symbol, TBIT)
            return
        }
        val n = used(lengths)
        out.bits(n, TBIT)
        var i = 0
        while (i < n) {
            length(lengths[i])
            if (i == 2) {
                var zeros = 0
                while (zeros < 3 && i + 1 + zeros < n && lengths[i + 1 + zeros] == 0) zeros++
                out.bits(zeros, 2)
                i += zeros
            }
            i++
        }
    }

    /** A code length: three bits, or 7 and then one 1 bit for each length past 7, ended by a 0. */
    private fun length(l: Int) {
        if (l < 7) {
            out.bits(l, 3)
        } else {
            out.bits(7, 3)
            repeat(l - 7) { out.bits(1, 1) }
            out.bits(0, 1)
        }
    }

    /**
     * The literal and length code's lengths as code-length symbols: a length L as L + 2, and runs
     * of zeros as 0 (one), 1 and four bits (3 to 18) or 2 and nine bits (20 to 531).
     */
    private inline fun walk(lengths: IntArray, n: Int, emit: (symbol: Int, extra: Int, extraBits: Int) -> Unit) {
        var i = 0
        while (i < n) {
            val l = lengths[i++]
            if (l != 0) {
                emit(l + 2, 0, 0)
                continue
            }
            var run = 1
            while (i < n && lengths[i] == 0) { i++; run++ }
            when {
                run <= 2 -> repeat(run) { emit(0, 0, 0) }
                run <= 18 -> emit(1, run - 3, 4)
                run == 19 -> { emit(0, 0, 0); emit(1, 15, 4) }
                else -> emit(2, run - 20, CBIT)
            }
        }
    }

    /** Canonical codes for [lengths], shorter codes first and each length in symbol order, as [LhaTree.build] reads them. */
    private fun canonical(lengths: IntArray): IntArray {
        val perLength = IntArray(MAX_LENGTH + 2)
        for (l in lengths) if (l > 0) perLength[l]++
        val next = IntArray(MAX_LENGTH + 2)
        var code = 0
        for (l in 1..MAX_LENGTH) {
            code = (code + perLength[l - 1]) shl 1
            next[l] = code
        }
        return IntArray(lengths.size) { i -> if (lengths[i] == 0) 0 else next[lengths[i]]++ }
    }

    private fun bitLength(v: Int): Int = 32 - v.countLeadingZeroBits()

    /** Most significant bit first, as LHA reads its bits. */
    private class BitOut {
        private val bytes = ByteArrayBuilder(16 * 1024)
        private var acc = 0L
        private var n = 0

        fun bits(value: Int, count: Int) {
            if (count == 0) return
            acc = (acc shl count) or (value.toLong() and ((1L shl count) - 1))
            n += count
            while (n >= 8) {
                n -= 8
                bytes.append((acc ushr n).toByte())
            }
            acc = acc and ((1L shl n) - 1)
        }

        fun finish(): ByteArray {
            if (n > 0) bits(0, 8 - n)
            return bytes.takeByteArray()
        }
    }

    companion object {
        private const val NC = 510
        private const val NT = 19
        private const val TBIT = 5
        private const val CBIT = 9
        private const val MIN_MATCH = 3
        private const val MAX_MATCH = 256
        private const val NICE = 256
        private const val DEPTH = 128
        private const val FAR = 4096
        private const val HASH_BITS = 15
        private const val MAX_LENGTH = 15
        private const val BLOCK = 16 * 1024

        /** The encoder's working memory for a window of 2^[dictBits] bytes, past the member's own bytes and its output. */
        fun memory(dictBits: Int): Long = 4L * ((1 shl HASH_BITS) + (1 shl dictBits) + 2 * BLOCK)
    }
}
