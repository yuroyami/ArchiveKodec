package io.github.yuroyami.archivekodec.codec.fast

import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Codec
import io.github.yuroyami.archivekodec.codec.lzo.LzopCodec
import io.github.yuroyami.archivekodec.codec.snappy.SnappyCodec
import io.github.yuroyami.archivekodec.codec.snappy.SnappyFramedCodec
import kotlin.jvm.JvmStatic

/**
 * The codecs of `archivekodec-fast`, for a consumer that depends on this module alone: register them with
 * `CodecRegistry.EMPTY.with(codec)`, or call them directly. Each member is the same object as the
 * core's `Codecs` member of the same name.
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
}
