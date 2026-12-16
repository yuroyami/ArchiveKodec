package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder

/** The archive wire methods that LZO1X decodes. */
@InternalArchiveKodecApi public object LzoMethods {
    /** SquashFS compressor 3: one raw LZO1X block, at most the limits' output size. */
    public val SQUASHFS_LZO: MethodDecoder = ArrayMethod(CodecId("lzo")) { input, bytes ->
        Lzo1x.decode(bytes, 0, bytes.size, input.limits.maxUncompressedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
}
