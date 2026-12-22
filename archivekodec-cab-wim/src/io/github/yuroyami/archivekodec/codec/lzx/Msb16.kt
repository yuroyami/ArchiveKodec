package io.github.yuroyami.archivekodec.codec.lzx

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.MsbPrefixTable

/**
 * Bits as Microsoft's LZX and XPRESS Huffman formats store them: little-endian 16-bit words,
 * each read most significant bit first. Bytes stored whole sit at [position], after the words
 * already loaded. A few zero words stand in past the end, because decoders peek ahead.
 */
internal open class Msb16Reader(
    protected var input: ByteArray,
    var position: Int,
    protected var end: Int,
    private val format: String,
) {
    private var buffer = 0
    var bitsLeft = 0
        private set
    private var overrun = 0

    fun fail(message: String): Nothing = throw ArchiveFormatException("$format: $message", position.toLong())

    fun ensure(count: Int) {
        while (bitsLeft < count) {
            if (position + 1 >= end) refill()
            val word = when {
                position + 1 < end -> (input[position].toInt() and 0xFF) or ((input[position + 1].toInt() and 0xFF) shl 8)
                position < end -> input[position].toInt() and 0xFF
                ++overrun <= MAX_OVERRUN -> 0
                else -> fail("compressed data ends early")
            }
            position += 2
            buffer = buffer or (word shl (16 - bitsLeft))
            bitsLeft += 16
        }
    }

    fun peek(count: Int): Int = buffer ushr (32 - count)

    fun remove(count: Int) {
        buffer = if (count == 32) 0 else buffer shl count
        bitsLeft -= count
    }

    fun bits(count: Int): Int {
        if (count == 0) return 0
        ensure(count)
        val value = peek(count)
        remove(count)
        return value
    }

    /** Forget the loaded bits; the next read starts at [position]. */
    fun clearBits() {
        bitsLeft = 0
        buffer = 0
    }

    /**
     * Bring in more input when the reader nears [end]; true if bytes were added. A streaming
     * subclass moves the unread bytes (and a few before [position]) to the front of [input]
     * and appends the next piece. The default has all its input already.
     */
    protected open fun refill(): Boolean = false

    fun rawByte(): Int {
        if (position >= end && !refill()) fail("data ends early")
        return input[position++].toInt() and 0xFF
    }

    private companion object {
        const val MAX_OVERRUN = 4
    }
}

/**
 * A canonical prefix code of codes up to [maxLength] bits, read from an [Msb16Reader]. Each
 * symbol first loads [maxLength] bits, which decides where whole bytes after the bits are read.
 * Only complete codes and the empty code (all lengths zero, which fails when used) are accepted.
 */
internal class PrefixCode(private val size: Int, slack: Int = 0, private val maxLength: Int = MAX_CODE) {
    /** Code lengths; formats with delta-coded lengths keep them between blocks. */
    val lengths = IntArray(size + slack)
    private val table = MsbPrefixTable(size, maxLength)
    private var empty = true

    fun build(reader: Msb16Reader, name: String) {
        empty = true
        for (i in 0 until size) {
            if (lengths[i] > maxLength) reader.fail("$name code length ${lengths[i]}")
            if (lengths[i] != 0) empty = false
        }
        if (empty) return
        val left = table.build(lengths, 0, size)
        if (left < 0) reader.fail("$name code is oversubscribed")
        if (left != 0) reader.fail("$name code is incomplete")
    }

    fun decode(reader: Msb16Reader, name: String): Int {
        if (empty) reader.fail("$name code is empty but used")
        reader.ensure(maxLength)
        val entry = table.find(reader.peek(32))
        if (entry < 0) reader.fail("invalid $name code")
        reader.remove(entry and MsbPrefixTable.LENGTH_MASK)
        return entry ushr MsbPrefixTable.LENGTH_BITS
    }

    private companion object {
        const val MAX_CODE = 16
    }
}
