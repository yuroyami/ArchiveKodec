package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * Where streamed input comes from: the pull-side partner of [ByteSink]. Streaming decoders
 * read compressed bytes from a source as they need them, so the input never has to sit in
 * memory whole, and the source can be a file, a socket or another decoder.
 * `archivekodec-io` adapts a kotlinx-io `RawSource` to it.
 *
 * A source that holds a file or a connection releases it in [close]; the default does nothing.
 * A decoder reads the source it is given and does not close it.
 */
public fun interface ByteSource : AutoCloseable {
    /**
     * Read up to [length] bytes into `into[offset, offset + length)` and return how many were
     * read, or -1 at the end of the input. Return at least one byte unless the input has
     * ended or [length] is zero; a source may return fewer bytes than asked for.
     *
     * @throws ArchiveException if the bytes cannot be read; other exceptions propagate unchanged.
     */
    @Throws(ArchiveException::class)
    public fun read(into: ByteArray, offset: Int, length: Int): Int

    /** Release what the source holds. Reads after it fail or give nothing; repeated calls do nothing. */
    override fun close() {}

    /** Sources over common inputs. */
    public companion object {
        /** A source over `bytes[offset, offset + length)`, which it reads without copying. */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        public fun of(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): ByteSource {
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) {
                "invalid source slice: offset $offset, length $length, size ${bytes.size}"
            }
            return ArraySource(bytes, offset, offset + length)
        }
    }
}

/** Every byte left in this source, in one array. */
internal fun ByteSource.readRemaining(): ByteArray {
    val input = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(64 * 1024)
    val chunk = ByteArray(64 * 1024)
    while (true) {
        val n = read(chunk, 0, chunk.size)
        if (n < 0) return input.takeByteArray()
        if (n == 0) throw ArchiveFormatException("the source returned 0 bytes for a read of ${chunk.size}", input.size.toLong())
        input.append(chunk, 0, n)
    }
}

/** The source [ByteSource.of] returns. */
internal class ArraySource(private val bytes: ByteArray, private var position: Int, private val end: Int) : ByteSource {
    private val start = position

    override fun read(into: ByteArray, offset: Int, length: Int): Int =
        if (position == end) -1 else {
            val n = minOf(length, end - position)
            bytes.copyInto(into, offset, position, position + n)
            position += n
            n
        }

    /** The whole backing array, when this source covers all of it and nothing has been read yet. */
    fun whole(): ByteArray? = if (start == 0 && position == 0 && end == bytes.size) bytes else null
}

/**
 * A buffered reader over a [ByteSource]: a window of read-ahead bytes that decoders consume
 * from, refilled from the source as they run out. [unread] gives back what was read ahead and
 * not used, so the bytes after a compressed stream (a gzip trailer, the next member) are not
 * lost.
 */
@ArchiveKodecSpi public class SourceBuffer(private val source: ByteSource, private val capacity: Int = 64 * 1024) {
    /** The bytes; a refill may replace this array, since it starts small and grows with the input. */
    public var buffer: ByteArray = ByteArray(minOf(capacity, FIRST_READ))
        private set
    /** Next unread byte in [buffer]. */
    public var position: Int = 0
    /** End of the valid bytes in [buffer]. */
    public var end: Int = 0
        private set
    /** Stream offset of buffer[0], for error positions. */
    public var base: Long = 0L
        private set
    private var exhausted = false
    /** The most bytes the next read asks for: small at first, so a short prefix costs little input. */
    private var step = FIRST_READ

    /** Read [bytes] in place. Nothing is copied, and the array is not changed. */
    public constructor(bytes: ByteArray) : this(ByteSource { _, _, _ -> -1 }, 0) {
        buffer = bytes
        end = bytes.size
        exhausted = true
    }

    /** Read `bytes[offset, offset + length)` in place; stream offsets are indices into [bytes]. */
    public constructor(bytes: ByteArray, offset: Int, length: Int) : this(bytes) {
        position = offset
        end = offset + length
    }

    public val available: Int get() = end - position

    /**
     * Make at least [need] bytes available if the input holds them, keeping the unread ones;
     * returns false when the input ended first.
     */
    public fun ensure(need: Int): Boolean {
        if (end - position >= need) return true
        if (exhausted) return false
        if (position > 0) {
            buffer.copyInto(buffer, 0, position, end)
            base += position
            end -= position
            position = 0
        }
        if (need > buffer.size) buffer = buffer.copyOf(maxOf(need, buffer.size * 2))
        while (end < need) {
            if (buffer.size < capacity && buffer.size - end < step) {
                buffer = buffer.copyOf(minOf(capacity.toLong(), maxOf(end.toLong() + step, buffer.size * 2L)).toInt())
            }
            val room = buffer.size - end
            val asked = minOf(room, maxOf(step, need - end))
            val n = source.read(buffer, end, asked)
            if (n < 0) { exhausted = true; return false }
            if (n == 0 || n > asked) throw ArchiveFormatException("source returned $n bytes for $asked asked", base + end)
            end += n
            if (step < maxOf(capacity, buffer.size)) step *= 2
        }
        return true
    }

    /** Read one byte, or -1 at the end of the input. */
    public fun read(): Int = if (ensure(1)) buffer[position++].toInt() and 0xFF else -1

    /** Read exactly [length] bytes, failing with [ArchiveFormatException] at the end of the input. */
    public fun readFully(into: ByteArray, offset: Int, length: Int, what: String) {
        var done = 0
        while (done < length) {
            if (!ensure(1)) throw ArchiveFormatException("$what is truncated", base + position)
            val n = minOf(length - done, end - position)
            buffer.copyInto(into, offset + done, position, position + n)
            position += n
            done += n
        }
    }

    /** True if no byte remains in the buffer or the source. */
    public fun atEnd(): Boolean = !ensure(1)

    /** Skip zero bytes; true if the input ended with them, false if another byte follows. */
    public fun skipZeros(): Boolean {
        while (ensure(1)) {
            while (position < end) if (buffer[position].toInt() == 0) position++ else return false
        }
        return true
    }

    /** Stream offset of the next unread byte. */
    public val streamPosition: Long get() = base + position

    private companion object {
        const val FIRST_READ = 4 * 1024
    }
}
