package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.EncoderMethod
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.wrapper.Zlib
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/** The archive wire methods that DEFLATE and Deflate64 decode and encode. */
@InternalArchiveKodecApi public object DeflateMethods {
    /** ZIP method 9 for writing: one raw Deflate64 stream. It takes no options. */
    public val ZIP_DEFLATE64_ENCODER: MethodEncoder = EncoderMethod(Deflate64Encoding)

    /** 7z's DEFLATE coder (`040108`): one raw DEFLATE stream of exactly the declared size. */
    public val SEVEN_ZIP_DEFLATE: MethodDecoder = ArrayMethod(CodecId.DEFLATE) { input, bytes ->
        Inflate.inflateExact(bytes, input.limits, input.expectedSize)
    }

    /** 7z's Deflate64 coder (`040109`). */
    public val SEVEN_ZIP_DEFLATE64: MethodDecoder = ArrayMethod(CodecId.DEFLATE64) { input, bytes ->
        Inflate.inflateExact(bytes, input.limits, input.expectedSize, deflate64 = true)
    }

    /** SquashFS compressor 1: one zlib stream per block. */
    public val SQUASHFS_ZLIB: MethodDecoder = ArrayMethod(CodecId.ZLIB) { input, bytes -> Zlib.decompress(bytes, input.limits) }
}
