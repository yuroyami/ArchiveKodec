package io.github.yuroyami.archivekodec.codec.snappy

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.snappy.Snappy
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.SNAPPY`. */
internal object SnappyDecoding : Decoder {
    override val id = CodecId.SNAPPY
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Snappy.decompress(data, limits)
}

internal object SnappyEncoding : Encoder {
    override val id = CodecId.SNAPPY
    override fun compress(data: ByteArray): ByteArray = Snappy.compress(data)
}

@InternalArchiveKodecApi public object SnappyCodec : Codec, BuiltinCodec, Decoder by SnappyDecoding, Encoder by SnappyEncoding {
    override val id: CodecId = CodecId.SNAPPY
    override val decoding: Decoder get() = SnappyDecoding
    override val encoding: Encoder get() = SnappyEncoding
}

/** The implementation of `Codecs.SNAPPY_FRAMED`. */
internal object SnappyFramedDecoding : Decoder {
    override val id = CodecId.SNAPPY_FRAMED
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Snappy.frameDecompress(data, limits)
    override fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long =
        SnappyFraming.decompress(io.github.yuroyami.archivekodec.codec.SourceBuffer(source), sink, limits)
}

internal object SnappyFramedEncoding : Encoder {
    override val id = CodecId.SNAPPY_FRAMED
    override fun compress(data: ByteArray): ByteArray = Snappy.frameCompress(data)
    override fun encoder(sink: io.github.yuroyami.archivekodec.codec.ByteSink): io.github.yuroyami.archivekodec.codec.EncoderSession = SnappyFraming.Session(sink)
}

@InternalArchiveKodecApi public object SnappyFramedCodec : Codec, BuiltinCodec, Decoder by SnappyFramedDecoding, Encoder by SnappyFramedEncoding {
    override val id: CodecId = CodecId.SNAPPY_FRAMED
    override val decoding: Decoder get() = SnappyFramedDecoding
    override val encoding: Encoder get() = SnappyFramedEncoding
}
