package io.github.yuroyami.archivekodec.codec.lzw

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.lzw.LzwOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder

// One object per codec: referencing one does not initialize, or keep, the others.

/** LZW as [options] lays it out; the default is the implementation of `Codecs.LZW`. */
internal class LzwDecoding(private val options: LzwOptions) : Decoder {
    override val id = CodecId.LZW
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Lzw.decode(data, options, limits = limits).output
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long =
        Lzw.decode(io.github.yuroyami.archivekodec.codec.SourceBuffer(source), sink, options, limits)
    override fun toString(): String = "DocumentCodecs.decoder($options)"

    companion object {
        val DEFAULT = LzwDecoding(LzwOptions.DEFAULT)
    }
}

internal object LzwEncoding : Encoder {
    override val id = CodecId.LZW
    override fun compress(data: ByteArray): ByteArray = Lzw.encode(data)
    override fun check(options: CodecOptions) { lzwOptions(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = Lzw.encode(
        data, lzwOptions(options),
    )
    override fun encoder(sink: ByteSink): io.github.yuroyami.archivekodec.codec.EncoderSession = Lzw.Session(LzwOptions.DEFAULT, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): io.github.yuroyami.archivekodec.codec.EncoderSession = Lzw.Session(lzwOptions(options), sink)
    private fun lzwOptions(options: CodecOptions): LzwOptions =
        options as? LzwOptions ?: throw IllegalArgumentException("$id takes LzwOptions, not ${options::class.simpleName}")
}

@ArchiveKodecSpi public object LzwCodec : Codec, BuiltinCodec, Decoder by LzwDecoding.DEFAULT, Encoder by LzwEncoding {
    override val id: CodecId = CodecId.LZW
    override val decoding: Decoder get() = LzwDecoding.DEFAULT
    override val encoding: Encoder get() = LzwEncoding
}

/** The implementation of `Codecs.COMPRESS`. */
internal object CompressDecoding : Decoder {
    override val id = CodecId.COMPRESS
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = io.github.yuroyami.archivekodec.codec.lzw.UnixCompress.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzw.UnixCompress.decompress(source, sink, limits)
    override fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = UnixCompress.source(source, limits)
}

internal object CompressEncoding : Encoder {
    override val id = CodecId.COMPRESS
    override fun compress(data: ByteArray): ByteArray = io.github.yuroyami.archivekodec.codec.lzw.UnixCompress.compress(data)
    override fun encoder(sink: ByteSink): io.github.yuroyami.archivekodec.codec.EncoderSession = UnixCompress.Session(sink)
}

@ArchiveKodecSpi public object CompressCodec : Codec, BuiltinCodec, Decoder by CompressDecoding, Encoder by CompressEncoding {
    override val id: CodecId = CodecId.COMPRESS
    override val decoding: Decoder get() = CompressDecoding
    override val encoding: Encoder get() = CompressEncoding
}
