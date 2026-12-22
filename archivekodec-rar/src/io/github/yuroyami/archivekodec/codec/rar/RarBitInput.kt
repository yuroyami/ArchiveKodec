package io.github.yuroyami.archivekodec.codec.rar

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.MsbBits
import io.github.yuroyami.archivekodec.codec.MsbPrefixTable
import io.github.yuroyami.archivekodec.codec.SourceBuffer

/** One member's packed data, [length] bytes that arrive in [pieces]; it fails if they end before that. */
internal class RarPieces(private val pieces: () -> ByteArray?, private var length: Long) : ByteSource {
    private var piece = ByteArray(0)
    private var at = 0

    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (this.length <= 0L) return -1
        while (at == piece.size) {
            piece = pieces() ?: throw ArchiveFormatException("RAR: compressed data ends early")
            at = 0
        }
        val n = minOf(minOf(length, piece.size - at).toLong(), this.length).toInt()
        piece.copyInto(into, offset, at, at + n)
        at += n
        this.length -= n
        return n
    }
}

/** The bits of one member's packed data. */
internal fun rarBits(pieces: () -> ByteArray?, length: Long, format: String = "RAR", slack: Int = 0): MsbBits =
    MsbBits(SourceBuffer(RarPieces(pieces, length), 32 * 1024), format, slack)

/** The canonical code of [count] symbols' [lengths] from [offset], 0 meaning unused. */
internal fun rarCode(lengths: IntArray, offset: Int = 0, count: Int = lengths.size - offset, maxLength: Int = 15): MsbPrefixTable {
    val code = MsbPrefixTable(count, maxLength)
    if (code.build(lengths, offset, count) < 0) throw ArchiveFormatException("RAR: a prefix code is oversubscribed")
    return code
}

/** A code of explicit (value, code, length) triples of up to 8 bits, flattened. */
internal fun rarCodeOf(vararg triples: Int): MsbPrefixTable {
    val code = MsbPrefixTable(0, 8)
    for (i in triples.indices step 3) check(code.set(triples[i], triples[i + 1], triples[i + 2]))
    return code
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
    var sink: ByteSink? = null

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
