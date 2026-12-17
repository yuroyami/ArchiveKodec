package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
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
        registry.with(BROTLI)
}
