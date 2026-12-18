package io.github.yuroyami.archivekodec.codec.fast

import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Dictionary
import io.github.yuroyami.archivekodec.codec.lz4.Lz4DictionaryDecoding
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Codec
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Methods
import io.github.yuroyami.archivekodec.codec.lzo.Lzo1xCodec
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

    /**
     * An LZ4 decoder that reads frames written with [dictionaries], as `lz4 -d -D dict` does. A
     * frame that names a dictionary ID decodes with the dictionary of that ID, or else the first
     * without an ID; a frame that names none (as the `lz4` tool writes them) decodes with the
     * first dictionary. Frames whose blocks match into no dictionary decode as with [LZ4].
     * Register it with `CodecRegistry.withDecoder` to read archives whose LZ4 members use one.
     *
     * A frame's dictionary counts towards `ArchiveLimits.maxDecoderMemory`. A block that matches
     * into a named dictionary when none was given throws `ArchiveUnsupportedException`; one that
     * matches into a dictionary ID none of [dictionaries] has throws `ArchiveFormatException`.
     */
    @JvmStatic
    public fun lz4Decoder(vararg dictionaries: Lz4Dictionary): Decoder = Lz4DictionaryDecoding(dictionaries.toList())

    /** Raw Snappy blocks. The core's `Codecs.SNAPPY` is this codec. */
    @JvmStatic
    public val SNAPPY: Codec get() = SnappyCodec

    /** The Snappy framing format. The core's `Codecs.SNAPPY_FRAMED` is this codec. */
    @JvmStatic
    public val SNAPPY_FRAMED: Codec get() = SnappyFramedCodec

    /** lzop (`.lzo`), at lzop's levels 1 to 9. The core's `Codecs.LZOP` is this codec. */
    @JvmStatic
    public val LZOP: Codec get() = LzopCodec

    /**
     * A raw LZO1X stream, ending with its end marker, at lzop's levels 1 to 9 (LZO1X-1(15) at 1,
     * LZO1X-1 at 2 to 6, LZO1X-999 at 7 to 9; 3 by default). The core's `Codecs.LZO1X` is this codec.
     */
    @JvmStatic
    public val LZO1X: Codec get() = Lzo1xCodec

    /** Every codec of this module: LZ4, SNAPPY, SNAPPY_FRAMED, LZOP, LZO1X. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(LZ4, SNAPPY, SNAPPY_FRAMED, LZOP, LZO1X)

    /**
     * [registry] with this module's codecs and bindings added: LZ4, Snappy, framed Snappy, lzop and LZO1X,
     * and SquashFS's LZO (3) and LZ4 (5) compressors, for reading and writing. Pass the result as
     * `ArchiveOpenOptions.codecs`, starting from a reader's `METHODS`, to read those methods
     * without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-fast", SpiVersion.CURRENT, registry).with(LZ4).with(SNAPPY).with(SNAPPY_FRAMED).with(LZOP).with(LZO1X)
            .withMethod("squashfs", "3", LzoMethods.SQUASHFS_LZO)
            .withMethod("squashfs", "5", Lz4Methods.SQUASHFS_LZ4)
            .withMethodEncoder("squashfs", "3", LzoMethods.SQUASHFS_LZO_ENCODER)
            .withMethodEncoder("squashfs", "5", Lz4Methods.SQUASHFS_LZ4_ENCODER)
}
