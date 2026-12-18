package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/** Highest set bit of a positive value. */
internal fun highBit(value: Int): Int = 31 - value.countLeadingZeroBits()

/**
 * A zstd backward bitstream over input[[start] until [end]): the last byte's highest set
 * bit marks the end, and fields are read from there towards the start (RFC 8878 4.1).
 * Reading past the start yields zeros and is reported by [overflowed].
 */
internal class BackwardBits(private val input: ByteArray, private val start: Int, end: Int) {
    var position: Long
        private set

    init {
        if (end <= start) throw ArchiveFormatException("zstd: empty bitstream", start.toLong())
        val last = input[end - 1].toInt() and 0xFF
        if (last == 0) throw ArchiveFormatException("zstd: bitstream has no end marker", (end - 1).toLong())
        position = (end - start - 1) * 8L + highBit(last)
    }

    val overflowed: Boolean get() = position < 0
    val finished: Boolean get() = position == 0L

    // Up to 64 bits of the stream, read from bytes [cacheBit / 8, cacheTop / 8), so most fields
    // come from a shift and a mask instead of a byte loop.
    private var cache = 0L
    private var cacheBit = 0L
    private var cacheTop = 0L

    /** The [n] bits (at most 32) below the current position, as a little-endian field; missing low bits are zero. */
    fun peek(n: Int): Int {
        if (n == 0) return 0
        val low = position - n
        if (low < cacheBit || position > cacheTop) {
            if (low < 0) return peekPastStart(n)
            val top = ((position - 1) ushr 3).toInt()
            val base = maxOf(top - 7, 0)
            var value = 0L
            for (b in top downTo base) value = value shl 8 or (input[start + b].toLong() and 0xFF)
            cache = value
            cacheBit = base * 8L
            cacheTop = (top + 1) * 8L
        }
        return ((cache ushr (low - cacheBit).toInt()) and ((1L shl n) - 1)).toInt()
    }

    private fun peekPastStart(n: Int): Int {
        if (position <= 0) return 0
        var value = 0L
        for (b in ((position - 1) ushr 3).toInt() downTo 0) value = value shl 8 or (input[start + b].toLong() and 0xFF)
        value = value and ((1L shl position.toInt()) - 1)
        return (value shl (n - position).toInt()).toInt()
    }

    fun read(n: Int): Int {
        val value = peek(n)
        position -= n
        return value
    }

    fun skip(n: Int) { position -= n }
}

/** A forward LSB-first bit writer whose [close] adds the end marker a [BackwardBits] reader expects. */
internal class ForwardBits(private val out: ByteArrayBuilder) {
    private var buffer = 0L
    private var count = 0

    fun write(value: Long, n: Int) {
        if (n == 0) return
        buffer = buffer or ((value and ((1L shl n) - 1)) shl count)
        count += n
        while (count >= 8) {
            out.append(buffer.toByte())
            buffer = buffer ushr 8
            count -= 8
        }
    }

    fun close() {
        write(1, 1)
        if (count > 0) { out.append(buffer.toByte()); buffer = 0; count = 0 }
    }
}
