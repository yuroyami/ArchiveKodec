package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.codec.Codec
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-zstd`, for a consumer that depends on this module alone: register them with
 * `CodecRegistry.EMPTY.with(codec)`, or call them directly. Each member is the same object as the
 * core's `Codecs` member of the same name.
 */
public object ZstdCodecs {
    /** Zstandard (RFC 8878). The core's `Codecs.ZSTD` is this codec. */
    @JvmStatic
    public val ZSTD: Codec get() = ZstdCodec

    /** Every codec of this module: ZSTD. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(ZSTD)
}
