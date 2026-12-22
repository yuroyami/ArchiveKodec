package io.github.yuroyami.archivekodec.codec.brotli.encoder

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodec
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCompressor
import io.github.yuroyami.archivekodec.codec.brotli.BrotliConstants
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel

/** The brotli encoder at every quality, 0 and 1 from `archivekodec-brotli` and 2 to 11 from here. */
internal object BrotliFullEncoding : Encoder {
    override val id = CodecId.BROTLI
    override val levels: IntRange get() = BrotliOptions.QUALITIES
    // Without options: quality 11, brotli's default, for a whole input; 1 for a session, whose
    // memory at 11 would be about 128 MiB.
    override fun compress(data: ByteArray): ByteArray = compress(data, BrotliOptions.DEFAULT)
    override fun encoder(sink: ByteSink): EncoderSession = encoder(sink, SESSION_DEFAULT)
    override fun check(options: CodecOptions) { brotliOptions(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray {
        val o = brotliOptions(options)
        // Qualities 0 to 2 write no large-window stream and a window of at most 24, as brotli's
        // SanitizeParams has it.
        return if (o.quality < 2) BrotliCompressor.compress(data, o.quality, o.window?.coerceAtMost(BrotliConstants.MAX_WINDOW_BITS))
        else BrotliStreamCompressor.compress(data, o.quality, o.window, o.largeWindow)
    }
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession {
        val o = brotliOptions(options)
        val window = o.window ?: BrotliCompressor.SESSION_WINDOW
        return if (o.quality < 2) BrotliCompressor.Session(sink, o.quality, window.coerceAtMost(BrotliConstants.MAX_WINDOW_BITS))
        else BrotliStreamCompressor.Session(sink, o.quality, window, o.largeWindow)
    }

    private fun brotliOptions(options: CodecOptions): BrotliOptions = when (options) {
        is BrotliOptions -> options
        is LevelOptions -> BrotliOptions { quality = checkedLevel(options) }
        else -> throw IllegalArgumentException("$id takes BrotliOptions or LevelOptions, not ${options::class.simpleName}")
    }
}

/**
 * Brotli with the encoder at every quality: the decoder of `archivekodec-brotli` and this
 * module's encoder. The core's `Codecs.BROTLI` is this codec.
 */
@ArchiveKodecSpi public object BrotliEncoderCodec : Codec, BuiltinCodec, Decoder by BrotliCodec, Encoder by BrotliFullEncoding {
    override val id: CodecId = CodecId.BROTLI
    override val decoding: Decoder get() = BrotliCodec.decoding
    override val encoding: Encoder get() = BrotliFullEncoding
}

private val SESSION_DEFAULT = BrotliOptions { quality = 1 }
