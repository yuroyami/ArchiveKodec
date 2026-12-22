package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.util.readI32Le

/**
 * LSB-first bit reader over [source]; reading past the end fails. It keeps its bits in an Int,
 * since JavaScript has no fast 64-bit integer.
 */
internal class BrotliBits(private val source: SourceBuffer) {
    /** The next [count] bits, and above them maybe some that follow, which [fill] sets again. */
    private var buffer = 0
    private var count = 0

    /** Offset of the next unread byte, for error reports and the ratio limit. */
    val offset: Long get() = source.streamPosition - count / 8

    fun fail(message: String): Nothing = throw ArchiveFormatException("brotli: $message", offset)

    /** Hold at least [MAX_PEEK] bits, unless the input ends first; [count] is at most 24. */
    private fun fill() {
        if (source.end - source.position >= 4) {
            buffer = buffer or (readI32Le(source.buffer, source.position) shl count)
            val bytes = (32 - count) ushr 3
            source.position += bytes
            count += 8 * bytes
            return
        }
        while (count <= 24) {
            val b = source.read()
            if (b < 0) break
            buffer = buffer or (b shl count)
            count += 8
        }
    }

    /** The next bits, zero-padded past the end of input: at least [MAX_PEEK] of them, with more above. */
    fun window(): Int {
        if (count < MAX_PEEK) fill()
        return buffer
    }

    /** The next [n] bits, at most [MAX_PEEK], zero-padded past the end of input. */
    fun peek(n: Int): Int = window() and ((1 shl n) - 1)

    fun drop(n: Int) {
        if (n > count) {
            fill()
            if (n > count) fail("truncated stream")
        }
        buffer = buffer ushr n
        count -= n
    }

    /** Read [n] bits, at most 32. */
    fun read(n: Int): Int {
        if (n > 16) return read(16) or (read(n - 16) shl 16)
        val value = peek(n)
        drop(n)
        return value
    }

    /** Skip to the next byte boundary; the skipped bits must be zero. */
    fun alignToByte() {
        val pad = count and 7
        if (read(pad) != 0) fail("nonzero padding bits")
    }

    /** After [alignToByte], hand the next [length] bytes to [into], in pieces. */
    fun bytes(length: Int, into: (ByteArray, Int, Int) -> Unit) {
        check(count and 7 == 0)
        var left = length
        val piece = ByteArray(1)
        while (left > 0 && count > 0) {
            piece[0] = buffer.toByte()
            buffer = buffer ushr 8
            count -= 8
            into(piece, 0, 1)
            left--
        }
        if (left == 0) return
        // What is above the last bit is of bytes that the caller gets now.
        buffer = 0
        while (left > 0) {
            if (!source.ensure(1)) fail("truncated stream")
            val n = minOf(left, source.available)
            into(source.buffer, source.position, n)
            source.position += n
            left -= n
        }
    }

    val atEnd: Boolean get() = count == 0 && source.atEnd()

    companion object {
        const val MAX_PEEK = 25
    }
}

/**
 * A canonical prefix code as a two-level lookup table. Entries hold (length shl 16) or
 * symbol; a negative root entry points at a second-level table as -((offset shl 4) or bits).
 */
internal class BrotliPrefixCode private constructor(private val rootBits: Int, private val table: IntArray) {
    private val rootMask = (1 shl rootBits) - 1

    fun decode(bits: BrotliBits): Int {
        val window = bits.window()
        var entry = table[window and rootMask]
        if (entry < 0) {
            val pointer = -entry
            entry = table[(pointer ushr 4) + ((window ushr rootBits) and ((1 shl (pointer and 15)) - 1))]
        }
        bits.drop(entry ushr 16)
        return entry and 0xFFFF
    }

    companion object {
        private const val MAX_LENGTH = 15

        /** A code with one symbol, which takes no bits. */
        fun single(symbol: Int) = BrotliPrefixCode(0, intArrayOf(symbol))

        /** Build from code [lengths], which must form a complete code or name one symbol. */
        fun build(lengths: IntArray, size: Int = lengths.size): BrotliPrefixCode {
            val counts = IntArray(MAX_LENGTH + 1)
            var used = 0
            var only = 0
            for (symbol in 0 until size) {
                val length = lengths[symbol]
                if (length != 0) { counts[length]++; used++; only = symbol }
            }
            if (used == 1) return single(only)
            var longest = MAX_LENGTH
            while (longest > 0 && counts[longest] == 0) longest--
            val rootBits = minOf(8, longest)
            val rootSize = 1 shl rootBits
            val next = IntArray(MAX_LENGTH + 2)
            for (length in 2..MAX_LENGTH) next[length] = (next[length - 1] + counts[length - 1]) shl 1
            val reversed = IntArray(size)
            val widths = IntArray(rootSize)
            for (symbol in 0 until size) {
                val length = lengths[symbol]
                if (length == 0) continue
                var code = next[length]++
                var reverse = 0
                repeat(length) { reverse = (reverse shl 1) or (code and 1); code = code ushr 1 }
                reversed[symbol] = reverse
                if (length > rootBits) {
                    val prefix = reverse and (rootSize - 1)
                    widths[prefix] = maxOf(widths[prefix], length - rootBits)
                }
            }
            var total = rootSize
            for (width in widths) if (width > 0) total += 1 shl width
            val table = IntArray(total)
            var offset = rootSize
            for (prefix in widths.indices) {
                val width = widths[prefix]
                if (width > 0) {
                    table[prefix] = -((offset shl 4) or width)
                    offset += 1 shl width
                }
            }
            for (symbol in 0 until size) {
                val length = lengths[symbol]
                if (length == 0) continue
                val entry = (length shl 16) or symbol
                if (length <= rootBits) {
                    var index = reversed[symbol]
                    while (index < rootSize) { table[index] = entry; index += 1 shl length }
                } else {
                    val pointer = -table[reversed[symbol] and (rootSize - 1)]
                    val start = pointer ushr 4
                    val span = 1 shl (pointer and 15)
                    var index = reversed[symbol] ushr rootBits
                    while (index < span) { table[start + index] = entry; index += 1 shl (length - rootBits) }
                }
            }
            return BrotliPrefixCode(rootBits, table)
        }
    }
}
