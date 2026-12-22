package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * An encoder session that can also encode its input as a run of independent chunks: [start], then
 * [encodeChunk] of each [chunkSize]-byte piece of the input in order (the last may be shorter),
 * then [end] over every chunk's result. The session itself may write one unit for all input, which
 * is smaller. archivekodec-parallel encodes the chunks at once.
 */
@ArchiveKodecSpi public interface IndependentChunks {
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
@ArchiveKodecSpi public class EncodedChunk(
    public val bytes: ByteArray,
    public val inputSize: Int,
    public val record: Long = 0,
)

/**
 * A decoder that can find where a stream's independent parts start and end, and how much each
 * declares it decodes to, without decoding them. archivekodec-parallel decodes the parts at once,
 * and decodes the whole stream as usual if any part fails, so a wrong split costs time only.
 */
@ArchiveKodecSpi public interface SplittableDecoder {
    /**
     * The parts of [data], in order, or null when it cannot split them: the caller then decodes
     * the whole stream as usual. A part that is malformed makes this null too, so the usual
     * decoder reports it. Either every part declares its decoded size, or none does and the
     * format bounds each part's (bzip2: a block gives at most 46 MB).
     */
    public fun parts(data: ByteArray): List<StreamPart>?

    /** Decode one part under [limits]; it must give exactly its declared size, if it declares one. */
    @Throws(ArchiveException::class)
    public fun decodePart(data: ByteArray, part: StreamPart, limits: ArchiveLimits): ByteArray
}

/**
 * Bytes [start] until [end] of a stream, which decode to [decodedSize] bytes on their own
 * ([UNKNOWN_SIZE] when the format does not say), and the [record] (if any) the decoder needs
 * to decode them, such as an xz block's unpadded size.
 */
@ArchiveKodecSpi public class StreamPart(
    public val start: Int,
    public val end: Int,
    public val decodedSize: Long,
    public val record: Long = 0,
) {
    public companion object {
        /** The [decodedSize] of a part whose format does not declare it. */
        public const val UNKNOWN_SIZE: Long = -1
    }
}
