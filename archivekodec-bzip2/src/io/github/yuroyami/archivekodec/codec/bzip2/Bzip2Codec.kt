package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Encoder
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.SplittableDecoder
import io.github.yuroyami.archivekodec.codec.StreamPart

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.BZIP2`. */
internal object Bzip2Decoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.BZIP2
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Bzip2Decoder.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Bzip2Decoder.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Bzip2Decoder.decompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = Bzip2Decoder.source(source, limits)
}

internal object Bzip2Encoding : Encoder {
    override val id = CodecId.BZIP2
    override val levels: IntRange get() = 1..9

    private fun level(options: CodecOptions): Int = when (options) {
        is io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options -> options.level
        is io.github.yuroyami.archivekodec.codec.LevelOptions -> checkedLevel(options)
        else -> throw IllegalArgumentException("$id takes Bzip2Options or LevelOptions, not ${options::class.simpleName}")
    }
    override fun compress(data: ByteArray): ByteArray = Bzip2Encoder.compress(data)
    override fun check(options: CodecOptions) { level(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Bzip2Encoder.compress(data, level(options))
    override fun encoder(sink: ByteSink): EncoderSession = io.github.yuroyami.archivekodec.codec.bzip2.Bzip2EncoderSession(9, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession =
        io.github.yuroyami.archivekodec.codec.bzip2.Bzip2EncoderSession(level(options), sink)
}

@ArchiveKodecSpi public object Bzip2Codec : Codec, BuiltinCodec, Decoder by Bzip2Decoding, Encoder by Bzip2Encoding, SplittableDecoder {
    override val id: CodecId = CodecId.BZIP2
    override fun parts(data: ByteArray): List<StreamPart>? = Bzip2Blocks.parts(data)
    override fun decodePart(data: ByteArray, part: StreamPart, limits: ArchiveLimits): ByteArray =
        Bzip2Blocks.decodePart(data, part, limits)
    override val decoding: Decoder get() = Bzip2Decoding
    override val encoding: Encoder get() = Bzip2Encoding
}
