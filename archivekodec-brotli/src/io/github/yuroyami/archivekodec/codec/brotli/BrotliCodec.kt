package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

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

/** `BrotliCodecs.decoder(largeWindow = true)`: brotli streams, and large-window streams as well. */
internal object BrotliLargeWindowDecoding : Decoder {
    override val id = CodecId.BROTLI
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = BrotliDecoder.decompress(data, limits, largeWindow = true)
    override fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long =
        BrotliDecoder.decompress(source, sink, limits, largeWindow = true)
    override fun toString(): String = "BrotliCodecs.decoder(largeWindow = true)"
}

/**
 * The encoder of this module alone: qualities 0 and 1. `archivekodec-brotli-encoder` adds 2 to 11
 * (its codec is the core's `Codecs.BROTLI`); without it, a higher quality is rejected.
 */
internal object BrotliEncoding : Encoder {
    override val id = CodecId.BROTLI
    override val levels: IntRange get() = FAST_QUALITIES
    // Without options, the highest quality this module has.
    override fun compress(data: ByteArray): ByteArray = compress(data, QUALITY_ONE)
    override fun encoder(sink: ByteSink): EncoderSession = encoder(sink, QUALITY_ONE)
    override fun check(options: CodecOptions) { brotliOptions(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray {
        val o = brotliOptions(options)
        // Qualities 0 and 1 write no large-window stream, as brotli's SanitizeParams has it.
        return BrotliCompressor.compress(data, o.quality, o.window?.coerceAtMost(BrotliConstants.MAX_WINDOW_BITS))
    }
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        val o = brotliOptions(options)
        return BrotliCompressor.Session(sink, o.quality, o.window?.coerceAtMost(BrotliConstants.MAX_WINDOW_BITS) ?: BrotliCompressor.SESSION_WINDOW)
    }

    private val FAST_QUALITIES = 0..1

    private fun brotliOptions(options: CodecOptions): BrotliOptions {
        val o = when (options) {
            is BrotliOptions -> options
            is LevelOptions -> {
                // Past 0 to 11, the level is wrong for brotli; 2 to 11 need the add-on, below.
                if (options.level !in BrotliOptions.QUALITIES) checkedLevel(options)
                BrotliOptions { quality = options.level }
            }
            else -> throw IllegalArgumentException("$id takes BrotliOptions or LevelOptions, not ${options::class.simpleName}")
        }
        require(o.quality in FAST_QUALITIES) {
            "brotli quality ${o.quality} needs io.github.yuroyami:archivekodec-brotli-encoder (BrotliEncoderCodecs.BROTLI, or the " +
                "core's Codecs.BROTLI); archivekodec-brotli alone encodes qualities 0 and 1"
        }
        return o
    }
}

@ArchiveKodecSpi public object BrotliCodec : Codec, BuiltinCodec, Decoder by BrotliDecoding, Encoder by BrotliEncoding {
    override val id: CodecId = CodecId.BROTLI
    override val decoding: Decoder get() = BrotliDecoding
    override val encoding: Encoder get() = BrotliEncoding
}

private val QUALITY_ONE = BrotliOptions { quality = 1 }
