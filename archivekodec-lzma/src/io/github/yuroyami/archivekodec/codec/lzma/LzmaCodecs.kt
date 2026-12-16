package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.codec.Codec
import kotlin.jvm.JvmStatic

/**
 * The codecs of `archivekodec-lzma`, for a consumer that depends on this module alone: register them with
 * `CodecRegistry.EMPTY.with(codec)`, or call them directly. Each member is the same object as the
 * core's `Codecs` member of the same name.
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
}
