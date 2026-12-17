package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.LzOutput

/** The archive wire methods that LZMA, LZMA2 and the 7z filters decode. */
@InternalArchiveKodecApi public object LzmaMethods {
    /** ZIP method 14: ZIP's own LZMA header, then one LZMA stream of the entry's size. */
    public val ZIP_LZMA: MethodDecoder = StreamingMethod(
        CodecId.LZMA,
        { input, bytes -> ZipLzma.decompress(bytes, input.limits, input.expectedSize) },
        { input, sink -> ZipLzma.decompress(input.source, sink, input.limits, input.expectedSize) },
    )

    /**
     * ZIP method 14 for writing: ZIP's LZMA header (version 9.20, properties size 5, the
     * properties), then one LZMA stream that ends with an end marker, so a writer sets general
     * purpose bit 1. Takes [LzmaOptions] (level and extreme) or [io.github.yuroyami.archivekodec.codec.LevelOptions].
     */
    public val ZIP_LZMA_ENCODER: MethodEncoder = ZipLzmaEncoder

    /** 7z's LZMA coder (`030101`): five property bytes, then a raw LZMA stream. */
    public val SEVEN_ZIP_LZMA: MethodDecoder = StreamingMethod(CodecId.LZMA, { input, bytes -> sevenZipLzma(input, bytes) }) { input, sink ->
        ZipLzma.decompressRaw(input.source, sink, input.capped(), input.properties, input.expectedSize)
    }

    private fun sevenZipLzma(input: MethodInput, bytes: ByteArray): ByteArray = run {
        val properties = input.properties
        if (properties.size < 5) throw ArchiveFormatException("7z: LZMA properties are too short")
        val lc = LzmaProperties.of(properties[0].toInt() and 0xFF, 0)
        val dictionary = maxOf(4096L, readI32Le(properties, 1).toLong() and 0xFFFFFFFFL)
        val output = LzOutput(input.capped(), bytes.size)
        decodeLzma(RangeDecoder(bytes, 0, bytes.size), LzmaModel.checked(lc, input.limits), output, input.expectedSize, dictionary, markerAllowed = true)
        output.take()
    }

    /** 7z's LZMA2 coder (`21`): one dictionary-size byte, then LZMA2 chunks. */
    public val SEVEN_ZIP_LZMA2: MethodDecoder = StreamingMethod(CodecId.LZMA2, { input, bytes -> sevenZipLzma2(input, bytes) }) { input, sink ->
        if (input.properties.isEmpty() || input.properties[0] > 40) throw ArchiveFormatException("7z: invalid LZMA2 properties")
        Lzma2.decompress(input.source, sink, input.capped(), lzma2DictionarySize(input.properties[0].toInt()), input.expectedSize)
    }

    private fun sevenZipLzma2(input: MethodInput, bytes: ByteArray): ByteArray = run {
        if (input.properties.isEmpty() || input.properties[0] > 40) throw ArchiveFormatException("7z: invalid LZMA2 properties")
        val output = LzOutput(input.capped(), bytes.size)
        Lzma2.decode(bytes, 0, bytes.size, output, lzma2DictionarySize(input.properties[0].toInt()))
        output.take()
    }

    /** 7z's delta filter (`03`): one byte of distance minus one. */
    public val SEVEN_ZIP_DELTA: MethodDecoder = ArrayMethod(CodecId.STORE) { input, bytes ->
        val distance = (input.properties.firstOrNull()?.toInt()?.and(0xFF) ?: 0) + 1
        val out = bytes.copyOf()
        for (i in distance until out.size) out[i] = (out[i] + out[i - distance]).toByte()
        out
    }

    /** 7z's branch filters, by coder id, in the old 03 03 xx xx form and the new one-byte form. */
    public val SEVEN_ZIP_BRANCH: Map<String, MethodDecoder> = mapOf(
        "03030103" to branch(Bcj::x86Decode),
        "03030205" to branch(Bcj::powerPcDecode), "05" to branch(Bcj::powerPcDecode),
        "03030401" to branch(Bcj::ia64Decode), "06" to branch(Bcj::ia64Decode),
        "03030501" to branch(Bcj::armDecode), "07" to branch(Bcj::armDecode),
        "03030701" to branch(Bcj::armThumbDecode), "08" to branch(Bcj::armThumbDecode),
        "03030805" to branch(Bcj::sparcDecode), "09" to branch(Bcj::sparcDecode),
        "0a" to branch(Bcj::arm64Decode),
        "0b" to branch(Bcj::riscVDecode),
    )

    private fun branch(filter: (ByteArray, Int) -> Unit): MethodDecoder = ArrayMethod(CodecId.STORE) { input, bytes ->
        bytes.copyOf().also { filter(it, branchStart(input.properties)) }
    }

    /** A branch filter's optional start offset: four little-endian bytes of properties. */
    private fun branchStart(properties: ByteArray): Int = when (properties.size) {
        0 -> 0
        4 -> readI32Le(properties, 0).also {
            if (it < 0) throw ArchiveUnsupportedException("7z: a branch filter start offset above 2 GiB is not supported")
        }
        else -> throw ArchiveFormatException("7z: branch filter properties must be empty or four bytes")
    }

    /** SquashFS compressor 2: one `.lzma` stream per block. */
    public val SQUASHFS_LZMA: MethodDecoder = ArrayMethod(CodecId.LZMA) { input, bytes -> LzmaAlone.decompress(bytes, input.limits) }

    /** SquashFS compressor 4: one `.xz` stream per block. */
    public val SQUASHFS_XZ: MethodDecoder = ArrayMethod(CodecId.XZ) { input, bytes -> Xz.decompress(bytes, input.limits) }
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

/** ZIP method 14's encoder: [ZipLzma.compress] whole, [LzmaAlone.EncoderSession] with ZIP's header streaming. */
@OptIn(ExperimentalArchiveImplementation::class)
private object ZipLzmaEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.LZMA

    private fun preset(options: CodecOptions?, streaming: Boolean): LzmaPreset =
        if (options == null) (if (streaming) LzmaPreset.STREAMING else LzmaPreset.DEFAULT) else LzmaEncoding.lzmaPreset(options)

    override fun check(options: CodecOptions?) {
        preset(options, false)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val out = encodeToArray(data, options)
        sink.write(out, 0, out.size)
        return ByteArray(0)
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray = ZipLzma.compress(data, preset(options, false))

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val session = LzmaAlone.EncoderSession(sink, preset(options, true), zip = true)
        return object : MethodEncoderSession, EncoderSession by session {
            override val properties: ByteArray get() = ByteArray(0)
        }
    }
}
