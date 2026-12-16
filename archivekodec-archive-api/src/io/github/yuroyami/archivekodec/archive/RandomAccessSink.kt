@file:JvmName("RandomAccessSinks")

package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.codec.ByteSink
import kotlin.jvm.JvmName
import kotlin.jvm.JvmOverloads

/**
 * A byte destination that takes writes at any offset, for archive writers that fill in a header
 * once the data behind it is known: a 7z start header, an ISO 9660 volume descriptor. A write
 * past the end extends the sink, and a gap it leaves reads as zeros.
 *
 * The core ships [ByteArrayRandomAccessSink]; the `archivekodec-io` artifact adds
 * `FileRandomAccessSink` on the JVM and Android. Implementations need not support concurrent
 * calls.
 */
public interface RandomAccessSink {
    /** The end of the furthest write so far, in bytes. */
    public val size: Long

    /**
     * Write `bytes[from, from + length)` at [offset], replacing what is there and extending the
     * sink past its end.
     *
     * @throws IllegalArgumentException for a negative offset or an invalid source slice.
     * @throws ArchiveException if the implementation reports an IO, size or lifecycle failure.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun write(offset: Long, bytes: ByteArray, from: Int, length: Int)

    /**
     * Write all of [bytes] at [offset], including from Java and Swift.
     * @throws IllegalArgumentException for a negative offset.
     * @throws ArchiveException if the implementation reports an IO, size or lifecycle failure.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun write(offset: Long, bytes: ByteArray): Unit = write(offset, bytes, 0, bytes.size)

    /**
     * Flush what was written and release any underlying handle. No-op for in-memory sinks.
     * @throws ArchiveException if the implementation cannot complete its writes or release its resource.
     */
    @Throws(ArchiveException::class)
    public fun close() {}
}

/**
 * A [ByteSink] that writes to this sink sequentially from [offset], for streaming a member's data
 * into place. Java calls `RandomAccessSinks.sinkAt(sink, offset)`.
 */
public fun RandomAccessSink.sinkAt(offset: Long): ByteSink {
    require(offset >= 0) { "negative sink offset $offset" }
    var at = offset
    return ByteSink { bytes, from, length ->
        write(at, bytes, from, length)
        at += length
    }
}

/**
 * A [RandomAccessSink] in memory, at most about 2 GiB. [toByteArray] copies out what was written.
 */
public class ByteArrayRandomAccessSink @JvmOverloads public constructor(initialCapacity: Int = 0) : RandomAccessSink {
    private var data = ByteArray(initialCapacity.coerceAtLeast(0))
    private var end = 0
    private var closed = false

    override val size: Long get() = end.toLong()

    /** Describe the sink size without exposing its bytes. */
    override fun toString(): String = "ByteArrayRandomAccessSink(size=$end)"

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun write(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        require(offset >= 0) { "negative sink offset $offset" }
        require(from >= 0 && length >= 0 && from <= bytes.size && length <= bytes.size - from) {
            "invalid source slice: offset $from, length $length, size ${bytes.size}"
        }
        if (closed) throw ArchiveClosedException("the sink is closed")
        if (length == 0) return
        val stop = offset + length
        if (stop > MAX_SIZE) throw ArchiveSizeException("a write to $stop bytes passes the in-memory sink's $MAX_SIZE bytes", offset)
        if (stop > data.size) data = data.copyOf(maxOf(stop.toInt(), minOf(MAX_SIZE.toLong(), data.size * 2L).toInt()))
        bytes.copyInto(data, offset.toInt(), from, from + length)
        if (stop > end) end = stop.toInt()
    }

    /** A copy of the bytes written, `size` long. */
    public fun toByteArray(): ByteArray = data.copyOf(end)

    override fun close() {
        closed = true
    }

    private companion object {
        const val MAX_SIZE = Int.MAX_VALUE - 8
    }
}
