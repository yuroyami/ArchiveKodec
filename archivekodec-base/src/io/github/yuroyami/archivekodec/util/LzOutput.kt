package io.github.yuroyami.archivekodec.util

import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.byteArrayCapacity
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * The decoded output, which is also the dictionary. Growth is bounded by the caller's
 * limits; [dictionaryStart] marks the last LZMA2 dictionary reset, before which no match
 * may reach.
 */
@ArchiveKodecSpi public class LzOutput(
    private val limits: ArchiveLimits, private val compressedSize: Int,
    /**
     * With a sink, the output slides: bytes older than [window] are written to the sink and
     * dropped, so memory stays near the window whatever the output's size. [size] and
     * [dictionaryStart] are then indices into the current buffer and move together.
     */
    private val sink: io.github.yuroyami.archivekodec.codec.ByteSink? = null,
    public var window: Int = 0,
) {
    public var bytes: ByteArray = ByteArray(256)
        private set
    public var size: Int = 0
        private set
    public var dictionaryStart: Int = 0
    /** Bytes dropped from the front of [bytes]: the output so far is [discarded] + [size] bytes. */
    public var discarded: Long = 0L
        private set
    /** Index in [bytes] of the first byte not yet written to the sink. */
    private var pending = 0
    /** Sees every byte on its way to the sink, as an xz block's check must. */
    public var onWrite: ((ByteArray, Int, Int) -> Unit)? = null
    /**
     * The output size a header declares, or 0: the last growth stops there, so [take] need not
     * trim. Only a hint; nothing is reserved before the output comes near it.
     */
    public var sizeHint: Int = 0
    /** For streamed input, the compressed bytes read so far, for the ratio limit. */
    public var compressedProgress: (() -> Long)? = null

    private val maximum: Int = if (sink != null) Int.MAX_VALUE else minOf(
        Int.MAX_VALUE.toLong(), limits.maxUncompressedBytes,
        if (compressedSize > 0) compressedSize.toLong() * limits.maxCompressionRatio else Long.MAX_VALUE,
    ).toInt()

    init {
        limits.checkOutputSize(0)
        limits.checkRatio(compressedSize.toLong(), 0)
    }

    /** All output so far, written or not. */
    public val produced: Long get() = discarded + size

    private fun ensure(extra: Int) {
        val needed = size.toLong() + extra
        if (sink != null) {
            val total = discarded + needed
            limits.checkOutputSize(total)
            limits.checkRatio(compressedProgress?.invoke() ?: compressedSize.toLong(), total)
            if (needed > bytes.size) slide(extra)
            return
        }
        if (needed > maximum) {
            limits.checkOutputSize(needed)
            limits.checkRatio(compressedSize.toLong(), needed)
        }
        if (needed > bytes.size) bytes = bytes.copyOf(byteArrayCapacity(bytes.size, size, extra, maximum, sizeHint))
    }

    /** Make room for [extra] more bytes: write what is pending, keep the last [window] bytes. */
    private fun slide(extra: Int) {
        flush()
        val keep = minOf(size, window)
        val drop = size - keep
        // Double, up to the window plus a chunk, so a large window costs memory only once the
        // output fills it; a single huge match can need more for a moment.
        val cap = minOf(window.toLong() + SLIDE_CHUNK, Int.MAX_VALUE - 8L)
        // Slide in place only when that frees a whole chunk (or the buffer cannot grow), so each
        // byte is moved a bounded number of times: freeing a few bytes at a time would move the
        // whole window for every match.
        val enough = if (bytes.size >= cap) extra else maxOf(extra, SLIDE_CHUNK)
        if (drop > 0 && bytes.size - keep >= enough) {
            bytes.copyInto(bytes, 0, drop, size)
            size = keep
            pending = keep
            dictionaryStart -= drop
            discarded += drop
            return
        }
        val wanted = maxOf(keep.toLong() + extra, minOf(cap, maxOf(bytes.size * 2L, SLIDE_CHUNK.toLong())))
        val grown = ByteArray(minOf(wanted, Int.MAX_VALUE - 8L).toInt())
        bytes.copyInto(grown, 0, drop, size)
        bytes = grown
        size = keep
        pending = keep
        dictionaryStart -= drop
        discarded += drop
    }

    /** Write every byte not yet written to the sink. */
    public fun flush() {
        val target = sink ?: return
        if (size > pending) {
            // Single bytes are put without a check until the buffer fills, so the limits are
            // checked here, before anything reaches the sink.
            val total = discarded + size
            limits.checkOutputSize(total)
            limits.checkRatio(compressedProgress?.invoke() ?: compressedSize.toLong(), total)
            onWrite?.invoke(bytes, pending, size - pending)
            target.write(bytes, pending, size - pending)
            pending = size
        }
    }

    /** Forget the history, as an xz block boundary does; flush first. */
    public fun dropHistory() {
        flush()
        discarded += size
        dictionaryStart = 0
        size = 0
        pending = 0
    }

    public fun put(value: Int) {
        if (size == bytes.size || size >= maximum) ensure(1)
        bytes[size++] = value.toByte()
    }

    public fun put(source: ByteArray, offset: Int, length: Int) {
        ensure(length)
        source.copyInto(bytes, size, offset, offset + length)
        size += length
    }

    /** The byte [distance] + 1 positions back. */
    public fun back(distance: Int): Int = bytes[size - distance - 1].toInt() and 0xFF

    /** Whether [distance] + 1 bytes back is output still held, and after the last dictionary reset. */
    public fun hasDistance(distance: Int): Boolean = distance >= 0 && distance < size - maxOf(dictionaryStart, 0)

    /** Copy [length] bytes from [distance] + 1 back, overlapping forward as LZ77 requires. */
    public fun copy(distance: Int, length: Int) {
        ensure(length)
        val output = bytes
        val period = distance + 1
        // A decoder checks its distances; this keeps a missed one an ArchiveException, not an
        // index error or a copy that never advances.
        if (distance < 0 || period > size) {
            throw io.github.yuroyami.archivekodec.base.ArchiveFormatException("match distance $period reaches before the output held")
        }
        var from = size - period
        if (period >= length) {
            output.copyInto(output, size, from, from + length)
        } else if (period == 1) {
            output.fill(output[from], size, size + length)
        } else if (length >= 32) {
            // Seed one period, then double the bytes already written: every copy is disjoint.
            output.copyInto(output, size, from, size)
            var copied = period
            while (copied < length) {
                val count = minOf(copied, length - copied)
                output.copyInto(output, size + copied, size, size + count)
                copied += count
            }
        } else {
            var to = size
            val end = size + length
            while (to < end) output[to++] = output[from++]
        }
        size += length
    }

    public fun take(): ByteArray = if (size == bytes.size) bytes else bytes.copyOf(size)

    private companion object {
        const val SLIDE_CHUNK = 1 shl 20
    }
}
