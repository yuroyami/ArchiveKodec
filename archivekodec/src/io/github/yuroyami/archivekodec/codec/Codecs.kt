package io.github.yuroyami.archivekodec.codec

import kotlin.jvm.JvmField
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Encoder
import io.github.yuroyami.archivekodec.codec.deflate.Deflate
import io.github.yuroyami.archivekodec.wrapper.GzipHeader
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.lzma.Lzma2
import io.github.yuroyami.archivekodec.codec.lzma.LzmaAlone
import io.github.yuroyami.archivekodec.codec.lzma.Xz
import io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder
import io.github.yuroyami.archivekodec.codec.brotli.BrotliEncoder
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdZip
import io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder
import io.github.yuroyami.archivekodec.codec.zstd.ZstdEncoder
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.codec.lz4.Lz4
import io.github.yuroyami.archivekodec.codec.snappy.Snappy
import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.lzw.LzwOptions
import io.github.yuroyami.archivekodec.codec.packbits.PackBits
import io.github.yuroyami.archivekodec.codec.packbits.PackBitsOptions
import io.github.yuroyami.archivekodec.codec.palmdoc.PalmDoc
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.wrapper.Gzip
import io.github.yuroyami.archivekodec.wrapper.Zlib

/**
 * Built-in codec implementations, each adapting a low-level engine
 * ([Deflate]/[Inflate], [Gzip], [Zlib], [Store]) to the [Codec] contract.
 * Lookups delegate to [CodecRegistry.DEFAULT]. Customize an immutable registry
 * with [CodecRegistry.with] and pass it to a ZIP reader to replace these engines.
 */
public object Codecs {

    /** Identity transform; decompression still enforces the supplied limits. */
    @JvmStatic
    public val STORE: Codec get() = Store

    /** Raw DEFLATE without a wrapper header or checksum. */
    @JvmStatic
    public val DEFLATE: Codec get() = DeflateCodec

    /**
     * Raw Deflate64 (PKWARE "enhanced deflate", ZIP method 9). Decoding and encoding both use
     * the 64 KiB window and matches up to 65,538 bytes, so the output is not plain DEFLATE.
     */
    @JvmStatic
    public val DEFLATE64: Codec get() = Deflate64Codec

    /**
     * bzip2 at block size level 9, or the level of
     * [io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options]. Decoding accepts any level, concatenated streams
     * and randomised blocks, and verifies the block and stream CRCs.
     */
    @JvmStatic
    public val BZIP2: Codec get() = Bzip2Codec

    /**
     * The `.lzma` ("LZMA alone") format: a 13-byte header, then one LZMA stream. Decoding
     * accepts a known size or an end marker; encoding writes the size and no marker, with a
     * dictionary of the input size rounded up, at most 8 MiB.
     * ZIP readers decode method 14's own framing through this codec's registration.
     */
    @JvmStatic
    public val LZMA: Codec get() = LzmaCodec

    /** Raw LZMA2 chunks, as 7z stores them; decoding allows any dictionary distance, encoding uses at most 8 MiB. */
    @JvmStatic
    public val LZMA2: Codec get() = Lzma2Codec

    /**
     * The .xz container. Decoding verifies CRC-32, CRC-64 and SHA-256 checks and the index,
     * accepts concatenated streams, the delta filter and the x86, PowerPC, IA-64, ARM,
     * ARM-Thumb, SPARC and ARM64 branch filters, and refuses RISC-V by name. Encoding
     * writes one LZMA2 block with a CRC-64 check and a dictionary of at most 8 MiB.
     */
    @JvmStatic
    public val XZ: Codec get() = XzCodec

    /**
     * lzip (`.lz`, version 1): LZMA members ending with an end marker, each with a CRC-32, data
     * size and member size trailer. Decoding joins concatenated members and checks every
     * trailer; encoding writes one member with a dictionary of at most 8 MiB.
     */
    @JvmStatic
    public val LZIP: Codec get() = LzipCodec

    /**
     * Unix `compress` (`.Z`): LZW with codes of 9 up to 16 bits, least significant bit first.
     * Decoding accepts maximum widths 10 to 16 (9 is refused) and block mode on or off.
     * Encoding uses 16 bits and block mode, clearing the table when the ratio stops improving,
     * as ncompress does.
     */
    @JvmStatic
    public val COMPRESS: Codec get() = CompressCodec

    /**
     * lzop (`.lzo`): LZO1X blocks of up to 64 MiB with Adler-32 or CRC-32 checks of either side.
     * Decoding checks the header and every block checksum and refuses filters and multi-part
     * files. Encoding writes 256 KiB blocks with greedy LZO1X matches and Adler-32 checks.
     */
    @JvmStatic
    public val LZOP: Codec get() = LzopCodec

    /**
     * Zstandard (RFC 8878). Decoding handles every block and table mode, repeat offsets,
     * skippable and concatenated frames, and verifies the xxHash64 content checksum;
     * dictionary frames are refused. Encoding writes one frame with predefined tables and a
     * window of at most 8 MiB, the most RFC 8878 asks a decoder to support.
     */
    @JvmStatic
    public val ZSTD: Codec get() = ZstdCodec

    /**
     * Brotli (RFC 7932), as in `Content-Encoding: br`. Decoding handles every meta-block
     * kind, context modelling, block switching and the built-in static dictionary, which
     * is inflated on first use. Encoding writes valid streams without context modelling or
     * dictionary references, so it compresses less than the reference encoder.
     */
    @JvmStatic
    public val BROTLI: Codec get() = BrotliCodec

    /**
     * PPMd var.I revision 1 in ZIP's framing (method 98): a two-byte header with the model
     * order, memory and restore method, then the coded data and an end marker. Decoding
     * supports the restart and cut-off restore methods; encoding uses order 6, up to 16 MiB
     * of model memory and restart. 7z's PPMd var.H is read by the 7z reader itself.
     */
    @JvmStatic
    public val PPMD: Codec get() = PpmdCodec

    /** Gzip framing; decoding concatenates members and also accepts one zlib stream. */
    @JvmStatic
    public val GZIP: Codec get() = GzipCodec

    /**
     * Zlib framing with Adler-32 validation. Options may set a preset dictionary; decoding one
     * needs `Zlib.decompress(stream, limits, dictionary)`, since this codec takes none.
     */
    @JvmStatic
    public val ZLIB: Codec get() = ZlibCodec

    /** LZ4 frame codec; decoding supports linked blocks and concatenated frames. */
    @JvmStatic
    public val LZ4: Codec get() = Lz4Codec

    /** Snappy raw-block codec with greedy back-reference compression. */
    @JvmStatic
    public val SNAPPY: Codec get() = SnappyCodec

    /** Standard Snappy framing with per-chunk CRC-32C validation; [SNAPPY] handles raw blocks. */
    @JvmStatic
    public val SNAPPY_FRAMED: Codec get() = SnappyFramedCodec

    /**
     * LZW in the form of PDF's `LZWDecode` with `EarlyChange` 1 and of TIFF compression 5. Encoding
     * takes [LzwOptions] for the GIF and old-style TIFF forms; [Lzw] decodes them, with an expected size.
     */
    @JvmStatic
    public val LZW: Codec get() = LzwCodec

    /**
     * TIFF's PackBits. Encoding takes [PackBitsOptions] for PDF's `RunLengthDecode`; [PackBits]
     * decodes it, with an expected size.
     */
    @JvmStatic
    public val PACKBITS: Codec get() = PackbitsCodec

    /** PalmDOC compression of one PalmDOC or MOBI text record. */
    @JvmStatic
    public val PALMDOC: Codec get() = PalmdocCodec

    /** The codec for [id], or null if not yet implemented. */
    @JvmStatic
    public fun byId(id: CodecId): Codec? = CodecRegistry.DEFAULT.byId(id)

    /**
     * Look up a [CodecId.displayName], ignoring case. Unknown or unavailable names
     * return null. Names are codec identifiers, not HTTP Content-Encoding aliases;
     * `deflate` selects raw DEFLATE and `snappy` selects raw Snappy blocks.
     */
    @JvmStatic
    public fun byName(name: String): Codec? = CodecRegistry.DEFAULT.byName(name)

    /**
     * Decoder for a compressed-stream [format], or null for containers, unknown
     * formats and unavailable codecs. [ArchiveFormat.SNAPPY] selects framed Snappy.
     */
    @JvmStatic
    public fun byFormat(format: ArchiveFormat): Codec? = CodecRegistry.formatCodec(format)?.let { CodecRegistry.DEFAULT.byId(it) }

    /** Ids of the codecs available right now. */
    @JvmStatic
    public val implemented: List<CodecId> get() = CodecRegistry.DEFAULT.implemented
}

private fun deflateOptions(id: CodecId, options: CodecOptions): DeflateOptions =
    options as? DeflateOptions ?: throw IllegalArgumentException("$id takes DeflateOptions, not ${options::class.simpleName}")

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of [Codecs.DEFLATE]. */
internal object DeflateDecoding : Decoder {
    override val id = CodecId.DEFLATE
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Inflate.inflate(data, limits)
    override fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long = Inflate.inflateTo(data, limits, sink)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        val output = io.github.yuroyami.archivekodec.codec.deflate.Inflate.Output(limits, Int.MAX_VALUE, sink = sink, reserveInputSize = false)
        io.github.yuroyami.archivekodec.codec.deflate.Inflate.inflateFrom(input, output)
        if (!input.atEnd()) throw io.github.yuroyami.archivekodec.ArchiveFormatException("deflate: trailing bytes after stream", input.streamPosition)
        return output.finish()
    }
}

internal object DeflateEncoding : Encoder {
    override val id = CodecId.DEFLATE
    override fun compress(data: ByteArray): ByteArray = Deflate.encode(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Deflate.encode(data, deflateOptions(id, options))
    override fun encoder(sink: ByteSink): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.DeflateEncoderSession(DeflateOptions.DEFAULT, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.DeflateEncoderSession(deflateOptions(id, options), sink)
}

internal object DeflateCodec : Codec, BuiltinCodec, Decoder by DeflateDecoding, Encoder by DeflateEncoding {
    override val id = CodecId.DEFLATE
    override val decoding: Decoder get() = DeflateDecoding
    override val encoding: Encoder get() = DeflateEncoding
}

/** The implementation of [Codecs.DEFLATE64]. */
internal object Deflate64Decoding : Decoder {
    override val id = CodecId.DEFLATE64
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Inflate.inflate64(data, limits)
    override fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long = Inflate.inflateTo(data, limits, sink, deflate64 = true)
}

internal object Deflate64Encoding : Encoder {
    override val id = CodecId.DEFLATE64
    override fun compress(data: ByteArray): ByteArray = Deflate.encode64(data)
}

internal object Deflate64Codec : Codec, BuiltinCodec, Decoder by Deflate64Decoding, Encoder by Deflate64Encoding {
    override val id = CodecId.DEFLATE64
    override val decoding: Decoder get() = Deflate64Decoding
    override val encoding: Encoder get() = Deflate64Encoding
}

/** The implementation of [Codecs.BZIP2]. */
internal object Bzip2Decoding : Decoder {
    override val id = CodecId.BZIP2
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Bzip2Decoder.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Bzip2Decoder.decompress(source, sink, limits)
}

internal object Bzip2Encoding : Encoder {
    override val id = CodecId.BZIP2
    override fun compress(data: ByteArray): ByteArray = Bzip2Encoder.compress(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Bzip2Encoder.compress(
        data, (options as? io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options
            ?: throw IllegalArgumentException("$id takes Bzip2Options, not ${options::class.simpleName}")).level,
    )
    override fun encoder(sink: ByteSink): EncoderSession = io.github.yuroyami.archivekodec.codec.bzip2.Bzip2EncoderSession(9, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession = io.github.yuroyami.archivekodec.codec.bzip2.Bzip2EncoderSession(
        (options as? io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options
            ?: throw IllegalArgumentException("$id takes Bzip2Options, not ${options::class.simpleName}")).level, sink,
    )
}

internal object Bzip2Codec : Codec, BuiltinCodec, Decoder by Bzip2Decoding, Encoder by Bzip2Encoding {
    override val id = CodecId.BZIP2
    override val decoding: Decoder get() = Bzip2Decoding
    override val encoding: Encoder get() = Bzip2Encoding
}

/** The implementation of [Codecs.LZMA]. */
internal object LzmaDecoding : Decoder {
    override val id = CodecId.LZMA
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = LzmaAlone.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzma.LzmaAlone.decompress(source, sink, limits)
}

internal object LzmaEncoding : Encoder {
    override val id = CodecId.LZMA
    override fun compress(data: ByteArray): ByteArray = LzmaAlone.compress(data)
}

internal object LzmaCodec : Codec, BuiltinCodec, Decoder by LzmaDecoding, Encoder by LzmaEncoding {
    override val id = CodecId.LZMA
    override val decoding: Decoder get() = LzmaDecoding
    override val encoding: Encoder get() = LzmaEncoding
}

/** The implementation of [Codecs.LZMA2]. */
internal object Lzma2Decoding : Decoder {
    override val id = CodecId.LZMA2
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Lzma2.decompress(data, limits)
}

internal object Lzma2Encoding : Encoder {
    override val id = CodecId.LZMA2
    override fun compress(data: ByteArray): ByteArray = Lzma2.compress(data)
}

internal object Lzma2Codec : Codec, BuiltinCodec, Decoder by Lzma2Decoding, Encoder by Lzma2Encoding {
    override val id = CodecId.LZMA2
    override val decoding: Decoder get() = Lzma2Decoding
    override val encoding: Encoder get() = Lzma2Encoding
}

/** The implementation of [Codecs.XZ]. */
internal object XzDecoding : Decoder {
    override val id = CodecId.XZ
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Xz.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Xz.decompress(source, sink, limits)
}

internal object XzEncoding : Encoder {
    override val id = CodecId.XZ
    override fun compress(data: ByteArray): ByteArray = Xz.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = Xz.EncoderSession(sink)
}

internal object XzCodec : Codec, BuiltinCodec, Decoder by XzDecoding, Encoder by XzEncoding {
    override val id = CodecId.XZ
    override val decoding: Decoder get() = XzDecoding
    override val encoding: Encoder get() = XzEncoding
}

/** The implementation of [Codecs.ZSTD]. */
internal object ZstdDecoding : Decoder {
    override val id = CodecId.ZSTD
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = ZstdDecoder.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decompress(source, sink, limits)
}

internal object ZstdEncoding : Encoder {
    override val id = CodecId.ZSTD
    override fun compress(data: ByteArray): ByteArray = ZstdEncoder.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = ChunkedEncoderSession(1 shl 20, { compress(it) }, sink)
}

internal object ZstdCodec : Codec, BuiltinCodec, Decoder by ZstdDecoding, Encoder by ZstdEncoding {
    override val id = CodecId.ZSTD
    override val decoding: Decoder get() = ZstdDecoding
    override val encoding: Encoder get() = ZstdEncoding
}

/** The implementation of [Codecs.BROTLI]. */
internal object BrotliDecoding : Decoder {
    override val id = CodecId.BROTLI
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = BrotliDecoder.decompress(data, limits)
}

internal object BrotliEncoding : Encoder {
    override val id = CodecId.BROTLI
    override fun compress(data: ByteArray): ByteArray = BrotliEncoder.compress(data)
}

internal object BrotliCodec : Codec, BuiltinCodec, Decoder by BrotliDecoding, Encoder by BrotliEncoding {
    override val id = CodecId.BROTLI
    override val decoding: Decoder get() = BrotliDecoding
    override val encoding: Encoder get() = BrotliEncoding
}

/** The implementation of [Codecs.PPMD]. */
internal object PpmdDecoding : Decoder {
    override val id = CodecId.PPMD
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = PpmdZip.decompress(data, limits)
}

internal object PpmdEncoding : Encoder {
    override val id = CodecId.PPMD
    override fun compress(data: ByteArray): ByteArray = PpmdZip.compress(data)
}

internal object PpmdCodec : Codec, BuiltinCodec, Decoder by PpmdDecoding, Encoder by PpmdEncoding {
    override val id = CodecId.PPMD
    override val decoding: Decoder get() = PpmdDecoding
    override val encoding: Encoder get() = PpmdEncoding
}

/** The implementation of [Codecs.GZIP]. */
internal object GzipDecoding : Decoder {
    override val id = CodecId.GZIP
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Gzip.decompress(data, limits)
    override fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long = Gzip.decompressTo(data, limits, sink)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Gzip.decompress(source, sink, limits)
}

internal object GzipEncoding : Encoder {
    override val id = CodecId.GZIP
    override fun compress(data: ByteArray): ByteArray = Gzip.compress(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray =
        Gzip.compress(data, GzipHeader.DEFAULT, deflateOptions(id, options))
    override fun encoder(sink: ByteSink): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.GzipEncoderSession(DeflateOptions.DEFAULT, GzipHeader.DEFAULT, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.GzipEncoderSession(deflateOptions(id, options), GzipHeader.DEFAULT, sink)
}

internal object GzipCodec : Codec, BuiltinCodec, Decoder by GzipDecoding, Encoder by GzipEncoding {
    override val id = CodecId.GZIP
    override val decoding: Decoder get() = GzipDecoding
    override val encoding: Encoder get() = GzipEncoding
}

/** The implementation of [Codecs.ZLIB]. */
internal object ZlibDecoding : Decoder {
    override val id = CodecId.ZLIB
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Zlib.decompress(data, limits)
    override fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long = Zlib.decompressTo(data, limits, sink)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Zlib.decompress(source, sink, limits)
}

internal object ZlibEncoding : Encoder {
    override val id = CodecId.ZLIB
    override fun compress(data: ByteArray): ByteArray = Zlib.compress(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Zlib.compress(data, deflateOptions(id, options))
    override fun encoder(sink: ByteSink): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.ZlibEncoderSession(DeflateOptions.DEFAULT, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.ZlibEncoderSession(deflateOptions(id, options), sink)
}

internal object ZlibCodec : Codec, BuiltinCodec, Decoder by ZlibDecoding, Encoder by ZlibEncoding {
    override val id = CodecId.ZLIB
    override val decoding: Decoder get() = ZlibDecoding
    override val encoding: Encoder get() = ZlibEncoding
}

/** The implementation of [Codecs.LZ4]. */
internal object Lz4Decoding : Decoder {
    override val id = CodecId.LZ4
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Lz4.frameDecompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lz4.frameDecompress(source, sink, limits)
}

internal object Lz4Encoding : Encoder {
    override val id = CodecId.LZ4
    override fun compress(data: ByteArray): ByteArray = Lz4.frameCompress(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Lz4.frameCompress(
        data, options as? Lz4Options ?: throw IllegalArgumentException("$id takes Lz4Options, not ${options::class.simpleName}"),
    )
    override fun encoder(sink: ByteSink): EncoderSession = ChunkedEncoderSession(4 shl 20, { compress(it) }, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        compress(ByteArray(0), options)
        return ChunkedEncoderSession(4 shl 20, { compress(it, options) }, sink)
    }
}

internal object Lz4Codec : Codec, BuiltinCodec, Decoder by Lz4Decoding, Encoder by Lz4Encoding {
    override val id = CodecId.LZ4
    override val decoding: Decoder get() = Lz4Decoding
    override val encoding: Encoder get() = Lz4Encoding
}

/** The implementation of [Codecs.SNAPPY]. */
internal object SnappyDecoding : Decoder {
    override val id = CodecId.SNAPPY
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Snappy.decompress(data, limits)
}

internal object SnappyEncoding : Encoder {
    override val id = CodecId.SNAPPY
    override fun compress(data: ByteArray): ByteArray = Snappy.compress(data)
}

internal object SnappyCodec : Codec, BuiltinCodec, Decoder by SnappyDecoding, Encoder by SnappyEncoding {
    override val id = CodecId.SNAPPY
    override val decoding: Decoder get() = SnappyDecoding
    override val encoding: Encoder get() = SnappyEncoding
}

/** The implementation of [Codecs.SNAPPY_FRAMED]. */
internal object SnappyFramedDecoding : Decoder {
    override val id = CodecId.SNAPPY_FRAMED
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Snappy.frameDecompress(data, limits)
}

internal object SnappyFramedEncoding : Encoder {
    override val id = CodecId.SNAPPY_FRAMED
    override fun compress(data: ByteArray): ByteArray = Snappy.frameCompress(data)
}

internal object SnappyFramedCodec : Codec, BuiltinCodec, Decoder by SnappyFramedDecoding, Encoder by SnappyFramedEncoding {
    override val id = CodecId.SNAPPY_FRAMED
    override val decoding: Decoder get() = SnappyFramedDecoding
    override val encoding: Encoder get() = SnappyFramedEncoding
}

/** The implementation of [Codecs.LZW]. */
internal object LzwDecoding : Decoder {
    override val id = CodecId.LZW
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Lzw.decode(data, LzwOptions { this.limits = limits }).output
}

internal object LzwEncoding : Encoder {
    override val id = CodecId.LZW
    override fun compress(data: ByteArray): ByteArray = Lzw.encode(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Lzw.encode(
        data, options as? LzwOptions ?: throw IllegalArgumentException("$id takes LzwOptions, not ${options::class.simpleName}"),
    )
}

internal object LzwCodec : Codec, BuiltinCodec, Decoder by LzwDecoding, Encoder by LzwEncoding {
    override val id = CodecId.LZW
    override val decoding: Decoder get() = LzwDecoding
    override val encoding: Encoder get() = LzwEncoding
}

/** The implementation of [Codecs.PACKBITS]. */
internal object PackbitsDecoding : Decoder {
    override val id = CodecId.PACKBITS
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        PackBits.decode(data, PackBitsOptions { this.limits = limits }).output
}

internal object PackbitsEncoding : Encoder {
    override val id = CodecId.PACKBITS
    override fun compress(data: ByteArray): ByteArray = PackBits.encode(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = PackBits.encode(
        data, options as? PackBitsOptions ?: throw IllegalArgumentException("$id takes PackBitsOptions, not ${options::class.simpleName}"),
    )
}

internal object PackbitsCodec : Codec, BuiltinCodec, Decoder by PackbitsDecoding, Encoder by PackbitsEncoding {
    override val id = CodecId.PACKBITS
    override val decoding: Decoder get() = PackbitsDecoding
    override val encoding: Encoder get() = PackbitsEncoding
}

/** The implementation of [Codecs.PALMDOC]. */
internal object PalmdocDecoding : Decoder {
    override val id = CodecId.PALMDOC
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        PalmDoc.decode(data, 0, data.size, limits).output
}

internal object PalmdocEncoding : Encoder {
    override val id = CodecId.PALMDOC
    override fun compress(data: ByteArray): ByteArray = PalmDoc.encode(data)
}

internal object PalmdocCodec : Codec, BuiltinCodec, Decoder by PalmdocDecoding, Encoder by PalmdocEncoding {
    override val id = CodecId.PALMDOC
    override val decoding: Decoder get() = PalmdocDecoding
    override val encoding: Encoder get() = PalmdocEncoding
}

/** The implementation of [Codecs.LZIP]. */
internal object LzipDecoding : Decoder {
    override val id = CodecId.LZIP
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = io.github.yuroyami.archivekodec.codec.lzma.Lzip.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzma.Lzip.decompress(source, sink, limits)
}

internal object LzipEncoding : Encoder {
    override val id = CodecId.LZIP
    override fun compress(data: ByteArray): ByteArray = io.github.yuroyami.archivekodec.codec.lzma.Lzip.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = ChunkedEncoderSession(2 shl 20, { compress(it) }, sink)
}

internal object LzipCodec : Codec, BuiltinCodec, Decoder by LzipDecoding, Encoder by LzipEncoding {
    override val id = CodecId.LZIP
    override val decoding: Decoder get() = LzipDecoding
    override val encoding: Encoder get() = LzipEncoding
}

/** The implementation of [Codecs.COMPRESS]. */
internal object CompressDecoding : Decoder {
    override val id = CodecId.COMPRESS
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = io.github.yuroyami.archivekodec.codec.lzw.UnixCompress.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzw.UnixCompress.decompress(source, sink, limits)
}

internal object CompressEncoding : Encoder {
    override val id = CodecId.COMPRESS
    override fun compress(data: ByteArray): ByteArray = io.github.yuroyami.archivekodec.codec.lzw.UnixCompress.compress(data)
}

internal object CompressCodec : Codec, BuiltinCodec, Decoder by CompressDecoding, Encoder by CompressEncoding {
    override val id = CodecId.COMPRESS
    override val decoding: Decoder get() = CompressDecoding
    override val encoding: Encoder get() = CompressEncoding
}

/** The implementation of [Codecs.LZOP]. */
internal object LzopDecoding : Decoder {
    override val id = CodecId.LZOP
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = io.github.yuroyami.archivekodec.codec.lzo.Lzop.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzo.Lzop.decompress(source, sink, limits)
}

internal object LzopEncoding : Encoder {
    override val id = CodecId.LZOP
    override fun compress(data: ByteArray): ByteArray = io.github.yuroyami.archivekodec.codec.lzo.Lzop.compress(data)
}

internal object LzopCodec : Codec, BuiltinCodec, Decoder by LzopDecoding, Encoder by LzopEncoding {
    override val id = CodecId.LZOP
    override val decoding: Decoder get() = LzopDecoding
    override val encoding: Encoder get() = LzopEncoding
}
