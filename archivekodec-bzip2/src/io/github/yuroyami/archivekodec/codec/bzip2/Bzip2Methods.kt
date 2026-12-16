package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder

/** The archive wire methods that bzip2 decodes. */
@InternalArchiveKodecApi public object Bzip2Methods {
    /** 7z's bzip2 coder (`040202`): a bzip2 stream, held to the declared size. */
    public val SEVEN_ZIP_BZIP2: MethodDecoder = ArrayMethod(CodecId.BZIP2) { input, bytes ->
        Bzip2Decoder.decompress(bytes, input.capped())
    }
}
