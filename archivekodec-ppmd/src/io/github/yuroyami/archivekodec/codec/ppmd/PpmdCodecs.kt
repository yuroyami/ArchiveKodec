package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-ppmd`, for a consumer that depends on this module alone.
 * [register] adds it, with its ZIP, 7z and SquashFS bindings, to a registry; each member
 * is the same object as the core's `Codecs` member of the same name.
 */
public object PpmdCodecs {
    /**
     * PPMd var.I revision 1, as ZIP method 98 stores it.
     * The core's `Codecs.PPMD` is this codec.
     */
    @JvmStatic
    public val PPMD: Codec get() = PpmdCodec

    /** Every codec of this module: PPMD. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(PPMD)

    /**
     * [registry] with this module's codecs and bindings added: PPMd as ZIP method 98 and 7z coder
     * 030401 (for reading and writing). Pass the result as `ArchiveOpenOptions.codecs`, starting from a reader's `METHODS`,
     * to read those methods without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-ppmd", SpiVersion.CURRENT, registry).with(PPMD)
            // The codec writes the method, and its own decoder reads it, since the size comes from the entry.
            .withMethod("zip", "98", CodecId.PPMD).withMethod("zip", "98", PpmdMethods.ZIP_PPMD)
            .withMethod("7z", "030401", PpmdMethods.SEVEN_ZIP_PPMD)
            .withMethodEncoder("7z", "030401", PpmdMethods.SEVEN_ZIP_PPMD_ENCODER)
}
