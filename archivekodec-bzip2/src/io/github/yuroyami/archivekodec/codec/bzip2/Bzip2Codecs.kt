package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-bzip2`, for a consumer that depends on this module alone.
 * [register] adds it, with its ZIP, 7z and SquashFS bindings, to a registry; each member
 * is the same object as the core's `Codecs` member of the same name.
 */
public object Bzip2Codecs {
    /** bzip2. The core's `Codecs.BZIP2` is this codec. */
    @JvmStatic
    public val BZIP2: Codec get() = Bzip2Codec

    /** Every codec of this module: BZIP2. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(BZIP2)

    /**
     * [registry] with this module's codecs and bindings added: bzip2 as ZIP method 12 and 7z coder
     * 040202 (for reading and writing). Pass the result as `ArchiveOpenOptions.codecs`, starting from a reader's `METHODS`,
     * to read those methods without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-bzip2", SpiVersion.CURRENT, registry).with(BZIP2).withMethod("zip", "12", CodecId.BZIP2)
            .withMethod("7z", "040202", Bzip2Methods.SEVEN_ZIP_BZIP2)
            .withMethodEncoder("7z", "040202", Bzip2Methods.SEVEN_ZIP_BZIP2_ENCODER)
}
