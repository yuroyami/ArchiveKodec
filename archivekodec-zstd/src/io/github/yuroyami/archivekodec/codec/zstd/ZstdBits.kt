package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.readI32Le

/** Highest set bit of a positive value. */
internal fun highBit(value: Int): Int = 31 - value.countLeadingZeroBits()

/**
 * A zstd backward bitstream over input[[start] until [end]): the last byte's highest set
 * bit marks the end, and fields are read from there towards the start (RFC 8878 4.1).
 * Reading past the start yields zeros and is reported by [overflowed].
 */
internal class BackwardBits(private val input: ByteArray, private val start: Int, end: Int) {
    /** The bits not read yet. All arithmetic here is Int: JavaScript has no fast 64-bit integer. */
    var position: Int

    init {
        if (end <= start) throw ArchiveFormatException("zstd: empty bitstream", start.toLong())
        val last = input[end - 1].toInt() and 0xFF
        if (last == 0) throw ArchiveFormatException("zstd: bitstream has no end marker", (end - 1).toLong())
        position = (end - start - 1) * 8 + highBit(last)
    }

    val overflowed: Boolean get() = position < 0
    val finished: Boolean get() = position == 0

    /** The next [n] bits, at most [MAX_PEEK], as a little-endian field; missing low bits are zero. */
    fun peek(n: Int): Int = if (n == 0) 0 else window() ushr (32 - n)

    /** The next bits at the top of an Int: at least [MAX_PEEK] of them, then zeros past the start. */
    private fun window(): Int {
        if (position <= 0) return 0
        val top = (position + 7) ushr 3
        val word = if (top >= 4) readI32Le(input, start + top - 4) else {
            var value = 0
            for (b in 0 until top) value = value or ((input[start + b].toInt() and 0xFF) shl (8 * (4 - top + b)))
            value
        }
        return word shl (top * 8 - position)
    }

    /** Read [n] bits, at most 32. */
    fun read(n: Int): Int {
        if (n > MAX_PEEK) {
            val high = read(16)
            return (high shl (n - 16)) or read(n - 16)
        }
        val value = peek(n)
        position -= n
        return value
    }

    fun skip(n: Int) { position -= n }

    companion object {
        /** A load of four bytes that ends inside a byte still has this many bits. */
        const val MAX_PEEK = 25
    }
}

/** A forward LSB-first bit writer whose [close] adds the end marker a [BackwardBits] reader expects. */
internal class ForwardBits(private val out: ByteArrayBuilder) {
    private var buffer = 0
    private var count = 0

    /** Write the low [n] bits, at most 32, of [value]. */
    fun write(value: Int, n: Int) {
        if (n > 16) {
            write(value, 16)
            write(value ushr 16, n - 16)
            return
        }
        buffer = buffer or ((value and ((1 shl n) - 1)) shl count)
        count += n
        if (count >= 16) {
            out.append16(buffer)
            buffer = buffer ushr 16
            count -= 16
        }
    }

    fun close() {
        write(1, 1)
        if (count > 0) out.append(buffer.toByte())
        if (count > 8) out.append((buffer ushr 8).toByte())
        buffer = 0
        count = 0
    }
}
