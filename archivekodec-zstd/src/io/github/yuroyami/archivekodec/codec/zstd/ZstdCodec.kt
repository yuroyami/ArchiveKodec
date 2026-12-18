package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder
import io.github.yuroyami.archivekodec.codec.zstd.ZstdEncoder
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.ChunkedEncoderSession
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
}

/** `ZstdCodecs.decoder(dictionaries)`: zstd frames, with [dictionaries] for those that use one. */
internal class ZstdDictionaryDecoding(private val dictionaries: List<ZstdDictionary>) : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.ZSTD
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decodeMember(source, sink, limits, dictionaries)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = ZstdDecoder.decompress(data, limits, dictionaries)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decompress(source, sink, limits, dictionaries)
    override fun toString(): String = "ZstdCodecs.decoder(${dictionaries.joinToString()})"
}

internal object ZstdEncoding : Encoder {
    override val id = CodecId.ZSTD
    override val levels: IntRange get() = ZstdOptions.LEVELS
    override fun compress(data: ByteArray): ByteArray = ZstdEncoder.compress(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray =
        ZstdEncoder.compress(data, level(options), options is ZstdOptions && options.longDistance, (options as? ZstdOptions)?.dictionary)
    override fun encoder(sink: ByteSink): EncoderSession = ChunkedEncoderSession(1 shl 20, { compress(it) }, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        val level = level(options)
        val long = options is ZstdOptions && options.longDistance
        val dictionary = (options as? ZstdOptions)?.dictionary
        // A frame per chunk: with long-distance matching, a chunk of the whole 128 MiB window.
        return ChunkedEncoderSession(if (long) 1 shl LDM_WINDOW_LOG else 1 shl 20, { ZstdEncoder.compress(it, level, long, dictionary) }, sink)
    }

    private fun level(options: CodecOptions): Int = when (options) {
        is ZstdOptions -> options.level
        is LevelOptions -> checkedLevel(options)
        else -> throw IllegalArgumentException("$id takes ZstdOptions or LevelOptions, not ${options::class.simpleName}")
    }
}

@InternalArchiveKodecApi public object ZstdCodec : Codec, BuiltinCodec, Decoder by ZstdDecoding, Encoder by ZstdEncoding, SplittableDecoder {
    override val id: CodecId = CodecId.ZSTD
    override fun parts(data: ByteArray): List<StreamPart>? = ZstdFrames.parts(data)
    override fun decodePart(data: ByteArray, part: StreamPart, limits: ArchiveLimits): ByteArray =
        ZstdDecoder.decompress(data.copyOfRange(part.start, part.end), limits)
    override val decoding: Decoder get() = ZstdDecoding
    override val encoding: Encoder get() = ZstdEncoding
}
