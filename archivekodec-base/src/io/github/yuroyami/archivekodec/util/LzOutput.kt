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
    /** Sees every byte once, at each [flush], as an xz block's check must. */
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
        // Writes within the buffer need no check: flush and growth hold the output to the limits.
        if (extra <= bytes.size - size && extra <= maximum - size) return
        val needed = size.toLong() + extra
        if (sink != null) {
            checkTotal(discarded + needed)
            slide(extra)
            return
        }
        if (needed > maximum) {
            limits.checkOutputSize(needed)
            limits.checkRatio(compressedSize.toLong(), needed)
        }
        if (needed > bytes.size) bytes = bytes.copyOf(byteArrayCapacity(bytes.size, size, extra, maximum, sizeHint))
    }

    private fun checkTotal(total: Long) {
        limits.checkOutputSize(total)
        val progress = compressedProgress
        if (progress != null) limits.checkStreamRatio(progress(), total) else limits.checkRatio(compressedSize.toLong(), total)
    }

    /** Account for [drop] bytes leaving the front of the buffer. */
    private fun dropped(drop: Int) {
        // A reset further back than an Int reaches keeps only its low 4 bits, which LZMA's
        // position masks (pb and lp, at most 4 bits) still read.
        val moved = dictionaryStart.toLong() - drop
        dictionaryStart = if (moved < 0) ((moved and 15) - 16).toInt() else moved.toInt()
        discarded += drop
    }

    /** Make room for [extra] more bytes: write what is pending, keep the last [window] bytes. */
    private fun slide(extra: Int) {
        flush()
        val keep = minOf(size, window)
        val drop = size - keep
        // Double, up to one and a half windows, so a large window costs memory only once the
        // output fills it; a single huge match can need more for a moment. The part past the
        // window counts as decoder memory, but a chunk of it is always there.
        val spare = maxOf(SLIDE_CHUNK.toLong(), minOf(window.toLong() / 2, limits.maxDecoderMemory - window))
        val cap = minOf(window + spare, Int.MAX_VALUE - 8L)
        // Slide in place only when that frees the spare part (or the buffer cannot grow), so each
        // byte is moved about twice at most, not once for every chunk of output.
        val enough = if (bytes.size >= cap) extra.toLong() else maxOf(extra.toLong(), spare)
        if (drop > 0 && bytes.size - keep >= enough) {
            bytes.copyInto(bytes, 0, drop, size)
            size = keep
            pending = keep
            dropped(drop)
            return
        }
        val wanted = maxOf(keep.toLong() + extra, minOf(cap, maxOf(bytes.size * 2L, SLIDE_CHUNK.toLong())))
        val grown = ByteArray(minOf(wanted, Int.MAX_VALUE - 8L).toInt())
        bytes.copyInto(grown, 0, drop, size)
        bytes = grown
        size = keep
        pending = keep
        dropped(drop)
    }

    /** Write every byte not yet written to the sink; without one, only [onWrite] sees them. */
    public fun flush() {
        if (size > pending) {
            // Single bytes are put without a check until the buffer fills, so the limits are
            // checked here, before anything reaches the sink.
            if (sink != null) checkTotal(discarded + size)
            onWrite?.invoke(bytes, pending, size - pending)
            sink?.write(bytes, pending, size - pending)
            pending = size
        }
    }

    /** Whether the output leaves through a sink; without one, [bytes] holds all of it. */
    public val slides: Boolean get() = sink != null

    /** Start data that never refers to what came before it, such as an xz block. */
    public fun dropHistory() {
        flush()
        if (sink == null) {
            dictionaryStart = size
            return
        }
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
        val end = size + length
        if (length <= SHORT && offset <= source.size - length - 7 && end <= bytes.size - 7) {
            // A run of a few bytes costs less than the call that copies a range.
            var from = offset
            var at = size
            while (at < end) {
                copy8(source, from, bytes, at)
                from += 8
                at += 8
            }
        } else {
            source.copyInto(bytes, size, offset, offset + length)
        }
        size = end
    }

    /** The byte [distance] + 1 positions back. */
    public fun back(distance: Int): Int = bytes[size - distance - 1].toInt() and 0xFF

    /** Whether [distance] + 1 bytes back is output still held, and after the last dictionary reset. */
    public fun hasDistance(distance: Int): Boolean = distance >= 0 && distance < size - maxOf(dictionaryStart, 0)

    /** Copy [length] bytes from [distance] + 1 back, overlapping forward as LZ77 requires. */
    public fun copy(distance: Int, length: Int) {
        ensure(length)
        val period = distance + 1
        // A decoder checks its distances; this keeps a missed one an ArchiveException, not an
        // index error or a copy that never advances.
        if (distance < 0 || period > size) {
            throw io.github.yuroyami.archivekodec.base.ArchiveFormatException("match distance $period reaches before the output held")
        }
        copyMatch(bytes, size, period, length)
        size += length
    }

    /** How many bytes fit after [size] with no [reserve]. */
    public val room: Int get() = minOf(bytes.size, maximum) - size

    /** Make room for [length] more bytes, to be written to [bytes] from [size] on and then given to [advance]. */
    public fun reserve(length: Int): Unit = ensure(length)

    /** Count [length] bytes written after [reserve]. */
    public fun advance(length: Int) { size += length }

    /** Append [length] copies of [value]. */
    public fun fill(value: Int, length: Int) {
        ensure(length)
        bytes.fill(value.toByte(), size, size + length)
        size += length
    }

    public fun take(): ByteArray = if (size == bytes.size) bytes else bytes.copyOf(size)

    private companion object {
        const val SLIDE_CHUNK = 1 shl 20
        const val SHORT = 32
    }
}
