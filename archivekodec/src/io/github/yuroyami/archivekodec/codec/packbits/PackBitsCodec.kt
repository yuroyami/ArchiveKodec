package io.github.yuroyami.archivekodec.codec.packbits

import io.github.yuroyami.archivekodec.codec.packbits.PackBits
import io.github.yuroyami.archivekodec.codec.packbits.PackBitsOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.PACKBITS`. */
internal object PackbitsDecoding : Decoder {
    override val id = CodecId.PACKBITS
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        PackBits.decode(data, PackBitsOptions { this.limits = limits }).output
}

internal object PackbitsEncoding : Encoder {
    override val id = CodecId.PACKBITS
    override fun compress(data: ByteArray): ByteArray = PackBits.encode(data)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = PackBits.encode(
        data, options as? PackBitsOptions ?: throw IllegalArgumentException("$id takes PackBitsOptions, not ${options::class.simpleName}"),
    )
}

internal object PackbitsCodec : Codec, BuiltinCodec, Decoder by PackbitsDecoding, Encoder by PackbitsEncoding {
    override val id = CodecId.PACKBITS
    override val decoding: Decoder get() = PackbitsDecoding
    override val encoding: Encoder get() = PackbitsEncoding
}
