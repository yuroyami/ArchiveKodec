package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder
import io.github.yuroyami.archivekodec.codec.zstd.ZstdEncoder
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.SplittableDecoder
import io.github.yuroyami.archivekodec.codec.StreamPart

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.ZSTD`. */
internal object ZstdDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.ZSTD
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = ZstdDecoder.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = ZstdDecoder.source(source, limits)
}

/** `ZstdCodecs.decoder(dictionaries)`: zstd frames, with [dictionaries] for those that use one. */
internal class ZstdDictionaryDecoding(private val dictionaries: List<ZstdDictionary>) : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.ZSTD
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decodeMember(source, sink, limits, dictionaries)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = ZstdDecoder.decompress(data, limits, dictionaries)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decompress(source, sink, limits, dictionaries)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = ZstdDecoder.source(source, limits, dictionaries)
    override fun toString(): String = "ZstdCodecs.decoder(${dictionaries.joinToString()})"
}

internal object ZstdEncoding : Encoder {
    override val id = CodecId.ZSTD
    override val levels: IntRange get() = ZstdOptions.LEVELS
    override fun compress(data: ByteArray): ByteArray = ZstdEncoder.compress(data)
    override fun check(options: CodecOptions) { level(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray =
        ZstdEncoder.compress(data, level(options), options is ZstdOptions && options.longDistance, (options as? ZstdOptions)?.dictionary)
    override fun encoder(sink: ByteSink): EncoderSession = ZstdEncoder.Session(sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        val level = level(options)
        val long = options is ZstdOptions && options.longDistance
        val dictionary = (options as? ZstdOptions)?.dictionary
        return ZstdEncoder.Session(sink, level, long, dictionary)
    }

    private fun level(options: CodecOptions): Int = when (options) {
        is ZstdOptions -> options.level
        is LevelOptions -> checkedLevel(options)
        else -> throw IllegalArgumentException("$id takes ZstdOptions or LevelOptions, not ${options::class.simpleName}")
    }
}

@ArchiveKodecSpi public object ZstdCodec : Codec, BuiltinCodec, Decoder by ZstdDecoding, Encoder by ZstdEncoding, SplittableDecoder {
    override val id: CodecId = CodecId.ZSTD
    override fun parts(data: ByteArray): List<StreamPart>? = ZstdFrames.parts(data)
    override fun decodePart(data: ByteArray, part: StreamPart, limits: ArchiveLimits): ByteArray =
        ZstdDecoder.decompress(data.copyOfRange(part.start, part.end), limits)
    override val decoding: Decoder get() = ZstdDecoding
    override val encoding: Encoder get() = ZstdEncoding
}
