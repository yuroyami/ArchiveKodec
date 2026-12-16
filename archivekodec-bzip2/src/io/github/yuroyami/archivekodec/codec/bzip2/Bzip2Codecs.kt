package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.codec.Codec
import kotlin.jvm.JvmStatic

/**
 * The codec of `archivekodec-bzip2`, for a consumer that depends on this module alone: register them with
 * `CodecRegistry.EMPTY.with(codec)`, or call them directly. Each member is the same object as the
 * core's `Codecs` member of the same name.
 */
public object Bzip2Codecs {
    /** bzip2. The core's `Codecs.BZIP2` is this codec. */
    @JvmStatic
    public val BZIP2: Codec get() = Bzip2Codec

    /** Every codec of this module: BZIP2. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(BZIP2)
}
