package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder

/** The archive wire methods that LZO1X decodes. */
internal object LzoMethods {
    /** SquashFS compressor 3: one raw LZO1X block, at most the limits' output size. */
    val SQUASHFS_LZO: MethodDecoder = ArrayMethod(CodecId("lzo")) { input, bytes ->
        Lzo1x.decode(bytes, 0, bytes.size, input.limits.maxUncompressedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
}
