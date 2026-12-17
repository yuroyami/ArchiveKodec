package io.github.yuroyami.archivekodec.codec.rar

import io.github.yuroyami.archivekodec.base.ArchiveFormatException

/**
 * Bits read most significant first from one member's packed data, which arrives in pieces: the
 * input of the RAR 1.5 and 2.0 decoders. Reading past the member's [length] bytes fails.
 */
internal class RarBitInput(private val pieces: () -> ByteArray?, private val length: Long) {
    private var buffer = ByteArray(0)
    private var at = 0
    private var consumed = 0L // bytes before buffer[0]
    private var current = 0
    private var left = 0 // bits of current not yet read

    fun fail(message: String): Nothing = throw ArchiveFormatException("RAR: $message", consumed + at)

    private fun nextByte(): Int {
        while (at >= buffer.size) {
            if (consumed + buffer.size >= length) fail("compressed data ends early")
            consumed += buffer.size
            buffer = pieces() ?: fail("compressed data ends early")
            at = 0
            if (consumed + buffer.size > length) buffer = buffer.copyOf((length - consumed).toInt())
        }
        return buffer[at++].toInt() and 0xFF
    }

    fun bit(): Int {
        if (left == 0) {
            current = nextByte()
            left = 8
        }
        left--
        return (current ushr left) and 1
    }

    fun bits(count: Int): Int {
        var value = 0
        var n = count
        while (n > 0) {
            if (left == 0) {
                current = nextByte()
                left = 8
            }
            val take = minOf(n, left)
            left -= take
            value = (value shl take) or ((current ushr left) and ((1 shl take) - 1))
            n -= take
        }
        return value
    }
}

/**
 * A prefix code as a binary tree, read a bit at a time, highest code bit first: canonical codes
 * from lengths with the shortest code all zeros, or codes given one by one. Ported from
 * XADMaster's `XADPrefixCode.m` (commit 7cb9ee0), which the RAR 1.5 and 2.0 decoders use.
 */
internal class RarPrefixCode private constructor() {
    // Node i has children at tree[2i] and tree[2i+1]: a node index, a leaf as -(value + 2), or -1 when absent.
    private var tree = IntArray(64) { -1 }
    private var nodes = 1

    private fun add(value: Int, code: Int, length: Int) {
        var node = 0
        for (bitPosition in length - 1 downTo 0) {
            val slot = 2 * node + ((code ushr bitPosition) and 1)
            val child = tree[slot]
            if (bitPosition == 0) {
                if (child != -1) throw ArchiveFormatException("RAR: a prefix code is not prefix-free")
                tree[slot] = -(value + 2)
            } else {
                if (child < -1) throw ArchiveFormatException("RAR: a prefix code is not prefix-free")
                node = if (child == -1) {
                    if (2 * nodes + 2 > tree.size) tree = tree.copyOf(tree.size * 2).also { it.fill(-1, tree.size) }
                    tree[slot] = nodes
                    nodes++
                } else {
                    child
                }
            }
        }
    }

    fun decode(input: RarBitInput): Int {
        var node = 0
        while (true) {
            val child = tree[2 * node + input.bit()]
            if (child < -1) return -child - 2
            if (child == -1) input.fail("invalid prefix code")
            node = child
        }
    }

    companion object {
        /** The canonical code of [count] symbols' [lengths] from [offset], 0 meaning unused. */
        fun ofLengths(lengths: IntArray, offset: Int = 0, count: Int = lengths.size - offset, maxLength: Int = 15): RarPrefixCode {
            val code = RarPrefixCode()
            var next = 0
            for (length in 1..maxLength) {
                for (i in 0 until count) {
                    if (lengths[offset + i] != length) continue
                    if (next ushr length != 0) throw ArchiveFormatException("RAR: a prefix code is oversubscribed")
                    code.add(i, next, length)
                    next++
                }
                next = next shl 1
            }
            return code
        }

        /** A code of explicit (value, code, length) triples, flattened. */
        fun ofCodes(vararg triples: Int): RarPrefixCode {
            val code = RarPrefixCode()
            for (i in triples.indices step 3) code.add(triples[i], triples[i + 1], triples[i + 2])
            return code
        }
    }
}

/**
 * The window of the RAR 1.5 and 2.0 decoders: positions count every byte of a solid stream, the
 * window starts as zeros, and a member's bytes go to the sink as they leave the window or when
 * the member ends. Bytes a match writes past the member's end belong to the next member.
 */
internal class RarLzWindow(size: Int) {
    private val window = ByteArray(size)
    private val mask = size - 1
    var position = 0L
        private set
    private var flushed = 0L
    var end = 0L
    var sink: io.github.yuroyami.archivekodec.codec.ByteSink? = null

    fun literal(value: Int) {
        if (position - flushed > window.size - MARGIN) flush(position)
        window[(position and mask.toLong()).toInt()] = value.toByte()
        position++
    }

    fun match(offset: Int, length: Int) {
        if (position - flushed > window.size - MARGIN) flush(position)
        var to = (position and mask.toLong()).toInt()
        var from = (to - offset) and mask
        repeat(length) {
            window[to] = window[from]
            to = (to + 1) and mask
            from = (from + 1) and mask
        }
        position += length
    }

    /** Write the bytes up to [limit], never past the member's [end], to the sink. */
    fun flush(limit: Long = position) {
        val stop = minOf(limit, end, position)
        var at = flushed
        while (at < stop) {
            val offset = (at and mask.toLong()).toInt()
            val n = minOf(stop - at, (window.size - offset).toLong()).toInt()
            sink?.write(window, offset, n)
            at += n
        }
        if (stop > flushed) flushed = stop
        // A member's bytes must leave the window before a later match overwrites them.
        if (position - flushed > window.size - MARGIN) throw ArchiveFormatException("RAR: a match runs past the member's end by more than the window")
    }

    private companion object {
        /** Room left for the longest match of RAR 1.5 and 2.0 before the window must be flushed. */
        const val MARGIN = 1024
    }
}
