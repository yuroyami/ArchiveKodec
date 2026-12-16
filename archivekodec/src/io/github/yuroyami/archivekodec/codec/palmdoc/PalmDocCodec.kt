package io.github.yuroyami.archivekodec.codec.palmdoc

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
}

internal object PalmdocEncoding : Encoder {
    override val id = CodecId.PALMDOC
    override fun compress(data: ByteArray): ByteArray = PalmDoc.encode(data)
}

internal object PalmdocCodec : Codec, BuiltinCodec, Decoder by PalmdocDecoding, Encoder by PalmdocEncoding {
    override val id = CodecId.PALMDOC
    override val decoding: Decoder get() = PalmdocDecoding
    override val encoding: Encoder get() = PalmdocEncoding
}
