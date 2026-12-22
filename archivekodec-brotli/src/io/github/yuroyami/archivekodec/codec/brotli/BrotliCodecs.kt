package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-brotli`, for a consumer that depends on this module alone: the
 * decoder, and the encoder at qualities 0 and 1. [register] adds it, with its ZIP, 7z and
 * SquashFS bindings, to a registry. `archivekodec-brotli-encoder` has the codec with every
 * quality, `BrotliEncoderCodecs.BROTLI`, which the core's `Codecs.BROTLI` is.
 */
public object BrotliCodecs {
    /** Brotli (RFC 7932), encoding at qualities 0 and 1. */
    @JvmStatic
    public val BROTLI: Codec get() = BrotliCodec

    /**
     * A brotli decoder that, with [largeWindow], also reads large-window streams: brotli's extension, which RFC 7932
     * does not define, for windows of up to 2^30 bytes (`brotli --large_window=N` with N over 24,
     * or `BrotliOptions.largeWindow`). [BROTLI] and the core's `Codecs.BROTLI` refuse such streams
     * with `ArchiveFormatException`, as brotli's library does unless asked. Register it with
     * `CodecRegistry.withDecoder` to read archives whose brotli members use one.
     *
     * Streamed, a stream's window counts towards `ArchiveLimits.maxDecoderMemory` (256 MiB by
     * default, so windows of 2^29 and 2^30 bytes need a higher limit); decoded to an array, the
     * whole output is kept and the window only bounds distances.
     */
    @JvmStatic
    public fun decoder(largeWindow: Boolean): Decoder = if (largeWindow) BrotliLargeWindowDecoding else BrotliDecoding

    /** Every codec of this module: BROTLI. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(BROTLI)

    /**
     * [registry] with this module's codecs and bindings added: Brotli. Pass the result as
     * `ArchiveOpenOptions.codecs`, starting from a reader's `METHODS`, to read those methods
     * without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-brotli", SpiVersion.CURRENT, registry).with(BROTLI)
}
