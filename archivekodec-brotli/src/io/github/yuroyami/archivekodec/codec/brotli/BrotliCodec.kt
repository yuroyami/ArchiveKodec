package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel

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
    override val levels: IntRange get() = BrotliOptions.QUALITIES
    override fun compress(data: ByteArray): ByteArray = compress(data, BrotliOptions.DEFAULT)
    override fun encoder(sink: ByteSink): EncoderSession = encoder(sink, BrotliOptions.DEFAULT)
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray {
        val o = brotliOptions(options)
        return BrotliCompressor.compress(data, o.quality, o.window)
    }
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        val o = brotliOptions(options)
        return BrotliCompressor.Session(sink, o.quality, o.window ?: BrotliOptions.SESSION_WINDOW)
    }

    private fun brotliOptions(options: CodecOptions): BrotliOptions = when (options) {
        is BrotliOptions -> options
        is LevelOptions -> BrotliOptions { quality = checkedLevel(options) }
        else -> throw IllegalArgumentException("$id takes BrotliOptions or LevelOptions, not ${options::class.simpleName}")
    }
}

@InternalArchiveKodecApi public object BrotliCodec : Codec, BuiltinCodec, Decoder by BrotliDecoding, Encoder by BrotliEncoding {
    override val id: CodecId = CodecId.BROTLI
    override val decoding: Decoder get() = BrotliDecoding
    override val encoding: Encoder get() = BrotliEncoding
}
