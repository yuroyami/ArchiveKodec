package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder

/** The archive wire methods that zstd decodes. */
@InternalArchiveKodecApi public object ZstdMethods {
    /** SquashFS compressor 6: one zstd frame per block. */
    public val SQUASHFS_ZSTD: MethodDecoder = ArrayMethod(CodecId.ZSTD) { input, bytes -> ZstdDecoder.decompress(bytes, input.limits) }
}
