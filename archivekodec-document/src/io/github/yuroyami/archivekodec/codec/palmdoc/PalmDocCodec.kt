package io.github.yuroyami.archivekodec.codec.palmdoc

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.palmdoc.PalmDoc
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.PALMDOC`. */
internal object PalmdocDecoding : Decoder {
    override val id = CodecId.PALMDOC
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        PalmDoc.decode(data, 0, data.size, limits).output
    override fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long =
        PalmDoc.decode(io.github.yuroyami.archivekodec.codec.SourceBuffer(source), sink, limits)
}

internal object PalmdocEncoding : Encoder {
    override val id = CodecId.PALMDOC
    override fun compress(data: ByteArray): ByteArray = PalmDoc.encode(data)
    override fun encoder(sink: io.github.yuroyami.archivekodec.codec.ByteSink): io.github.yuroyami.archivekodec.codec.EncoderSession = PalmDoc.Session(sink)
}

@InternalArchiveKodecApi public object PalmdocCodec : Codec, BuiltinCodec, Decoder by PalmdocDecoding, Encoder by PalmdocEncoding {
    override val id: CodecId = CodecId.PALMDOC
    override val decoding: Decoder get() = PalmdocDecoding
    override val encoding: Encoder get() = PalmdocEncoding
}
