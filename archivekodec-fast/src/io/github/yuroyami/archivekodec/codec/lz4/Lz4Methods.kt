package io.github.yuroyami.archivekodec.codec.lz4

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder

/** The archive wire methods that LZ4 decodes. */
@InternalArchiveKodecApi public object Lz4Methods {
    /** SquashFS compressor 5: one raw LZ4 block, at most the limits' output size. */
    public val SQUASHFS_LZ4: MethodDecoder = ArrayMethod(CodecId("lz4-block")) { input, bytes ->
        val maximum = input.limits.maxUncompressedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        Lz4.blockDecompress(bytes, 0, bytes.size, maximum, maximum)
    }
}
