package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ppmd.PpmdZip
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.PPMD`. */
internal object PpmdDecoding : Decoder {
    override val id = CodecId.PPMD
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = PpmdZip.decompress(data, limits)
    override fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long =
        PpmdZip.decompress(source, sink, limits)
}

internal object PpmdEncoding : Encoder {
    override val id = CodecId.PPMD
    override fun compress(data: ByteArray): ByteArray = PpmdZip.compress(data)
    override fun encoder(sink: io.github.yuroyami.archivekodec.codec.ByteSink): io.github.yuroyami.archivekodec.codec.EncoderSession = PpmdZip.EncoderSession(sink)
}

@InternalArchiveKodecApi public object PpmdCodec : Codec, BuiltinCodec, Decoder by PpmdDecoding, Encoder by PpmdEncoding {
    override val id: CodecId = CodecId.PPMD
    override val decoding: Decoder get() = PpmdDecoding
    override val encoding: Encoder get() = PpmdEncoding
}
