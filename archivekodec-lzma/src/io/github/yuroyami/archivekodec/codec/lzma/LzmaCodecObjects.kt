package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.codec.SplittableDecoder
import io.github.yuroyami.archivekodec.codec.StreamPart
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.codec.lzma.Lzma2
import io.github.yuroyami.archivekodec.codec.lzma.LzmaAlone
import io.github.yuroyami.archivekodec.codec.lzma.Xz
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel

// One object per codec: referencing one does not initialize, or keep, the others.

/** The preset of [options]: [LzmaOptions], or [LevelOptions], by xz's levels or else [lzip]'s. */
internal fun Encoder.lzmaPreset(options: CodecOptions, lzip: Boolean = false, xz: Boolean = false): LzmaPreset {
    if (!xz && options is LzmaOptions) {
        require(options.filters.isEmpty()) { "$id cannot carry xz filters; only xz takes LzmaOptions.filters" }
        require(options.blockSize == 0) { "$id has no blocks; only xz takes LzmaOptions.blockSize" }
    }
    val level = when (options) {
        is LzmaOptions -> if (options.extreme) return LzmaPreset.of(options.level, extreme = true) else options.level
        is LevelOptions -> checkedLevel(options)
        else -> throw IllegalArgumentException("$id takes LzmaOptions or LevelOptions, not ${options::class.simpleName}")
    }
    return if (lzip) LzmaPreset.lzip(level) else LzmaPreset.of(level)
}

/** The implementation of `Codecs.LZMA`. */
internal object LzmaDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id: CodecId = CodecId.LZMA
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = LzmaAlone.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = LzmaAlone.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzma.LzmaAlone.decompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = LzmaAlone.source(source, limits)
}

internal object LzmaEncoding : Encoder {
    override val id: CodecId = CodecId.LZMA
    override val levels: IntRange get() = LzmaOptions.LEVELS
    override fun compress(data: ByteArray): ByteArray = LzmaAlone.compress(data)
    override fun check(options: CodecOptions) { lzmaPreset(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = LzmaAlone.compress(data, lzmaPreset(options))
    override fun encoder(sink: ByteSink): EncoderSession = LzmaAlone.EncoderSession(sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession = LzmaAlone.EncoderSession(sink, lzmaPreset(options))
}

@ArchiveKodecSpi public object LzmaCodec : Codec, BuiltinCodec, Decoder by LzmaDecoding, Encoder by LzmaEncoding {
    override val id: CodecId = CodecId.LZMA
    override val decoding: Decoder get() = LzmaDecoding
    override val encoding: Encoder get() = LzmaEncoding
}

/** The implementation of `Codecs.LZMA2`. */
internal object Lzma2Decoding : Decoder {
    override val id: CodecId = CodecId.LZMA2
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Lzma2.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lzma2.decompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = Lzma2.source(source, limits)
}

internal object Lzma2Encoding : Encoder {
    override val id: CodecId = CodecId.LZMA2
    override val levels: IntRange get() = LzmaOptions.LEVELS
    override fun compress(data: ByteArray): ByteArray = Lzma2.compress(data)
    override fun check(options: CodecOptions) { lzmaPreset(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Lzma2.compress(data, lzmaPreset(options))
    override fun encoder(sink: ByteSink): EncoderSession = Lzma2.EncoderSession(sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession = Lzma2.EncoderSession(sink, lzmaPreset(options))
}

@ArchiveKodecSpi public object Lzma2Codec : Codec, BuiltinCodec, Decoder by Lzma2Decoding, Encoder by Lzma2Encoding {
    override val id: CodecId = CodecId.LZMA2
    override val decoding: Decoder get() = Lzma2Decoding
    override val encoding: Encoder get() = Lzma2Encoding
}

/** The implementation of `Codecs.XZ`. */
internal object XzDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id: CodecId = CodecId.XZ
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Xz.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Xz.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Xz.decompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = Xz.source(source, limits)
}

internal object XzEncoding : Encoder {
    override val id: CodecId = CodecId.XZ
    override val levels: IntRange get() = LzmaOptions.LEVELS
    override fun compress(data: ByteArray): ByteArray = Xz.compress(data)
    override fun check(options: CodecOptions) { lzmaPreset(options, xz = true) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray {
        val lzma = options as? LzmaOptions
        return Xz.compress(data, lzmaPreset(options, xz = true), lzma?.filters.orEmpty(), lzma?.blockSize ?: 0)
    }
    override fun encoder(sink: ByteSink): EncoderSession = Xz.EncoderSession(sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        val lzma = options as? LzmaOptions
        return Xz.EncoderSession(sink, lzmaPreset(options, xz = true), lzma?.filters.orEmpty(), lzma?.blockSize ?: 0)
    }
}

@ArchiveKodecSpi public object XzCodec : Codec, BuiltinCodec, Decoder by XzDecoding, Encoder by XzEncoding, SplittableDecoder {
    override val id: CodecId = CodecId.XZ
    override fun parts(data: ByteArray): List<StreamPart>? = Xz.blocks(data)
    override fun decodePart(data: ByteArray, part: StreamPart, limits: ArchiveLimits): ByteArray = Xz.decodePart(data, part, limits)
    override val decoding: Decoder get() = XzDecoding
    override val encoding: Encoder get() = XzEncoding
}

/** The implementation of `Codecs.LZIP`. */
internal object LzipDecoding : Decoder {
    override val id: CodecId = CodecId.LZIP
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = io.github.yuroyami.archivekodec.codec.lzma.Lzip.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzma.Lzip.decompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = Lzip.source(source, limits)
}

internal object LzipEncoding : Encoder {
    override val id: CodecId = CodecId.LZIP
    override val levels: IntRange get() = LzmaOptions.LEVELS
    // Without options: lzip's default, -6, for a whole input; the bounded streaming preset for a session.
    override fun compress(data: ByteArray): ByteArray = io.github.yuroyami.archivekodec.codec.lzma.Lzip.compress(data, LzmaPreset.lzip(6))
    override fun check(options: CodecOptions) { lzmaPreset(options, lzip = true) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray =
        io.github.yuroyami.archivekodec.codec.lzma.Lzip.compress(data, lzmaPreset(options, lzip = true))
    override fun encoder(sink: ByteSink): EncoderSession =
        Lzip.EncoderSession(sink, LzmaPreset.STREAMING)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession = Lzip.EncoderSession(sink, lzmaPreset(options, lzip = true))
}

@ArchiveKodecSpi public object LzipCodec : Codec, BuiltinCodec, Decoder by LzipDecoding, Encoder by LzipEncoding {
    override val id: CodecId = CodecId.LZIP
    override val decoding: Decoder get() = LzipDecoding
    override val encoding: Encoder get() = LzipEncoding
}
