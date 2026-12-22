package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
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

    /**
     * A zstd decoder that reads frames written with [dictionaries], as `zstd -d -D` does. A frame
     * that names a dictionary ID decodes with the dictionary of that ID; a frame that names none
     * (written with raw content, or with `--no-dictID`) decodes with the first dictionary. Frames
     * that use no dictionary decode as with [ZSTD], unless their first sequences use repeat
     * offsets, which a formatted dictionary sets. Register it with `CodecRegistry.withDecoder` to
     * read archives whose zstd members use a dictionary.
     *
     * Each frame that uses a dictionary holds its content, which counts towards
     * `ArchiveLimits.maxDecoderMemory`. A frame that names a dictionary when none was given throws
     * `ArchiveUnsupportedException`; one that names a dictionary none of [dictionaries] has throws
     * `ArchiveFormatException`.
     */
    @JvmStatic
    public fun decoder(vararg dictionaries: ZstdDictionary): Decoder = ZstdDictionaryDecoding(dictionaries.toList())

    /** Every codec of this module: ZSTD. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(ZSTD)

    /**
     * [registry] with this module's codecs and bindings added: zstd as ZIP method 93 (and as 20,
     * the number APPNOTE 6.3.7 deprecated, for reading) and SquashFS compressor 6, for reading and writing,
     * and 7-Zip-zstd's 7z coder `04F71101`, for reading and writing. Pass the result as `ArchiveOpenOptions.codecs`, starting from a reader's
     * `METHODS`, to read those methods without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-zstd", SpiVersion.CURRENT, registry).with(ZSTD).withMethod("zip", "20", CodecId.ZSTD).withMethod("zip", "93", CodecId.ZSTD).withMethod("squashfs", "6", ZstdMethods.SQUASHFS_ZSTD)
            .withMethod("7z", "04f71101", ZstdMethods.SEVEN_ZIP_ZSTD)
            .withMethodEncoder("7z", "04f71101", ZstdMethods.SEVEN_ZIP_ZSTD_ENCODER)
            .withMethodEncoder("squashfs", "6", ZstdMethods.SQUASHFS_ZSTD_ENCODER)
}
