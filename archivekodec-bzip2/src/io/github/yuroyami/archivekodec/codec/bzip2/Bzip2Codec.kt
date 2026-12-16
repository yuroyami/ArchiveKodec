package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Encoder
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

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.BZIP2`. */
internal object Bzip2Decoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.BZIP2
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Bzip2Decoder.decodeMember(source, sink, limits)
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

@InternalArchiveKodecApi public object Bzip2Codec : Codec, BuiltinCodec, Decoder by Bzip2Decoding, Encoder by Bzip2Encoding {
    override val id: CodecId = CodecId.BZIP2
    override val decoding: Decoder get() = Bzip2Decoding
    override val encoding: Encoder get() = Bzip2Encoding
}
