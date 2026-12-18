package io.github.yuroyami.archivekodec.codec.document

import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.lzw.CompressCodec
import io.github.yuroyami.archivekodec.codec.lzw.LzwCodec
import io.github.yuroyami.archivekodec.codec.packbits.PackbitsCodec
import io.github.yuroyami.archivekodec.codec.palmdoc.PalmdocCodec
import kotlin.jvm.JvmStatic

/**
 * The codecs of `archivekodec-document`, for a consumer that depends on this module alone.
 * [register] adds them, with their ZIP, 7z and SquashFS bindings, to a registry; each member
 * is the same object as the core's `Codecs` member of the same name.
 */
public object DocumentCodecs {
    /**
     * LZW as PDF's `LZWDecode` and TIFF compression 5 use it.
     * The core's `Codecs.LZW` is this codec.
     */
    @JvmStatic
    public val LZW: Codec get() = LzwCodec

    /** Unix `compress` (`.Z`). The core's `Codecs.COMPRESS` is this codec. */
    @JvmStatic
    public val COMPRESS: Codec get() = CompressCodec

    /** TIFF's PackBits. The core's `Codecs.PACKBITS` is this codec. */
    @JvmStatic
    public val PACKBITS: Codec get() = PackbitsCodec

    /**
     * PalmDOC compression of one PalmDOC or MOBI text record.
     * The core's `Codecs.PALMDOC` is this codec.
     */
    @JvmStatic
    public val PALMDOC: Codec get() = PalmdocCodec

    /** Every codec of this module: LZW, COMPRESS, PACKBITS, PALMDOC. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(LZW, COMPRESS, PACKBITS, PALMDOC)

    /**
     * [registry] with this module's codecs and bindings added: LZW, Unix compress, PackBits and
     * PalmDoc. Pass the result as `ArchiveOpenOptions.codecs`, starting from a reader's `METHODS`,
     * to read those methods without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-document", SpiVersion.CURRENT, registry).with(LZW).with(COMPRESS).with(PACKBITS).with(PALMDOC)
}
