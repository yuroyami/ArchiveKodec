package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.wrapper.GzipCodec
import io.github.yuroyami.archivekodec.wrapper.ZlibCodec
import kotlin.jvm.JvmStatic

/**
 * The codecs of `archivekodec-flate`, for a consumer that depends on this module alone: register them with
 * `CodecRegistry.EMPTY.with(codec)`, or call them directly. Each member is the same object as the
 * core's `Codecs` member of the same name.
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

    /** Every codec of this module: DEFLATE, DEFLATE64, GZIP, ZLIB. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(DEFLATE, DEFLATE64, GZIP, ZLIB)
}
