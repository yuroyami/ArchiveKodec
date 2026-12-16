package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.wrapper.Zlib

/** The archive wire methods that DEFLATE and Deflate64 decode. */
internal object DeflateMethods {
    /** 7z's DEFLATE coder (`040108`): one raw DEFLATE stream of exactly the declared size. */
    val SEVEN_ZIP_DEFLATE: MethodDecoder = ArrayMethod(CodecId.DEFLATE) { input, bytes ->
        Inflate.inflateExact(bytes, input.limits, input.expectedSize)
    }

    /** 7z's Deflate64 coder (`040109`). */
    val SEVEN_ZIP_DEFLATE64: MethodDecoder = ArrayMethod(CodecId.DEFLATE64) { input, bytes ->
        Inflate.inflateExact(bytes, input.limits, input.expectedSize, deflate64 = true)
    }

    /** SquashFS compressor 1: one zlib stream per block. */
    val SQUASHFS_ZLIB: MethodDecoder = ArrayMethod(CodecId.ZLIB) { input, bytes -> Zlib.decompress(bytes, input.limits) }
}
