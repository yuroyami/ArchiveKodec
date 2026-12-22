@file:JvmName("RandomAccessSources")

package io.github.yuroyami.archivekodec.archive

import kotlin.jvm.JvmOverloads
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import kotlin.jvm.JvmName
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.codec.ByteSink

/**
 * A seekable, random-access byte source. Every container reader works against this
 * read contract. ZIP "browse without extract" (read the central directory at the
 * tail) and single-entry extract (seek to one local header) both need offset reads
 * rather than a forward-only stream.
 *
 * The core ships [ByteArrayRandomAccessSource]; the `archivekodec-io` artifact adds
 * `FileRandomAccessSource`, which reads a file on demand. Implement this interface
 * yourself for other sources, such as an Android content URI.
 *
 * Supplying this source to a built-in reader transfers ownership to that reader;
 * close the reader to release it. Do not share an owned source with another reader
 * or close it independently while its reader is in use.
 *
 * Implementations need not support concurrent calls. Unless an implementation
 * explicitly promises otherwise, serialize access to [size], [read] and [close].
 * Built-in readers do not synchronize access to their source.
 *
 * Threads: implementations need not be thread-safe, and the built-in ones are not; the reader given a source owns it (docs/threads.md).
 */
public interface RandomAccessSource {
    /** Total size in bytes. */
    public val size: Long

    /**
     * Read up to [length] bytes starting at absolute [offset] into [into] at
     * [intoOffset]. Returns the number of bytes read, or -1 at end of source.
     * A zero-length read returns 0, including at EOF.
     *
     * @throws ArchiveFormatException for a negative source offset.
     * @throws IllegalArgumentException for an invalid destination slice.
     * @throws ArchiveException if the implementation reports an IO or lifecycle failure.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun read(offset: Long, into: ByteArray, intoOffset: Int = 0, length: Int = into.size): Int

    /**
     * Read into the complete destination array, including from Java and Swift.
     * @throws ArchiveFormatException for a negative source offset.
     * @throws ArchiveException for another source IO or lifecycle failure.
     */
    @Throws(ArchiveException::class)
    public fun read(offset: Long, into: ByteArray): Int = read(offset, into, 0, into.size)

    /**
     * Release any underlying handle. No-op for in-memory sources.
     *
     * @throws ArchiveException if the implementation cannot release its underlying resource.
     */
    @Throws(ArchiveException::class)
    public fun close() {}
}

/**
 * Read exactly [length] bytes at [offset]. Validate the source range before allocation.
 * Java calls `RandomAccessSources.readFully(source, offset, length)`.
 *
 * @throws ArchiveFormatException for an invalid range or a premature end of source.
 * @throws ArchiveException if the source reports another IO or lifecycle failure.
 */
@Throws(ArchiveException::class)
public fun RandomAccessSource.readFully(offset: Long, length: Int): ByteArray =
    readFullyChecked(offset, length.toLong())

/**
 * The bytes `[offset, offset + length)` of this source, read forward: how stored data feeds a
 * decoder. Closing the result does not close this source.
 *
 * @throws ArchiveFormatException for a range outside the source.
 * @throws ArchiveException if the source reports another failure.
 */
@Throws(ArchiveException::class)
@JvmOverloads
public fun RandomAccessSource.asByteSource(offset: Long = 0, length: Long = size - offset): ByteSource {
    requireRange(offset, length)
    return RangeSource(this, offset, offset + length)
}

private class RangeSource(private val source: RandomAccessSource, private var position: Long, private val end: Long) : ByteSource {
    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (position >= end) return -1
        if (length == 0) return 0
        val n = source.read(position, into, offset, minOf(length.toLong(), end - position).toInt())
        if (n <= 0 || n > length) throw ArchiveFormatException("source returned $n bytes for $length asked", position)
        position += n
        return n
    }

    override fun close() {
        position = end
    }
}

@ArchiveKodecSpi public fun RandomAccessSource.requireRange(offset: Long, length: Long) {
    val total = size
    if (total < 0 || offset < 0 || length < 0 || offset > total || length > total - offset) {
        throw ArchiveFormatException("source range at $offset of $length bytes exceeds source size $total", offset)
    }
}

@ArchiveKodecSpi public fun RandomAccessSource.readFullyChecked(offset: Long, length: Long): ByteArray {
    requireRange(offset, length)
    if (length > Int.MAX_VALUE) {
        throw ArchiveFormatException("range of $length bytes cannot fit in a ByteArray", offset)
    }
    val buf = ByteArray(length.toInt())
    readFullyInto(offset, buf, buf.size)
    return buf
}

/**
 * Read an entry's stored data, the result of a read, exactly [length] bytes at [offset]. Like
 * [readFullyChecked], but data too large for one ByteArray is an [ArchiveSizeException], as
 * [ArchiveReader.read] promises, rather than the format error a declared structure gets.
 */
@ArchiveKodecSpi public fun RandomAccessSource.readEntryChecked(offset: Long, length: Long): ByteArray {
    requireRange(offset, length)
    requireByteArraySize(length, offset)
    return readFullyChecked(offset, length)
}

/**
 * @throws ArchiveSizeException when a read's result of [length] bytes, the entry data at
 *   [offset] when known, cannot fit in one ByteArray.
 */
@ArchiveKodecSpi public fun requireByteArraySize(length: Long, offset: Long? = null) {
    if (length > Int.MAX_VALUE) throw ArchiveSizeException("result of $length bytes cannot fit in one ByteArray (maximum ${Int.MAX_VALUE})", offset)
}

/**
 * Copy [length] bytes at [offset] to [sink] in pieces of at most a MiB, after checking the
 * whole range, and return [length]: how a reader streams stored data without holding it.
 * [scratch], when given, is the piece buffer and sets the piece size.
 */
@ArchiveKodecSpi public fun RandomAccessSource.copyRangeTo(offset: Long, length: Long, sink: ByteSink, scratch: ByteArray?): Long {
    requireRange(offset, length)
    if (length == 0L) return 0L
    val buffer = scratch ?: ByteArray(minOf(length, 1L shl 20).toInt())
    var done = 0L
    while (done < length) {
        val n = minOf(length - done, buffer.size.toLong()).toInt()
        readFullyInto(offset + done, buffer, n)
        sink.write(buffer, 0, n)
        done += n
    }
    return length
}

/** Fill `into[0, count)` from [offset], which the caller has range-checked. */
@ArchiveKodecSpi public fun RandomAccessSource.readFullyInto(offset: Long, into: ByteArray, count: Int, intoOffset: Int = 0) {
    var got = 0
    while (got < count) {
        val n = read(offset + got, into, intoOffset + got, count - got)
        if (n <= 0 || n > count - got) {
            throw ArchiveFormatException("unexpected read at ${offset + got} (wanted ${count - got}, got $n)", offset + got)
        }
        got += n
    }
}

/**
 * A [RandomAccessSource] backed by an in-memory [ByteArray], without copying it.
 * The caller must keep the backing bytes unchanged while this source is in use.
 * Concurrent reads are supported with separate destination buffers that do not
 * alias the backing array. [close] is a no-op and does not release the array.
 */
public class ByteArrayRandomAccessSource(private val data: ByteArray) : RandomAccessSource {
    override val size: Long get() = data.size.toLong()

    /** Describe the source size without exposing its bytes. */
    override fun toString(): String = "ByteArrayRandomAccessSource(size=${data.size})"

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
        if (offset < 0) throw ArchiveFormatException("negative source offset $offset", offset)
        require(intoOffset >= 0 && length >= 0 && intoOffset <= into.size && length <= into.size - intoOffset) {
            "invalid destination slice: offset $intoOffset, length $length, size ${into.size}"
        }
        if (length == 0) return 0
        if (offset >= data.size) return -1
        val start = offset.toInt()
        val avail = minOf(length, data.size - start)
        data.copyInto(into, intoOffset, start, start + avail)
        return avail
    }
}
