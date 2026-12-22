package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.codec.deflate.Deflate
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

// One object per codec: referencing one does not initialize, or keep, the others.

/** The DEFLATE levels: zlib's 0 to 9, then libdeflate's near-optimal 10 to 12. */
@ArchiveKodecSpi public val DEFLATE_LEVELS: IntRange = 0..12

@ArchiveKodecSpi public fun deflateOptions(id: CodecId, options: CodecOptions): DeflateOptions = when (options) {
    is DeflateOptions -> options
    is io.github.yuroyami.archivekodec.codec.LevelOptions -> {
        require(options.level in DEFLATE_LEVELS) { "$id levels are 0 to 12, not ${options.level}" }
        DeflateOptions { level = options.level }
    }
    else -> throw IllegalArgumentException("$id takes DeflateOptions or LevelOptions, not ${options::class.simpleName}")
}

/** The implementation of `Codecs.DEFLATE`. */
@ArchiveKodecSpi public object DeflateDecoding : Decoder {
    override val id: CodecId = CodecId.DEFLATE
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Inflate.inflate(data, limits)
    override fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long = Inflate.inflateTo(data, limits, sink)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = InflateSource(source, limits, InflateSource.Framing.RAW)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        val output = io.github.yuroyami.archivekodec.codec.deflate.Inflate.Output(limits, Int.MAX_VALUE, sink = sink, reserveInputSize = false)
        io.github.yuroyami.archivekodec.codec.deflate.Inflate.inflateFrom(input, output)
        if (!input.atEnd()) throw io.github.yuroyami.archivekodec.base.ArchiveFormatException("deflate: trailing bytes after stream", input.streamPosition)
        return output.finish()
    }
}

@ArchiveKodecSpi public object DeflateEncoding : Encoder {
    override val id: CodecId = CodecId.DEFLATE
    override val levels: IntRange get() = DEFLATE_LEVELS
    override fun compress(data: ByteArray): ByteArray = Deflate.encode(data)
    override fun check(options: CodecOptions) { deflateOptions(id, options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Deflate.encode(data, deflateOptions(id, options))
    override fun encoder(sink: ByteSink): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.DeflateEncoderSession(DeflateOptions.DEFAULT, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession =
        io.github.yuroyami.archivekodec.codec.deflate.DeflateEncoderSession(deflateOptions(id, options), sink)
}

@ArchiveKodecSpi public object DeflateCodec : Codec, BuiltinCodec, Decoder by DeflateDecoding, Encoder by DeflateEncoding {
    override val id: CodecId = CodecId.DEFLATE
    override val decoding: Decoder get() = DeflateDecoding
    override val encoding: Encoder get() = DeflateEncoding
}

/** `FlateCodecs.decoder(dictionary, id)`: raw DEFLATE or zlib whose matches may reach into [dictionary]. */
internal class DeflateDictionaryDecoding(private val dictionary: ByteArray, override val id: CodecId) : Decoder {
    private val zlib = id == CodecId.ZLIB

    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        if (zlib) io.github.yuroyami.archivekodec.wrapper.Zlib.decompress(data, limits, dictionary) else Inflate.inflate(data, limits, dictionary)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource =
        InflateSource(source, limits, if (zlib) InflateSource.Framing.ZLIB else InflateSource.Framing.RAW, dictionary)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        if (zlib) return io.github.yuroyami.archivekodec.wrapper.Zlib.decompress(source, sink, limits, dictionary)
        val input = SourceBuffer(source)
        val output = Inflate.Output(limits, Int.MAX_VALUE, sink = sink, reserveInputSize = false)
        output.preload(dictionary)
        Inflate.inflateFrom(input, output)
        if (!input.atEnd()) throw io.github.yuroyami.archivekodec.base.ArchiveFormatException("deflate: trailing bytes after stream", input.streamPosition)
        return output.finish()
    }
    override fun toString(): String = "FlateCodecs.decoder(${dictionary.size} B, $id)"
}

/** The implementation of `Codecs.DEFLATE64`. */
@ArchiveKodecSpi public object Deflate64Decoding : Decoder {
    override val id: CodecId = CodecId.DEFLATE64
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Inflate.inflate64(data, limits)
    override fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long = Inflate.inflateTo(data, limits, sink, deflate64 = true)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = InflateSource(source, limits, InflateSource.Framing.RAW64)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        val output = Inflate.Output(limits, Int.MAX_VALUE, sink = sink, reserveInputSize = false)
        Inflate.inflateFrom(input, output, deflate64 = true)
        if (!input.atEnd()) throw io.github.yuroyami.archivekodec.base.ArchiveFormatException("deflate64: trailing bytes after stream", input.streamPosition)
        return output.finish()
    }
}

internal object Deflate64Encoding : Encoder {
    override val id: CodecId = CodecId.DEFLATE64
    override fun compress(data: ByteArray): ByteArray = Deflate.encode64(data)
    override fun encoder(sink: ByteSink): EncoderSession = Deflate64EncoderSession(sink)
}

@ArchiveKodecSpi public object Deflate64Codec : Codec, BuiltinCodec, Decoder by Deflate64Decoding, Encoder by Deflate64Encoding {
    override val id: CodecId = CodecId.DEFLATE64
    override val decoding: Decoder get() = Deflate64Decoding
    override val encoding: Encoder get() = Deflate64Encoding
}
