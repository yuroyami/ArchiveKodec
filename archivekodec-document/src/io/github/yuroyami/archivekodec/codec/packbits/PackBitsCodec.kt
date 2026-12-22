package io.github.yuroyami.archivekodec.codec.packbits

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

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

/** PackBits as [options] says; the default is the implementation of `Codecs.PACKBITS`. */
internal class PackBitsDecoding(private val options: PackBitsOptions) : Decoder {
    override val id = CodecId.PACKBITS
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        PackBits.decode(data, options, limits = limits).output
    override fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long =
        PackBits.decode(io.github.yuroyami.archivekodec.codec.SourceBuffer(source), sink, options.variant, limits)
    override fun toString(): String = "DocumentCodecs.decoder($options)"

    companion object {
        val DEFAULT = PackBitsDecoding(PackBitsOptions.DEFAULT)
    }
}

internal object PackBitsEncoding : Encoder {
    override val id = CodecId.PACKBITS
    override fun compress(data: ByteArray): ByteArray = PackBits.encode(data)
    override fun check(options: CodecOptions) { packBitsOptions(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = PackBits.encode(
        data, packBitsOptions(options),
    )
    override fun encoder(sink: io.github.yuroyami.archivekodec.codec.ByteSink): io.github.yuroyami.archivekodec.codec.EncoderSession =
        PackBits.Session(PackBitsVariant.PACKBITS, sink)
    override fun encoder(sink: io.github.yuroyami.archivekodec.codec.ByteSink, options: CodecOptions): io.github.yuroyami.archivekodec.codec.EncoderSession =
        PackBits.Session(packBitsOptions(options).variant, sink)
    private fun packBitsOptions(options: CodecOptions): PackBitsOptions =
        options as? PackBitsOptions ?: throw IllegalArgumentException("$id takes PackBitsOptions, not ${options::class.simpleName}")
}

@ArchiveKodecSpi public object PackBitsCodec : Codec, BuiltinCodec, Decoder by PackBitsDecoding.DEFAULT, Encoder by PackBitsEncoding {
    override val id: CodecId = CodecId.PACKBITS
    override val decoding: Decoder get() = PackBitsDecoding.DEFAULT
    override val encoding: Encoder get() = PackBitsEncoding
}
