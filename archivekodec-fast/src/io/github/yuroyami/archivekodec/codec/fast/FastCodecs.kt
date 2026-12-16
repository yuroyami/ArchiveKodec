package io.github.yuroyami.archivekodec.codec.fast

import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Codec
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Methods
import io.github.yuroyami.archivekodec.codec.lzo.LzoMethods
import io.github.yuroyami.archivekodec.codec.lzo.LzopCodec
import io.github.yuroyami.archivekodec.codec.snappy.SnappyCodec
import io.github.yuroyami.archivekodec.codec.snappy.SnappyFramedCodec
import kotlin.jvm.JvmStatic

/**
 * The codecs of `archivekodec-fast`, for a consumer that depends on this module alone.
 * [register] adds them, with their ZIP, 7z and SquashFS bindings, to a registry; each member
 * is the same object as the core's `Codecs` member of the same name.
 */
public object FastCodecs {
    /** The LZ4 frame format. The core's `Codecs.LZ4` is this codec. */
    @JvmStatic
    public val LZ4: Codec get() = Lz4Codec

    /** Raw Snappy blocks. The core's `Codecs.SNAPPY` is this codec. */
    @JvmStatic
    public val SNAPPY: Codec get() = SnappyCodec

    /** The Snappy framing format. The core's `Codecs.SNAPPY_FRAMED` is this codec. */
    @JvmStatic
    public val SNAPPY_FRAMED: Codec get() = SnappyFramedCodec

    /** lzop (`.lzo`). The core's `Codecs.LZOP` is this codec. */
    @JvmStatic
    public val LZOP: Codec get() = LzopCodec

    /** Every codec of this module: LZ4, SNAPPY, SNAPPY_FRAMED, LZOP. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(LZ4, SNAPPY, SNAPPY_FRAMED, LZOP)

    /**
     * [registry] with this module's codecs and bindings added: LZ4, Snappy, framed Snappy and lzop,
     * and SquashFS's LZO (3) and LZ4 (5) compressors. Pass the result as
     * `ArchiveOpenOptions.codecs`, starting from a reader's `METHODS`, to read those methods
     * without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        registry.with(LZ4).with(SNAPPY).with(SNAPPY_FRAMED).with(LZOP)
            .withMethod("squashfs", "3", LzoMethods.SQUASHFS_LZO)
            .withMethod("squashfs", "5", Lz4Methods.SQUASHFS_LZ4)
}
