package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmStatic

/**
 * The codecs of `archivekodec-lzma`, for a consumer that depends on this module alone.
 * [register] adds them, with their ZIP, 7z and SquashFS bindings, to a registry; each member
 * is the same object as the core's `Codecs` member of the same name.
 */
public object LzmaCodecs {
    /** The `.lzma` ("LZMA alone") format. The core's `Codecs.LZMA` is this codec. */
    @JvmStatic
    public val LZMA: Codec get() = LzmaCodec

    /** Raw LZMA2 chunks, as 7z stores them. The core's `Codecs.LZMA2` is this codec. */
    @JvmStatic
    public val LZMA2: Codec get() = Lzma2Codec

    /** The `.xz` container. The core's `Codecs.XZ` is this codec. */
    @JvmStatic
    public val XZ: Codec get() = XzCodec

    /** lzip (`.lz`). The core's `Codecs.LZIP` is this codec. */
    @JvmStatic
    public val LZIP: Codec get() = LzipCodec

    /** Every codec of this module: LZMA, LZMA2, XZ, LZIP. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(LZMA, LZMA2, XZ, LZIP)

    /**
     * [registry] with this module's codecs and bindings added: LZMA as ZIP method 14 (with ZIP's
     * own LZMA framing for reading and writing), xz as ZIP method 95, LZMA2 and lzip, the 7z LZMA, LZMA2, delta and branch-filter coders, and SquashFS's
     * LZMA (2) and xz (4) compressors, for reading and writing. Pass the result as `ArchiveOpenOptions.codecs`, starting
     * from a reader's `METHODS`, to read those methods without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        LzmaMethods.SEVEN_ZIP_BRANCH.entries.fold(
            SpiVersion.checked("archivekodec-lzma", SpiVersion.CURRENT, registry).with(LZMA).with(LZMA2).with(XZ).with(LZIP)
                .withMethod("zip", "95", CodecId.XZ)
                .withMethod("zip", "14", LzmaMethods.ZIP_LZMA)
                .withMethodEncoder("zip", "14", LzmaMethods.ZIP_LZMA_ENCODER)
                .withMethod("7z", "030101", LzmaMethods.SEVEN_ZIP_LZMA)
                .withMethod("7z", "21", LzmaMethods.SEVEN_ZIP_LZMA2)
                .withMethod("7z", "03", LzmaMethods.SEVEN_ZIP_DELTA)
                .withMethod("squashfs", "2", LzmaMethods.SQUASHFS_LZMA)
                .withMethod("squashfs", "4", LzmaMethods.SQUASHFS_XZ)
                .withMethodEncoder("squashfs", "2", LzmaMethods.SQUASHFS_LZMA_ENCODER)
                .withMethodEncoder("squashfs", "4", LzmaMethods.SQUASHFS_XZ_ENCODER),
        ) { r, (id, filter) -> r.withMethod("7z", id, filter) }
            .withMethodEncoder("7z", "030101", LzmaMethods.SEVEN_ZIP_LZMA_ENCODER)
            .withMethodEncoder("7z", "21", LzmaMethods.SEVEN_ZIP_LZMA2_ENCODER)
            .withMethodEncoder("7z", "03", LzmaMethods.SEVEN_ZIP_DELTA_ENCODER)
            .let { start -> LzmaMethods.SEVEN_ZIP_BRANCH_ENCODERS.entries.fold(start) { r, (id, encoder) -> r.withMethodEncoder("7z", id, encoder) } }
}
