package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * The decoding half of a [Codec]. A reader that only decodes holds a [Decoder], so it never
 * keeps an encoder. Register one with [CodecRegistry.withDecoder].
 *
 * Calling a decoder is stable. Implementing one requires opting in to
 * [ExperimentalArchiveImplementation], because members may be added to this interface.
 */
@SubclassOptInRequired(ExperimentalArchiveImplementation::class)
public interface Decoder {
    /** Which codec this decodes. */
    public val id: CodecId

    /**
     * Decompress [data] fully in memory, enforcing [limits].
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveFormatException for malformed framing, inconsistent sizes or failed integrity checks.
     * @throws io.github.yuroyami.archivekodec.codec.deflate.InflateException for malformed or truncated DEFLATE data.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException if decoding needs an unsupported format feature or dictionary.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if an output or compression-ratio limit is exceeded.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    public fun decompress(data: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray

    /**
     * Decompress [data], writing the output to [sink] in chunks rather than returning it,
     * and return the number of bytes written. [limits] are checked before every write, so
     * the sink never receives more than they allow; raise
     * [ArchiveLimits.maxUncompressedBytes] for outputs above its 2 GiB default.
     *
     * DEFLATE, Deflate64, zlib and gzip stream, holding at most about 1 MiB of output at a time, so
     * the output may be larger than memory. Other codecs decode fully in memory first and
     * then write the result, which is also this default.
     *
     * @throws ArchiveException for the framing, decoding, integrity and limit failures documented by [decompress],
     *   and for failures the sink reports. Output written before a failure stays written.
     */
    @Throws(ArchiveException::class)
    public fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long {
        val out = decompress(data, limits)
        if (out.isNotEmpty()) sink.write(out, 0, out.size)
        return out.size.toLong()
    }

    /**
     * Decompress the stream read from [source], writing the output to [sink], and return the
     * number of bytes written. [limits] are checked before every write; the ratio is measured
     * against the compressed bytes read so far.
     *
     * Every built-in codec but raw Snappy reads its input as it needs it and writes its output as
     * it is produced, so neither side has to fit in memory: memory stays near a window, a block, a
     * dictionary, a model or a code table, within [ArchiveLimits.maxDecoderMemory]. Raw LZMA2 names
     * no dictionary, so it keeps that limit's worth of history and fails on a match that reaches
     * further back. Raw Snappy, whose copies may reach the start of the output, and codecs that do
     * not override this read the whole input first and decode it as [decompress] with a sink
     * does, which is also this default.
     *
     * @throws ArchiveException for the failures documented by [decompress], and for failures
     *   the source or the sink reports. Output written before a failure stays written.
     */
    @Throws(ArchiveException::class)
    public fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(64 * 1024)
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val n = source.read(chunk, 0, chunk.size)
            if (n < 0) break
            input.append(chunk, 0, n)
        }
        return decompress(input.takeByteArray(), sink, limits)
    }

    /**
     * Decode with [ArchiveLimits.DEFAULT], including from Java and Swift.
     * @throws ArchiveException for the framing, decoding, integrity and limit failures documented by [decompress].
     */
    @Throws(ArchiveException::class)
    public fun decompress(data: ByteArray): ByteArray = decompress(data, ArchiveLimits.DEFAULT)
}
