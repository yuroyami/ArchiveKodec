/*
 * Ported from Apple's LZFSE reference implementation (https://github.com/lzfse/lzfse,
 * lzvn_encode_base.c). Copyright (c) 2015-2016, Apple Inc. All rights reserved.
 * BSD 3-Clause license; the full notice is in LzfseDecoder.kt and the NOTICE file.
 */
package io.github.yuroyami.archivekodec.codec.lzfse

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.EncoderSession

/**
 * The LZVN encoder of Apple's lzfse (`lzvn_encode_buffer` with room to spare): a 4-way hash of
 * 3-byte prefixes, the previous distance tried too, one match kept pending so an overlapping
 * better one can replace it. The stream ends with the end-of-stream opcode and 7 zero bytes.
 */
internal class LzvnEncoder private constructor(private val src: ByteArray, private val out: LzfseOut) : WindowEncoder {
    private val tableIndex = IntArray(HASH_VALUES * 4)
    private val tableValue = IntArray(HASH_VALUES * 4)
    private var srcEnd = 0
    private var at = 0
    private var started = false
    private var srcLiteral = 0
    private var dPrev = 0
    private val pending = Match()
    private val incoming = Match()
    private val candidate = Match()

    private class Match {
        var mBegin = 0
        var mEnd = 0
        var k = 0
        var m = 0
        var d = 0

        fun clear() { mBegin = 0; mEnd = 0; k = 0; m = 0; d = 0 }

        fun set(o: Match) { mBegin = o.mBegin; mEnd = o.mEnd; k = o.k; m = o.m; d = o.d }

        /** `UPDATE`: take [c] if it saves more, or as much and reaches 2 bytes further. */
        fun update(c: Match) {
            if (c.k > k || (c.k == k && c.mEnd > mEnd + 1)) set(c)
        }
    }

    override fun finish(end: Int) {
        if (end >= MIN_SRC_SIZE) encode(end, end - MIN_MARGIN)
        emitLiteral(end - srcLiteral)
        out.u8(0x06)
        out.zeros(7)
    }

    // One byte more than the longest distance, since a match grows backward while a byte is before it.
    override val keepFrom: Int get() = maxOf(0, minOf(srcLiteral, at) - MAX_DISTANCE - 1)

    override fun slide(by: Int) {
        at -= by
        srcLiteral -= by
        pending.mBegin -= by
        pending.mEnd -= by
        // Positions this old are out of reach whatever they are.
        for (i in tableIndex.indices) tableIndex[i] = maxOf(-MAX_DISTANCE - 1, tableIndex[i] - by)
    }

    override fun encode(end: Int, until: Int) {
        srcEnd = end
        if (!started) {
            started = true
            tableValue.fill(load4(0))
        }
        var current = at
        while (current < until) {
            val vi = load4(current)
            val line = hash3i(vi) * 4
            val i0 = tableIndex[line]; val i1 = tableIndex[line + 1]; val i2 = tableIndex[line + 2]; val i3 = tableIndex[line + 3]
            val v0 = tableValue[line]; val v1 = tableValue[line + 1]; val v2 = tableValue[line + 2]; val v3 = tableValue[line + 3]
            if (current >= srcLiteral) step(current, vi, i0, v0, i1, v1, i2, v2, i3, v3)
            tableIndex[line] = current; tableIndex[line + 1] = i0; tableIndex[line + 2] = i1; tableIndex[line + 3] = i2
            tableValue[line] = vi; tableValue[line + 1] = v0; tableValue[line + 2] = v1; tableValue[line + 3] = v2
            current++
        }
        at = current
    }

    private fun step(current: Int, vi: Int, i0: Int, v0: Int, i1: Int, v1: Int, i2: Int, v2: Int, i3: Int, v3: Int) {
        incoming.clear()
        checkCandidate(i0, trailingZeroBytes(v0 xor vi), current)
        checkCandidate(i1, trailingZeroBytes(v1 xor vi), current)
        checkCandidate(i2, trailingZeroBytes(v2 xor vi), current)
        checkCandidate(i3, trailingZeroBytes(v3 xor vi), current)
        if (dPrev != 0) {
            val m0 = current - dPrev
            if (findMatch(m0, current, trailingZeroBytes(load4(current) xor load4(m0)), candidate)) {
                candidate.k = candidate.m - 1
                incoming.update(candidate)
            }
        }
        if (incoming.m == 0) {
            if (current - srcLiteral >= MAX_LITERAL_BACKLOG) {
                if (pending.m != 0) {
                    emitMatch(pending)
                    pending.clear()
                } else {
                    emitLiteral(271)
                }
            }
            return
        }
        if (pending.m == 0) {
            pending.set(incoming)
        } else if (pending.mEnd <= incoming.mBegin) {
            emitMatch(pending)
            pending.set(incoming)
        } else {
            if (incoming.k > pending.k) pending.set(incoming)
            emitMatch(pending)
            pending.clear()
        }
    }

    private fun checkCandidate(ik: Int, nk: Int, current: Int) {
        if (findMatch(ik, current, nk, candidate)) incoming.update(candidate)
    }

    /** `lzvn_find_matchN`: [n0] bytes are known to match at [mBegin0] and [m0Begin0]. */
    private fun findMatch(m0Begin0: Int, mBegin0: Int, n0: Int, match: Match): Boolean {
        if (n0 < 3) return false
        val d = mBegin0 - m0Begin0
        if (d <= 0 || d > MAX_DISTANCE) return false
        var n = n0
        var mEnd = mBegin0 + n
        while (n == 4 && mEnd + 4 < srcEnd) {
            n = trailingZeroBytes(load4(mEnd) xor load4(mEnd - d))
            mEnd += n
        }
        var m0Begin = m0Begin0
        var mBegin = mBegin0
        while (m0Begin > 0 && mBegin > srcLiteral && src[mBegin - 1] == src[m0Begin - 1]) {
            m0Begin--
            mBegin--
        }
        val m = mEnd - mBegin
        match.mBegin = mBegin
        match.mEnd = mEnd
        match.k = m - if (d < 0x600) 2 else 3
        match.m = m
        match.d = d
        return true
    }

    private fun emitMatch(match: Match) {
        emit(srcLiteral, match.mBegin - srcLiteral, match.m, match.d)
        dPrev = match.d
        srcLiteral = match.mEnd
    }

    private fun emitLiteral(n: Int) {
        var p = srcLiteral
        var l = n
        while (l > 15) {
            val x = minOf(l, 271)
            out.u8(0xE0)
            out.u8(x - 16)
            out.bytes(src, p, p + x)
            p += x
            l -= x
        }
        if (l > 0) {
            out.u8(0xE0 + l)
            out.bytes(src, p, p + l)
        }
        srcLiteral += n
    }

    /** `emit`: the literals before a match, then the match of [m0] bytes at distance [d]. */
    private fun emit(p0: Int, l0: Int, m0: Int, d: Int) {
        var p = p0
        var l = l0
        var m = m0
        while (l > 15) {
            val x = minOf(l, 271)
            out.u8(0xE0)
            out.u8(x - 16)
            out.bytes(src, p, p + x)
            p += x
            l -= x
        }
        if (l > 3) {
            out.u8(0xE0 + l)
            out.bytes(src, p, p + l)
            p += l
            l = 0
        }
        var x = minOf(m, 10 - 2 * l)
        m -= x
        x -= 3
        when {
            d == dPrev -> out.u8(if (l == 0) 0xF0 + x + 3 else (l shl 6) + (x shl 3) + 6)
            d < 2048 - 2 * 256 -> {
                out.u8((d shr 8) + (l shl 6) + (x shl 3))
                out.u8(d)
            }
            d >= (1 shl 14) || m == 0 || (x + 3) + m > 34 -> {
                out.u8((l shl 6) + (x shl 3) + 7)
                out.u16(d)
            }
            else -> {
                x += m
                m = 0
                out.u8(0xA0 + (x shr 2) + (l shl 3))
                out.u16((d shl 2) or (x and 3))
            }
        }
        out.bytes(src, p, p + l)
        while (m > 15) {
            val y = minOf(m, 271)
            out.u8(0xF0)
            out.u8(y - 16)
            m -= y
        }
        if (m > 0) out.u8(0xF0 + m)
    }

    private fun load4(p: Int): Int = LzfseEncoder.load4(src, p)

    companion object {
        const val HASH_BITS = 14
        const val HASH_VALUES = 1 shl HASH_BITS
        const val MAX_DISTANCE = 0xFFFF
        const val MIN_MARGIN = 8
        const val MAX_LITERAL_BACKLOG = 400
        const val MIN_SRC_SIZE = 8

        /** The hash table. */
        const val MEMORY = HASH_VALUES * 4 * 8L

        /** [data] as one raw LZVN stream. */
        fun encode(data: ByteArray): ByteArray {
            val out = LzfseOut(maxOf(64, data.size + data.size / 8 + 32))
            LzvnEncoder(data, out).finish(data.size)
            return out.toByteArray()
        }

        /** The window a session keeps, and what it needs past a position. */
        private const val WINDOW = 1 shl 19
        private const val LOOKAHEAD = 1 shl 16

        /** A streaming [encode]. A match that runs past the lookahead is written in parts. */
        fun session(sink: ByteSink): EncoderSession = WindowSession(sink, WINDOW, LOOKAHEAD, ::encode) { window, out -> LzvnEncoder(window, out) }

        private fun hash3i(i: Int): Int = (((i and 0xFFFFFF) * (1 + (1 shl 6) + (1 shl 12))) ushr 12) and (HASH_VALUES - 1)

        private fun trailingZeroBytes(x: Int): Int = if (x == 0) 4 else x.countTrailingZeroBits() shr 3
    }
}
