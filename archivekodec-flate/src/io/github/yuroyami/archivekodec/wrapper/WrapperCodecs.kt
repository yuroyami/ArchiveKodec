package io.github.yuroyami.archivekodec.wrapper

import io.github.yuroyami.archivekodec.wrapper.GzipHeader
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.wrapper.Gzip
import io.github.yuroyami.archivekodec.wrapper.Zlib
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.deflate.deflateOptions
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.GZIP`. */
internal object GzipDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id: CodecId = CodecId.GZIP
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Gzip.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Gzip.decompress(data, limits)
    override fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long = Gzip.decompressTo(data, limits, sink)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = io.github.yuroyami.archivekodec.codec.deflate.InflateSource(source, limits, io.github.yuroyami.archivekodec.codec.deflate.InflateSource.Framing.GZIP)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Gzip.decompress(source, sink, limits)
}

internal object GzipEncoding : Encoder {
    override val id: CodecId = CodecId.GZIP
    override val levels: IntRange get() = io.github.yuroyami.archivekodec.codec.deflate.DEFLATE_LEVELS
    override fun compress(data: ByteArray): ByteArray = Gzip.compress(data)
    override fun check(options: CodecOptions) { deflateOptions(id, options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray =
        Gzip.compress(data, GzipHeader.DEFAULT, deflateOptions(id, options))
    override fun encoder(sink: ByteSink): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.GzipEncoderSession(DeflateOptions.DEFAULT, GzipHeader.DEFAULT, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.GzipEncoderSession(deflateOptions(id, options), GzipHeader.DEFAULT, sink)
}

@ArchiveKodecSpi public object GzipCodec : Codec, BuiltinCodec, Decoder by GzipDecoding, Encoder by GzipEncoding {
    override val id: CodecId = CodecId.GZIP
    override val decoding: Decoder get() = GzipDecoding
    override val encoding: Encoder get() = GzipEncoding
}

/** The implementation of `Codecs.ZLIB`. */
internal object ZlibDecoding : Decoder {
    override val id: CodecId = CodecId.ZLIB
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Zlib.decompress(data, limits)
    override fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long = Zlib.decompressTo(data, limits, sink)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = io.github.yuroyami.archivekodec.codec.deflate.InflateSource(source, limits, io.github.yuroyami.archivekodec.codec.deflate.InflateSource.Framing.ZLIB)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Zlib.decompress(source, sink, limits)
}

internal object ZlibEncoding : Encoder {
    override val id: CodecId = CodecId.ZLIB
    override val levels: IntRange get() = io.github.yuroyami.archivekodec.codec.deflate.DEFLATE_LEVELS
    override fun compress(data: ByteArray): ByteArray = Zlib.compress(data)
    override fun check(options: CodecOptions) { deflateOptions(id, options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Zlib.compress(data, deflateOptions(id, options))
    override fun encoder(sink: ByteSink): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.ZlibEncoderSession(DeflateOptions.DEFAULT, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.ZlibEncoderSession(deflateOptions(id, options), sink)
}

@ArchiveKodecSpi public object ZlibCodec : Codec, BuiltinCodec, Decoder by ZlibDecoding, Encoder by ZlibEncoding {
    override val id: CodecId = CodecId.ZLIB
    override val decoding: Decoder get() = ZlibDecoding
    override val encoding: Encoder get() = ZlibEncoding
}
