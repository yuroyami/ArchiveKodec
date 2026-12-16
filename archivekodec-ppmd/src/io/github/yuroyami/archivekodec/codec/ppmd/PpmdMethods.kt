package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.MethodInput

/** The archive wire methods that PPMd decodes. */
@InternalArchiveKodecApi public object PpmdMethods {
    /** ZIP method 98: PPMd var.I revision 1 in ZIP's framing. */
    public val ZIP_PPMD: MethodDecoder = StreamingMethod(
        CodecId.PPMD,
        { input, bytes -> PpmdZip.decompress(bytes, input.limits, input.expectedSize) },
        { input, sink -> PpmdZip.decompress(input.source, sink, input.limits, input.expectedSize) },
    )

    /** 7z's PPMd coder (`030401`): var.H, with its order and memory as five property bytes. */
    public val SEVEN_ZIP_PPMD: MethodDecoder = ArrayMethod(CodecId.PPMD) { input, bytes ->
        Ppmd7z.decompress(bytes, input.properties, input.expectedSize, input.limits)
    }
}

/**
 * A method decoder with an array route for whole reads and a streaming one for reads to a sink,
 * whose memory is the method's window rather than its output.
 */
@OptIn(ExperimentalArchiveImplementation::class)
private class StreamingMethod(
    override val id: CodecId,
    private val array: (MethodInput, ByteArray) -> ByteArray,
    private val stream: (MethodInput, ByteSink) -> Long,
) : MethodDecoder {
    private val whole = ArrayMethod(id, array)
    override fun decode(input: MethodInput, sink: ByteSink): Long = stream(input, sink)
    override fun decodeToArray(input: MethodInput): ByteArray = whole.decodeToArray(input)
}
