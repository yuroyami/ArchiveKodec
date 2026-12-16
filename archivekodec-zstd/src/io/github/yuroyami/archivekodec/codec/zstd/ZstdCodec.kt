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
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.ZSTD`. */
internal object ZstdDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id = CodecId.ZSTD
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = ZstdDecoder.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = ZstdDecoder.decompress(source, sink, limits)
}

internal object ZstdEncoding : Encoder {
    override val id = CodecId.ZSTD
    override fun compress(data: ByteArray): ByteArray = ZstdEncoder.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = ChunkedEncoderSession(1 shl 20, { compress(it) }, sink)
}

@InternalArchiveKodecApi public object ZstdCodec : Codec, BuiltinCodec, Decoder by ZstdDecoding, Encoder by ZstdEncoding {
    override val id: CodecId = CodecId.ZSTD
    override val decoding: Decoder get() = ZstdDecoding
    override val encoding: Encoder get() = ZstdEncoding
}
