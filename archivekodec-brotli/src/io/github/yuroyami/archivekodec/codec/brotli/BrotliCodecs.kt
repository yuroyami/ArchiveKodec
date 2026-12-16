package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.codec.Codec
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-brotli`, for a consumer that depends on this module alone: register them with
 * `CodecRegistry.EMPTY.with(codec)`, or call them directly. Each member is the same object as the
 * core's `Codecs` member of the same name.
 */
public object BrotliCodecs {
    /** Brotli (RFC 7932). The core's `Codecs.BROTLI` is this codec. */
    @JvmStatic
    public val BROTLI: Codec get() = BrotliCodec

    /** Every codec of this module: BROTLI. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(BROTLI)
}
