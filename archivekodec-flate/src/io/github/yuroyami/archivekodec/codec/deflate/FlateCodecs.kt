package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.codec.Decoder
import kotlin.jvm.JvmOverloads
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.deflate.DeflateMethods
import io.github.yuroyami.archivekodec.wrapper.GzipCodec
import io.github.yuroyami.archivekodec.wrapper.ZlibCodec
import kotlin.jvm.JvmStatic

/**
 * The codecs of `archivekodec-flate`, for a consumer that depends on this module alone.
 * [register] adds them, with their ZIP, 7z and SquashFS bindings, to a registry; each member
 * is the same object as the core's `Codecs` member of the same name.
 */
public object FlateCodecs {
    /** Raw DEFLATE (RFC 1951). The core's `Codecs.DEFLATE` is this codec. */
    @JvmStatic
    public val DEFLATE: Codec get() = DeflateCodec

    /** Deflate64 (ZIP method 9). The core's `Codecs.DEFLATE64` is this codec. */
    @JvmStatic
    public val DEFLATE64: Codec get() = Deflate64Codec

    /** gzip (RFC 1952). The core's `Codecs.GZIP` is this codec. */
    @JvmStatic
    public val GZIP: Codec get() = GzipCodec

    /** zlib (RFC 1950). The core's `Codecs.ZLIB` is this codec. */
    @JvmStatic
    public val ZLIB: Codec get() = ZlibCodec

    /**
     * A decoder for zlib or raw DEFLATE data that was encoded with the preset [dictionary] of
     * `DeflateOptions.dictionary`. [id] is `CodecId.ZLIB` or `CodecId.DEFLATE`. A zlib stream
     * names its dictionary by checksum: another dictionary throws `ArchiveFormatException`, and
     * a stream that names none decodes as with [ZLIB].
     * @throws IllegalArgumentException if [id] is another codec.
     */
    @Throws(IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun decoder(dictionary: ByteArray, id: CodecId = CodecId.ZLIB): Decoder {
        require(id == CodecId.ZLIB || id == CodecId.DEFLATE) { "$id takes no preset dictionary" }
        return DeflateDictionaryDecoding(dictionary.copyOf(), id)
    }

    /** Every codec of this module: DEFLATE, DEFLATE64, GZIP, ZLIB. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(DEFLATE, DEFLATE64, GZIP, ZLIB)

    /**
     * [registry] with this module's codecs and bindings added: DEFLATE and Deflate64 as ZIP methods
     * 8 and 9 and 7z coders 040108 and 040109, gzip, zlib, and SquashFS's zlib compressor (1), for reading and writing. Pass
     * the result as `ArchiveOpenOptions.codecs`, starting from a reader's `METHODS`, to read those
     * methods without the core.
     */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-flate", SpiVersion.CURRENT, registry).with(DEFLATE).with(DEFLATE64).with(GZIP).with(ZLIB)
            .withMethod("zip", "8", CodecId.DEFLATE).withMethod("zip", "9", CodecId.DEFLATE64)
            .withMethod("7z", "040108", DeflateMethods.SEVEN_ZIP_DEFLATE)
            .withMethod("7z", "040109", DeflateMethods.SEVEN_ZIP_DEFLATE64)
            .withMethodEncoder("7z", "040108", DeflateMethods.SEVEN_ZIP_DEFLATE_ENCODER)
            .withMethodEncoder("7z", "040109", DeflateMethods.SEVEN_ZIP_DEFLATE64_ENCODER)
            .withMethod("squashfs", "1", DeflateMethods.SQUASHFS_ZLIB)
            .withMethodEncoder("squashfs", "1", DeflateMethods.SQUASHFS_ZLIB_ENCODER)
}
