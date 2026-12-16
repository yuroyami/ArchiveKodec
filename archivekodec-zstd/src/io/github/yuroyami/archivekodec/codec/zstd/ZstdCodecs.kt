package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-zstd`, for a consumer that depends on this module alone.
 * [register] adds it, with its ZIP, 7z and SquashFS bindings, to a registry; each member
 * is the same object as the core's `Codecs` member of the same name.
 */
public object ZstdCodecs {
    /** Zstandard (RFC 8878). The core's `Codecs.ZSTD` is this codec. */
    @JvmStatic
    public val ZSTD: Codec get() = ZstdCodec

    /** Every codec of this module: ZSTD. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(ZSTD)

    /**
     * [registry] with this module's codecs and bindings added: zstd as ZIP method 93 and SquashFS
     * compressor 6. Pass the result as `ArchiveOpenOptions.codecs`, starting from a reader's
     * `METHODS`, to read those methods without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        registry.with(ZSTD, zipMethod = 93).withMethod("squashfs", "6", ZstdMethods.SQUASHFS_ZSTD)
}
