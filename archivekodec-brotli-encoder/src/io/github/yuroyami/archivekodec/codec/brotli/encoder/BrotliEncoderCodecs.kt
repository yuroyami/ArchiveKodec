package io.github.yuroyami.archivekodec.codec.brotli.encoder

import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-brotli-encoder`: brotli with every quality, 0 to 11. `archivekodec-brotli`
 * alone, through its `BrotliCodecs`, encodes qualities 0 and 1. [register] adds this codec, with
 * its ZIP, 7z and SquashFS bindings, to a registry; [BROTLI] is the same object as the core's
 * `Codecs.BROTLI`.
 */
public object BrotliEncoderCodecs {
    /** Brotli (RFC 7932), encoding at qualities 0 to 11. The core's `Codecs.BROTLI` is this codec. */
    @JvmStatic
    public val BROTLI: Codec get() = BrotliEncoderCodec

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
        SpiVersion.checked("archivekodec-brotli-encoder", SpiVersion.CURRENT, registry).with(BROTLI)
}
