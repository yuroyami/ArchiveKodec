package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi

/**
 * The encoding half of a [Codec]. A writer that only encodes holds an [Encoder]. Register one
 * with [CodecRegistry.withEncoder].
 *
 * Calling an encoder is stable. Implementing one requires opting in to
 * [ArchiveKodecImplementationApi], because members may be added to this interface.
 */
@SubclassOptInRequired(ArchiveKodecImplementationApi::class)
public interface Encoder {
    /** Which codec this encodes. */
    public val id: CodecId

    /**
     * The compression levels this encoder takes as [LevelOptions], numbered as its reference
     * tool numbers them, or null if it has none. DEFLATE, zlib and gzip take 0 to 12 (10 to 12 as libdeflate's near-optimal levels), bzip2 1 to
     * 9, LZ4 1 to 12, LZMA, LZMA2, xz and lzip 0 to 9, zstd -7 to 22, PPMd 1 to 9, brotli 0
     * to 11, lzop and LZO1X 1 to 9, and LZX and XPRESS Huffman 1 to 100.
     */
    public val levels: IntRange? get() = null

    /**
     * Compress [data] fully in memory.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    public fun compress(data: ByteArray): ByteArray

    /**
     * Compress [data] with encoder [options]. Built-in DEFLATE, zlib and gzip take
     * [io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions] and LZ4 takes
     * [io.github.yuroyami.archivekodec.codec.lz4.Lz4Options], bzip2 takes
     * [io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options], LZW takes
     * [io.github.yuroyami.archivekodec.codec.lzw.LzwOptions], PackBits takes
     * [io.github.yuroyami.archivekodec.codec.packbits.PackBitsOptions], brotli takes
     * [io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions] and LZX takes
     * [io.github.yuroyami.archivekodec.codec.lzx.LzxOptions]. Every encoder with [levels]
     * also takes [LevelOptions]. The default rejects all options.
     *
     * @throws IllegalArgumentException if this codec does not take [options]' class or a setting.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun compress(data: ByteArray, options: CodecOptions): ByteArray =
        throw IllegalArgumentException("$id takes no compression options, not ${options::class.simpleName}")

    /**
     * Check that this encoder takes [options], without encoding anything, so that a writer can
     * refuse an entry before it writes the entry's header. An encoder that takes options
     * overrides this and [compress] with options; the default rejects all options.
     *
     * @throws IllegalArgumentException if this codec does not take [options]' class or a setting.
     */
    @Throws(IllegalArgumentException::class)
    public fun check(options: CodecOptions) {
        throw IllegalArgumentException("$id takes no compression options, not ${options::class.simpleName}")
    }

    /**
     * Open a streaming encoder that writes its compressed output to [sink]; see
     * [EncoderSession]. Every built-in codec but raw Snappy, whose length comes first, encodes in
     * pieces as the input arrives, so the input may be larger than memory. Raw Snappy and codecs
     * that do not override this keep the input and compress it at [EncoderSession.finish], which is
     * also this default.
     */
    public fun encoder(sink: ByteSink): EncoderSession = BufferingEncoderSession({ compress(it) }, sink)

    /**
     * Open a streaming encoder with encoder [options], as [compress] with options takes them.
     * @throws IllegalArgumentException if this codec does not accept [options].
     */
    @Throws(IllegalArgumentException::class)
    public fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        // Fail on unsuitable options now, not at finish.
        check(options)
        return BufferingEncoderSession({ compress(it, options) }, sink)
    }
}
