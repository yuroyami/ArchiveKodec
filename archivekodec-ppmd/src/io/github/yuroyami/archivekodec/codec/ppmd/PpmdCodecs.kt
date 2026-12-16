package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.codec.Codec
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-ppmd`, for a consumer that depends on this module alone: register them with
 * `CodecRegistry.EMPTY.with(codec)`, or call them directly. Each member is the same object as the
 * core's `Codecs` member of the same name.
 */
public object PpmdCodecs {
    /** PPMd var.I revision 1, as ZIP method 98 stores it. The core's `Codecs.PPMD` is this codec. */
    @JvmStatic
    public val PPMD: Codec get() = PpmdCodec

    /** Every codec of this module: PPMD. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(PPMD)
}
