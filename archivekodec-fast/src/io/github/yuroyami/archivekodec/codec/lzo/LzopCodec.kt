package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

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
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.LZOP`. */
internal object LzopDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.LZOP
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzo.Lzop.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = io.github.yuroyami.archivekodec.codec.lzo.Lzop.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzo.Lzop.decompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = Lzop.source(source, limits)
}

internal object LzopEncoding : Encoder {
    override val id = CodecId.LZOP
    override val levels: IntRange get() = 1..9
    private fun level(options: CodecOptions): Int =
        if (options is LevelOptions) checkedLevel(options) else throw IllegalArgumentException("$id takes LevelOptions, not ${options::class.simpleName}")
    override fun compress(data: ByteArray): ByteArray = io.github.yuroyami.archivekodec.codec.lzo.Lzop.compress(data)
    override fun check(options: CodecOptions) { level(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Lzop.compress(data, level(options))
    override fun encoder(sink: ByteSink): EncoderSession = io.github.yuroyami.archivekodec.codec.lzo.Lzop.Session(sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession = Lzop.Session(sink, level(options))
}

@ArchiveKodecSpi public object LzopCodec : Codec, BuiltinCodec, Decoder by LzopDecoding, Encoder by LzopEncoding {
    override val id: CodecId = CodecId.LZOP
    override val decoding: Decoder get() = LzopDecoding
    override val encoding: Encoder get() = LzopEncoding
}

/** The implementation of `Codecs.LZO1X`. */
internal object Lzo1xDecoding : Decoder {
    override val id = CodecId.LZO1X
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Lzo1xLevels.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lzo1xLevels.decompress(source, sink, limits)
}

internal object Lzo1xEncoding : Encoder {
    override val id = CodecId.LZO1X
    override val levels: IntRange get() = 1..9
    private fun level(options: CodecOptions): Int =
        if (options is LevelOptions) checkedLevel(options) else throw IllegalArgumentException("$id takes LevelOptions, not ${options::class.simpleName}")
    override fun compress(data: ByteArray): ByteArray = Lzo1xLevels.compress(data, Lzo1xLevels.DEFAULT_LEVEL)
    override fun check(options: CodecOptions) { level(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Lzo1xLevels.compress(data, level(options))
}

@ArchiveKodecSpi public object Lzo1xCodec : Codec, BuiltinCodec, Decoder by Lzo1xDecoding, Encoder by Lzo1xEncoding {
    override val id: CodecId = CodecId.LZO1X
    override val decoding: Decoder get() = Lzo1xDecoding
    override val encoding: Encoder get() = Lzo1xEncoding
}
