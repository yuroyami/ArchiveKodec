package io.github.yuroyami.archivekodec.codec.brotli

import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-brotli`, for a consumer that depends on this module alone.
 * [register] adds it, with its ZIP, 7z and SquashFS bindings, to a registry; each member
 * is the same object as the core's `Codecs` member of the same name.
 */
public object BrotliCodecs {
    /** Brotli (RFC 7932). The core's `Codecs.BROTLI` is this codec. */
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
