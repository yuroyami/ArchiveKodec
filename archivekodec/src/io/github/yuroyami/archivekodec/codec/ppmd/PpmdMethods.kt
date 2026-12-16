package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder

/** The archive wire methods that PPMd decodes. */
internal object PpmdMethods {
    /** ZIP method 98: PPMd var.I revision 1 in ZIP's framing. */
    val ZIP_PPMD: MethodDecoder = ArrayMethod(CodecId.PPMD) { input, bytes -> PpmdZip.decompress(bytes, input.limits, input.expectedSize) }

    /** 7z's PPMd coder (`030401`): var.H, with its order and memory as five property bytes. */
    val SEVEN_ZIP_PPMD: MethodDecoder = ArrayMethod(CodecId.PPMD) { input, bytes ->
        Ppmd7z.decompress(bytes, input.properties, input.expectedSize, input.limits)
    }
}
