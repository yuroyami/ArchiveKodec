package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.LZOP`. */
internal object LzopDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.LZOP
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzo.Lzop.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = io.github.yuroyami.archivekodec.codec.lzo.Lzop.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzo.Lzop.decompress(source, sink, limits)
}

internal object LzopEncoding : Encoder {
    override val id = CodecId.LZOP
    override fun compress(data: ByteArray): ByteArray = io.github.yuroyami.archivekodec.codec.lzo.Lzop.compress(data)
    override fun encoder(sink: ByteSink): io.github.yuroyami.archivekodec.codec.EncoderSession = io.github.yuroyami.archivekodec.codec.lzo.Lzop.Session(sink)
}

@InternalArchiveKodecApi public object LzopCodec : Codec, BuiltinCodec, Decoder by LzopDecoding, Encoder by LzopEncoding {
    override val id: CodecId = CodecId.LZOP
    override val decoding: Decoder get() = LzopDecoding
    override val encoding: Encoder get() = LzopEncoding
}
