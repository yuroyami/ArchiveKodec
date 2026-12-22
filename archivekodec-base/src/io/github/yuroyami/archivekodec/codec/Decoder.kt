package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * The decoding half of a [Codec]. A reader that only decodes holds a [Decoder], so it never
 * keeps an encoder. Register one with [CodecRegistry.withDecoder].
 *
 * Calling a decoder is stable. Implementing one requires opting in to
 * [ArchiveKodecImplementationApi], because members may be added to this interface.
 */
@SubclassOptInRequired(ArchiveKodecImplementationApi::class)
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
     * [ArchiveLimits.maxUncompressedBytes] for outputs above its 16 GiB default.
     *
     * This is [decompress] with a source over [data], so a codec that streams holds only its window
     * of the output, which may then be larger than memory.
     *
     * @throws ArchiveException for the framing, decoding, integrity and limit failures documented by [decompress],
     *   and for failures the sink reports. Output written before a failure stays written.
     */
    @Throws(ArchiveException::class)
    public fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long =
        decompress(ByteSource.of(data), sink, limits)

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
     * not override this read the whole input first, decode it into one array and write that, which
     * is also this default.
     *
     * @throws ArchiveException for the failures documented by [decompress], and for failures
     *   the source or the sink reports. Output written before a failure stays written.
     */
    @Throws(ArchiveException::class)
    public fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val out = decompress((source as? ArraySource)?.whole() ?: source.readRemaining(), limits)
        if (out.isNotEmpty()) sink.write(out, 0, out.size)
        return out.size.toLong()
    }

    /**
     * The decoded bytes of the stream in [source], for a caller that reads them piece by piece,
     * such as a parser or another decoder. [limits] are checked as the output is produced, and
     * a failure of the stream is thrown by the read that reaches it. The result ends with -1
     * once the stream has passed all its checks. Closing it closes [source].
     *
     * Codecs that work in blocks or steps decode one at a time as the caller reads: DEFLATE,
     * Deflate64, zlib, gzip, bzip2, zstd, LZ4 frames, LZMA, LZMA2, xz, lzip, lzop and Unix
     * compress. Codecs that do not override this decode the whole stream into memory on the first
     * read, which is also this default.
     */
    public fun source(source: ByteSource, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteSource = object : ByteSource {
        private var decoded: ByteSource? = null

        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            val bytes = decoded ?: run {
                val out = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(64 * 1024)
                decompress(source, ByteSink { bytes, from, count -> out.append(bytes, from, count) }, limits)
                ByteSource.of(out.takeByteArray()).also { decoded = it }
            }
            return bytes.read(into, offset, length)
        }

        override fun close() {
            decoded = ByteSource.of(ByteArray(0))
            source.close()
        }
    }

    /**
     * Decode with [ArchiveLimits.DEFAULT], including from Java and Swift.
     * @throws ArchiveException for the framing, decoding, integrity and limit failures documented by [decompress].
     */
    @Throws(ArchiveException::class)
    public fun decompress(data: ByteArray): ByteArray = decompress(data, ArchiveLimits.DEFAULT)
}
