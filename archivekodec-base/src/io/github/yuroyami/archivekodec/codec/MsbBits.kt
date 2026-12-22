package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.util.readI32Le

/**
 * Bits read most significant first from [source]. Reading past the end fails with a message that
 * starts with [format], after [slack] bytes of zeros, for formats whose encoders stop early. The
 * bits sit in an Int, since JavaScript has no fast 64-bit integer.
 */
@ArchiveKodecSpi public class MsbBits(private val source: SourceBuffer, private val format: String, private val slack: Int = 0) {
    // The next `count` bits from the top down, and below them maybe some that follow, which fill() sets again.
    private var buffer = 0
    private var count = 0
    private var padding = 0

    /** The bits read so far, modulo 2^32: the difference of two values is a distance. */
    public var consumed: Int = 0
        private set

    /** Offset of the first byte with an unread bit. */
    public val byteOffset: Long get() = source.streamPosition + padding - (count + 7) / 8

    public fun fail(message: String): Nothing = throw ArchiveFormatException("$format: $message", byteOffset)

    /** Hold at least [MAX_PEEK] bits, unless the input ends first; [count] is at most 24. */
    private fun fill() {
        if (source.end - source.position >= 4) {
            val v = readI32Le(source.buffer, source.position)
            val word = (v shl 24) or ((v and 0xff00) shl 8) or ((v ushr 8) and 0xff00) or (v ushr 24)
            buffer = buffer or (word ushr count)
            val bytes = (32 - count) ushr 3
            source.position += bytes
            count += 8 * bytes
            return
        }
        while (count <= 24) {
            val b = source.read()
            if (b >= 0) buffer = buffer or (b shl (24 - count))
            else if (padding < slack) padding++
            else break
            count += 8
        }
    }

    /** The next [MAX_PEEK] bits at the top of an Int, then some more or zeros; zeros past the end. */
    public fun window(): Int {
        if (count < MAX_PEEK) fill()
        return buffer
    }

    /** Skip [n] bits, at most [MAX_PEEK]. */
    public fun drop(n: Int) {
        if (n > count) {
            fill()
            if (n > count) fail("compressed data ends early")
        }
        buffer = buffer shl n
        count -= n
        consumed += n
    }

    public fun bit(): Int {
        val value = window() ushr 31
        drop(1)
        return value
    }

    /** Read [n] bits, at most 32. */
    public fun read(n: Int): Int {
        if (n == 0) return 0
        if (n > 16) return (read(n - 16) shl 16) or read(16)
        val value = window() ushr (32 - n)
        drop(n)
        return value
    }

    /** Read one symbol of [code], which must hold the next bits. */
    public fun decode(code: MsbPrefixTable): Int {
        val entry = code.find(window())
        if (entry < 0) fail("invalid prefix code")
        drop(entry and MsbPrefixTable.LENGTH_MASK)
        return entry ushr MsbPrefixTable.LENGTH_BITS
    }

    /** Skip to the next byte boundary. */
    public fun alignToByte(): Unit = drop(count and 7)

    /** True if the input holds [n] more bits, without the zeros of [slack]. */
    public fun has(n: Int): Boolean =
        if (padding > 0) count - 8 * padding >= n else count >= n || source.ensure((n - count + 7) / 8)

    public companion object {
        /** The most bits that [window] promises and [drop] takes. */
        public const val MAX_PEEK: Int = 25
    }
}

/**
 * A canonical prefix code of up to [symbols] symbols and codes of up to [maxLength] bits, at most
 * 25, whose bits come most significant first: a direct table for codes of up to [rootBits] bits
 * and a search by length for longer ones.
 */
@ArchiveKodecSpi public class MsbPrefixTable(symbols: Int, private val maxLength: Int, rootBits: Int = 10) {
    private val rootBits = minOf(rootBits, maxLength)
    private val rootShift = 32 - this.rootBits
    private val table = IntArray(1 shl this.rootBits)
    private val counts = IntArray(maxLength + 1)
    private val firstCode = IntArray(maxLength + 1)
    private val firstIndex = IntArray(maxLength + 1)
    private val next = IntArray(maxLength + 1)
    private val sorted = IntArray(symbols)

    init { table.fill(-1) }

    /**
     * Take the code whose symbols have the [count] code lengths from [offset] in [lengths], 0 for
     * an unused symbol. Returns the number of codes of [maxLength] bits left over: 0 for a complete
     * code, and -1 for lengths that ask for too many, which leave a code without symbols.
     */
    public fun build(lengths: IntArray, offset: Int = 0, count: Int = lengths.size - offset): Int {
        counts.fill(0)
        table.fill(-1)
        for (i in offset until offset + count) counts[lengths[i]]++
        counts[0] = 0
        var left = 1
        for (l in 1..maxLength) {
            left = (left shl 1) - counts[l]
            if (left < 0) {
                counts.fill(0)
                return -1
            }
        }
        var code = 0
        var index = 0
        for (l in 1..maxLength) {
            firstCode[l] = code
            firstIndex[l] = index
            next[l] = index
            index += counts[l]
            code = (code + counts[l]) shl 1
        }
        for (s in 0 until count) {
            val l = lengths[offset + s]
            if (l != 0) sorted[next[l]++] = s
        }
        for (l in 1..rootBits) {
            for (k in 0 until counts[l]) set(sorted[firstIndex[l] + k], firstCode[l] + k, l)
        }
        return left
    }

    /** Give [symbol] the [code] of [length] bits, at most the root bits. Returns false if another code has its place. */
    public fun set(symbol: Int, code: Int, length: Int): Boolean {
        val start = (code and ((1 shl length) - 1)) shl (rootBits - length)
        val end = start + (1 shl (rootBits - length))
        for (i in start until end) if (table[i] != -1) return false
        table.fill((symbol shl LENGTH_BITS) or length, start, end)
        return true
    }

    /** Make every read return [symbol] and use no bits. */
    public fun single(symbol: Int) {
        counts.fill(0)
        table.fill(symbol shl LENGTH_BITS)
    }

    /**
     * The symbol whose code is at the top of [window], shifted left by [LENGTH_BITS], plus the
     * length of the code; -1 if no code is there.
     */
    public fun find(window: Int): Int {
        val entry = table[window ushr rootShift]
        if (entry >= 0) return entry
        for (l in rootBits + 1..maxLength) {
            val k = (window ushr (32 - l)) - firstCode[l]
            if (k >= 0 && k < counts[l]) return (sorted[firstIndex[l] + k] shl LENGTH_BITS) or l
        }
        return -1
    }

    public companion object {
        public const val LENGTH_BITS: Int = 5
        public const val LENGTH_MASK: Int = 31
    }
}
