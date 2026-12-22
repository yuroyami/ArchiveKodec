package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * A streaming encoder: [write] uncompressed bytes in pieces of any size, and the compressed
 * stream goes to the [ByteSink] the session was opened with as it is produced. [finish] ends
 * the stream; a session is single use and not thread-safe. [Codec.encoder] opens one.
 *
 * A session is itself a [ByteSink], so it can stand where compressed output should go:
 * `TarStreamWriter(Codecs.GZIP.encoder(sink))` writes a `.tar.gz`. Closing it frees what it holds
 * and does not end the stream, so call [finish] first when the output matters. The sink it was
 * opened with stays open.
 *
 * Threads: not thread-safe; use it from one thread at a time, `close` included (docs/threads.md).
 */
public interface EncoderSession : ByteSink, AutoCloseable {
    /**
     * Encode `bytes[offset, offset + length)`. The array is not kept after this returns.
     * @throws ArchiveException if the sink fails.
     * @throws IllegalStateException after [finish].
     */
    @Throws(ArchiveException::class)
    override fun write(bytes: ByteArray, offset: Int, length: Int)

    /** Encode all of [bytes]. */
    @Throws(ArchiveException::class)
    public fun write(bytes: ByteArray): Unit = write(bytes, 0, bytes.size)

    /**
     * Make everything written so far decodable from what the sink has received, for codecs
     * that can (a DEFLATE sync flush); others write nothing until [finish].
     * @throws ArchiveException if the sink fails.
     */
    @Throws(ArchiveException::class)
    public fun flush()

    /**
     * [flush], and nothing written after it refers to input before it: a DEFLATE full flush, or a
     * new independent frame or block. A stream can then be cut and resumed at this point, and an
     * error in earlier output does not spread past it. DEFLATE, zlib, gzip, Deflate64, zstd,
     * LZ4, LZMA2, xz, lzip, bzip2, lzop and framed Snappy sessions support it.
     * @throws ArchiveException if the sink fails.
     * @throws UnsupportedOperationException for a session that cannot drop its history mid-stream.
     */
    @Throws(ArchiveException::class)
    public fun fullFlush(): Unit = throw UnsupportedOperationException("this encoder cannot drop its history mid-stream")

    /**
     * End the stream: encode what is buffered and write the trailer. Later calls do nothing.
     * @throws ArchiveException if the sink fails.
     */
    @Throws(ArchiveException::class)
    public fun finish()

    /**
     * Free what the session holds, finished or not. An unfinished stream stays cut short. The
     * default does nothing, which is right for a session that holds only arrays.
     */
    override fun close() {}
}

/**
 * The session [Codec.encoder] opens for a codec without a streaming encoder: it keeps the
 * whole input and compresses it at [finish], so it needs memory for both.
 */
internal class BufferingEncoderSession(
    private val encode: (ByteArray) -> ByteArray,
    private val sink: ByteSink,
) : EncoderSession {
    private val input = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(4096)
    private var finished = false

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        check(!finished) { "the session is finished" }
        input.append(bytes, offset, length)
    }

    override fun flush() {}

    override fun finish() {
        if (finished) return
        finished = true
        val out = encode(input.takeByteArray())
        sink.write(out, 0, out.size)
    }
}

/**
 * The session for a format whose frames or members may be concatenated, which its decoders
 * join into one output: each [chunk] bytes of input is encoded as one complete frame as soon
 * as it is full, so memory stays near one chunk. Matches do not reach across frames, which costs
 * a little compression against one frame of everything. Empty input still gets one frame.
 */
@ArchiveKodecSpi public class ChunkedEncoderSession(
    private val chunk: Int,
    private val encode: (ByteArray) -> ByteArray,
    private val sink: ByteSink,
) : EncoderSession, IndependentChunks {
    override val chunkSize: Int get() = chunk

    /** [finish] writes one empty frame for empty input. */
    override val encodesEmptyInput: Boolean get() = true

    override fun start(): ByteArray = ByteArray(0)

    override fun encodeChunk(data: ByteArray): EncodedChunk = EncodedChunk(encode(data), data.size)

    override fun end(chunks: List<EncodedChunk>): ByteArray = ByteArray(0)

    // Grows by doubling up to [chunk], so a large chunk costs nothing until input fills it.
    private var buffer = ByteArray(minOf(chunk, 1 shl 16))
    private var size = 0
    private var wroteAny = false
    private var finished = false

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        check(!finished) { "the session is finished" }
        require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
        var at = offset
        val end = offset + length
        while (at < end) {
            if (size == buffer.size) buffer = buffer.copyOf(minOf(chunk, buffer.size * 2))
            val n = minOf(end - at, buffer.size - size)
            bytes.copyInto(buffer, size, at, at + n)
            size += n
            at += n
            if (size == chunk) emit()
        }
    }

    /** Ends the current frame early, so everything written so far is decodable. */
    override fun flush() {
        check(!finished) { "the session is finished" }
        if (size > 0) emit()
    }

    /** Frames never refer to each other, so this is [flush]. */
    override fun fullFlush(): Unit = flush()

    override fun finish() {
        if (finished) return
        finished = true
        if (size > 0 || !wroteAny) emit()
    }

    private fun emit() {
        val out = encode(buffer.copyOf(size))
        sink.write(out, 0, out.size)
        size = 0
        wroteAny = true
    }
}
