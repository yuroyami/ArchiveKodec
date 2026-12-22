@file:JvmName("ArchiveKodecIo")

package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlinx.io.IOException
import kotlinx.io.Buffer
import kotlinx.io.RawSink
import kotlinx.io.RawSource
import kotlinx.io.readByteArray
import kotlin.jvm.JvmName
import kotlin.jvm.JvmOverloads

/**
 * kotlinx-io convenience adapters for ArchiveKodec: drain a `RawSource` to a
 * `ByteArray`, wrap one as an in-memory [RandomAccessSource], and run a [Codec] over
 * a source. They live in a separate artifact so the kotlinx-io dependency never
 * reaches the core or consumers who only want the codecs.
 *
 * The functions that take both a `RawSource` and a `RawSink` stream, so neither side has to fit
 * in memory. Those that return an array hold it whole. For a seekable file, use
 * [FileRandomAccessSource].
 *
 * Filesystem access (Android SAF, the iOS sandbox) stays the consumer's concern.
 * These helpers operate on whatever source the app already holds.
 */

/**
 * Drain a [RawSource] fully into a `ByteArray` from its current position.
 * Java calls `ArchiveKodecIo.readAllBytes(source)`.
 * The caller retains ownership and must close it, including when reading fails.
 * This function does not synchronize access to the source.
 *
 * @throws ArchiveIOException if the source reports an IO failure.
 * @throws IllegalStateException if the source is closed or the buffered byte count
 *   reaches kotlinx-io's ByteArray ceiling (`Int.MAX_VALUE`).
 */
@Throws(ArchiveException::class)
public fun RawSource.readAllBytes(): ByteArray {
    val buffer = Buffer()
    try {
        while (readAtMostTo(buffer, CHUNK) != -1L) { /* keep pulling until exhausted */ }
        return buffer.readByteArray()
    } catch (error: IOException) {
        throw ArchiveIOException("source read failed: ${error.message}", error)
    }
}

/**
 * Read the remaining bytes of a [RawSource] into memory and wrap them as a seekable source.
 * The caller retains ownership of the original source and must close it on success
 * or failure. Closing the returned snapshot does not close the original source.
 * This function does not synchronize access to the original source.
 *
 * @throws ArchiveIOException if the source reports an IO failure.
 * @throws IllegalStateException if the source is closed or the remaining bytes
 *   reach kotlinx-io's ByteArray ceiling (`Int.MAX_VALUE`).
 */
@Throws(ArchiveException::class)
public fun RawSource.toRandomAccessSource(): RandomAccessSource =
    ByteArrayRandomAccessSource(readAllBytes())

/**
 * Compress all bytes drained from [source]'s current position.
 * The caller owns [source] and must close it on success or failure.
 * This function does not synchronize access to [source].
 *
 * @throws ArchiveIOException if the source reports an IO failure.
 * @throws IllegalStateException if the source is closed or the input cannot be
 *   materialized by [readAllBytes].
 * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if compressed output cannot fit in one ByteArray.
 * @throws ArchiveException if a custom codec reports another archive failure.
 */
@Throws(ArchiveException::class)
public fun Codec.compress(source: RawSource): ByteArray = compress(source.readAllBytes())

/**
 * Decompress all bytes drained from [source]'s current position, enforcing [limits].
 * Java calls `ArchiveKodecIo.decompress(codec, source)` with default limits, or
 * supplies an explicit policy as the third argument.
 * The caller owns [source] and must close it on success or failure.
 * This function does not synchronize access to [source].
 *
 * @throws ArchiveIOException if the source reports an IO failure.
 * @throws IllegalStateException if the source is closed or the input cannot be
 *   materialized by [readAllBytes].
 * @throws io.github.yuroyami.archivekodec.base.ArchiveFormatException for malformed framing, invalid sizes or failed integrity checks.
 * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed DEFLATE data.
 * @throws io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException for an unsupported format feature or dictionary.
 * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if decoding exceeds [limits].
 * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if decoded output cannot fit in one ByteArray.
 * @throws ArchiveException if a custom codec reports another archive failure.
 */
@Throws(ArchiveException::class)
@JvmOverloads
public fun Codec.decompress(
    source: RawSource,
    limits: ArchiveLimits = ArchiveLimits.DEFAULT,
): ByteArray = decompress(source.readAllBytes(), limits)

/**
 * Decompress all bytes drained from [source]'s current position into [sink], enforcing
 * [limits] before every write; return the number of bytes written. Input and output stream, so
 * memory stays near the codec's window (see [Codec.decompress] with a `ByteSource` and a
 * `ByteSink`). The caller owns both and must close them;
 * the sink is flushed but not closed. Output written before a failure stays written.
 *
 * @throws ArchiveIOException if the source or sink reports an IO failure.
 * @throws ArchiveException for the decoding, integrity and limit failures of [Codec.decompress].
 */
@Throws(ArchiveException::class)
@JvmOverloads
public fun Codec.decompress(
    source: RawSource,
    sink: RawSink,
    limits: ArchiveLimits = ArchiveLimits.DEFAULT,
): Long {
    val written = decompress(source.asByteSource(), sink.asByteSink(), limits)
    sink.flushOrThrow()
    return written
}

/**
 * Compress all bytes drained from [source]'s current position and write them to [sink] as they
 * are produced; return the compressed size. This is a streaming [Codec.encoder], so memory stays
 * near the codec's window or block, and the output can differ from the array form's. The caller
 * owns both and must close them; the sink is flushed but not closed.
 *
 * @throws ArchiveIOException if the source or sink reports an IO failure.
 */
@Throws(ArchiveException::class)
public fun Codec.compress(source: RawSource, sink: RawSink): Long {
    val input = source.asByteSource()
    val output = sink.asByteSink()
    var written = 0L
    encoder(ByteSink { bytes, offset, length ->
        output.write(bytes, offset, length)
        written += length
    }).use { session ->
        val chunk = ByteArray(CHUNK.toInt())
        while (true) {
            val n = input.read(chunk, 0, chunk.size)
            if (n < 0) break
            session.write(chunk, 0, n)
        }
        session.finish()
    }
    sink.flushOrThrow()
    return written
}

/**
 * This source as the [ByteSource] that streaming decoders read. Closing the result closes this
 * source, and an [IOException] from it becomes an [ArchiveIOException].
 */
public fun RawSource.asByteSource(): ByteSource = object : ByteSource {
    private val buffer = Buffer()

    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        try {
            while (buffer.exhausted()) if (readAtMostTo(buffer, maxOf(length.toLong(), CHUNK)) == -1L) return -1
        } catch (error: IOException) {
            throw ArchiveIOException("source read failed: ${error.message}", error)
        }
        return buffer.readAtMostTo(into, offset, offset + length)
    }

    override fun close() = try {
        this@asByteSource.close()
    } catch (error: IOException) {
        throw ArchiveIOException("source close failed: ${error.message}", error)
    }
}

/**
 * This sink as the [ByteSink] that encoders and decoders write to. The caller still owns this
 * sink and flushes and closes it. An [IOException] from it becomes an [ArchiveIOException].
 */
public fun RawSink.asByteSink(): ByteSink {
    val buffer = Buffer()
    return ByteSink { bytes, offset, length ->
        buffer.write(bytes, offset, offset + length)
        try {
            write(buffer, buffer.size)
        } catch (error: IOException) {
            throw ArchiveIOException("sink write failed: ${error.message}", error)
        }
    }
}

private fun RawSink.flushOrThrow() = try {
    flush()
} catch (error: IOException) {
    throw ArchiveIOException("sink flush failed: ${error.message}", error)
}

private const val CHUNK = 64L * 1024
