package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * An encoder session whose output is a run of chunks encoded independently: [start], then
 * [encodeChunk] of each [chunkSize]-byte piece of the input in order (the last may be shorter),
 * then [end] over every chunk's result. Written through the session, the same input gives the
 * same bytes. archivekodec-parallel encodes the chunks at once.
 */
@InternalArchiveKodecApi public interface IndependentChunks {
    /** Input bytes per chunk; only the last chunk is shorter. */
    public val chunkSize: Int

    /** Whether empty input still encodes one empty chunk (a frame), rather than none. */
    public val encodesEmptyInput: Boolean

    /** The bytes before the first chunk. */
    public fun start(): ByteArray

    /** One chunk on its own; safe to call from several threads at once. */
    public fun encodeChunk(data: ByteArray): EncodedChunk

    /** The bytes after the last chunk, from every chunk's result in order. */
    public fun end(chunks: List<EncodedChunk>): ByteArray
}

/** One chunk's output, and the [record] (if any) that [IndependentChunks.end] needs of it. */
@InternalArchiveKodecApi public class EncodedChunk(
    public val bytes: ByteArray,
    public val inputSize: Int,
    public val record: Long = 0,
)

/**
 * A decoder that can find where a stream's independent parts start and end, and how much each
 * declares it decodes to, without decoding them. archivekodec-parallel decodes the parts at once.
 */
@InternalArchiveKodecApi public interface SplittableDecoder {
    /**
     * The parts of [data], in order, or null when it cannot split them with every part's
     * decoded size declared: the caller then decodes the whole stream as usual. A part that
     * is malformed makes this null too, so the usual decoder reports it.
     */
    public fun parts(data: ByteArray): List<StreamPart>?

    /** Decode one part under [limits]; it must give exactly its declared size. */
    public fun decodePart(data: ByteArray, part: StreamPart, limits: ArchiveLimits): ByteArray
}

/**
 * Bytes [start] until [end] of a stream, which decode to [decodedSize] bytes on their own, and
 * the [record] (if any) the decoder needs to decode them, such as an xz block's unpadded size.
 */
@InternalArchiveKodecApi public class StreamPart(
    public val start: Int,
    public val end: Int,
    public val decodedSize: Long,
    public val record: Long = 0,
)
