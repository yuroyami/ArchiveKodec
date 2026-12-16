package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder
import io.github.yuroyami.archivekodec.codec.brotli.BrotliEncoder
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.BROTLI`. */
internal object BrotliDecoding : Decoder {
    override val id = CodecId.BROTLI
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = BrotliDecoder.decompress(data, limits)
    override fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long =
        BrotliDecoder.decompress(source, sink, limits)
}

internal object BrotliEncoding : Encoder {
    override val id = CodecId.BROTLI
    override fun compress(data: ByteArray): ByteArray = BrotliEncoder.compress(data)
    override fun encoder(sink: io.github.yuroyami.archivekodec.codec.ByteSink): io.github.yuroyami.archivekodec.codec.EncoderSession = BrotliEncoder.Session(sink)
}

@InternalArchiveKodecApi public object BrotliCodec : Codec, BuiltinCodec, Decoder by BrotliDecoding, Encoder by BrotliEncoding {
    override val id: CodecId = CodecId.BROTLI
    override val decoding: Decoder get() = BrotliDecoding
    override val encoding: Encoder get() = BrotliEncoding
}
