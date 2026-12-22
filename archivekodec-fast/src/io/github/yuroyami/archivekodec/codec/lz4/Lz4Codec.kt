package io.github.yuroyami.archivekodec.codec.lz4

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import io.github.yuroyami.archivekodec.codec.lz4.Lz4
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.ChunkedEncoderSession
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.LZ4`. */
internal object Lz4Decoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.LZ4
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lz4.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Lz4.frameDecompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lz4.frameDecompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = Lz4.frameSource(source, limits)
}

/** `FastCodecs.decoder(dictionaries)`: LZ4 frames, with [dictionaries] for blocks that match into one. */
internal class Lz4DictionaryDecoding(private val dictionaries: List<Lz4Dictionary>) : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.LZ4
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lz4.decodeMember(source, sink, limits, dictionaries)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Lz4.frameDecompress(data, limits, dictionaries)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lz4.frameDecompress(source, sink, limits, dictionaries)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = Lz4.frameSource(source, limits, dictionaries)
    override fun toString(): String = "FastCodecs.decoder(${dictionaries.joinToString()})"
}

internal object Lz4Encoding : Encoder {
    override val id = CodecId.LZ4
    override val levels: IntRange get() = Lz4Options.LEVELS
    override fun compress(data: ByteArray): ByteArray = Lz4.frameCompress(data)
    override fun check(options: CodecOptions) { lz4Options(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Lz4.frameCompress(data, lz4Options(options))
    private fun lz4Options(options: CodecOptions): Lz4Options = when (options) {
        is Lz4Options -> options
        is LevelOptions -> Lz4Options { level = checkedLevel(options) }
        else -> throw IllegalArgumentException("$id takes Lz4Options or LevelOptions, not ${options::class.simpleName}")
    }
    override fun encoder(sink: ByteSink): EncoderSession = ChunkedEncoderSession(4 shl 20, { compress(it) }, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        val lz4 = lz4Options(options)
        return ChunkedEncoderSession(4 shl 20, { Lz4.frameCompress(it, lz4) }, sink)
    }
}

@ArchiveKodecSpi public object Lz4Codec : Codec, BuiltinCodec, Decoder by Lz4Decoding, Encoder by Lz4Encoding {
    override val id: CodecId = CodecId.LZ4
    override val decoding: Decoder get() = Lz4Decoding
    override val encoding: Encoder get() = Lz4Encoding
}
