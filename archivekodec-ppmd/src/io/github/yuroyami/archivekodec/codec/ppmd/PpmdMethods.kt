package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel

/** The archive wire methods that PPMd decodes. */
@ArchiveKodecSpi public object PpmdMethods {
    /** ZIP method 98: PPMd var.I revision 1 in ZIP's framing. */
    public val ZIP_PPMD: MethodDecoder = StreamingMethod(
        CodecId.PPMD,
        { input, bytes -> PpmdZip.decompress(bytes, input.limits, input.expectedSize) },
        { input, sink -> PpmdZip.decompress(input.source, sink, input.limits, input.expectedSize) },
    )

    /**
     * 7z's PPMd coder (`030401`) for writing: var.H without an end marker, as 7-Zip writes it,
     * and its order and memory as five property bytes. Takes [PpmdOptions] or
     * [io.github.yuroyami.archivekodec.codec.LevelOptions] (7-Zip's levels); level 5 without options.
     */
    public val SEVEN_ZIP_PPMD_ENCODER: MethodEncoder = SevenZipPpmdEncoder

    /** 7z's PPMd coder (`030401`): var.H, with its order and memory as five property bytes. */
    public val SEVEN_ZIP_PPMD: MethodDecoder = StreamingMethod(
        CodecId.PPMD,
        { input, bytes -> Ppmd7z.decompress(bytes, input.properties, input.expectedSize, input.limits) },
        { input, sink -> Ppmd7z.decompress(input.source, sink, input.properties, input.expectedSize, input.limits) },
    )
}

/**
 * A method decoder with an array route for whole reads and a streaming one for reads to a sink,
 * whose memory is the method's window rather than its output.
 */
@OptIn(ArchiveKodecImplementationApi::class)
private class StreamingMethod(
    override val id: CodecId,
    private val array: (MethodInput, ByteArray) -> ByteArray,
    private val stream: (MethodInput, ByteSink) -> Long,
) : MethodDecoder {
    private val whole = ArrayMethod(id, array)
    override fun decode(input: MethodInput, sink: ByteSink): Long = stream(input, sink)
    override fun decodeToArray(input: MethodInput): ByteArray = whole.decodeToArray(input)
}

/** 7z's PPMd var.H encoder, through [Ppmd7z.EncoderSession]. */
@OptIn(ArchiveKodecImplementationApi::class)
private object SevenZipPpmdEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.PPMD

    private fun ppmdOptions(options: CodecOptions?): PpmdOptions = when (options) {
        null -> PpmdOptions.DEFAULT
        is PpmdOptions -> options
        is LevelOptions -> PpmdOptions { level = PpmdCodec.checkedLevel(options) }
        else -> throw IllegalArgumentException("7z PPMd takes PpmdOptions or LevelOptions, not ${options::class.simpleName}")
    }

    override fun check(options: CodecOptions?) {
        ppmdOptions(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val ppmd = ppmdOptions(options)
        val bytes = Ppmd7z.compress(data, ppmd)
        sink.write(bytes, 0, bytes.size)
        return Ppmd7z.properties(ppmd, data.size.toLong())
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val session = Ppmd7z.EncoderSession(sink, ppmdOptions(options))
        return object : MethodEncoderSession, io.github.yuroyami.archivekodec.codec.EncoderSession by session {
            override val properties: ByteArray get() = session.properties
        }
    }
}
