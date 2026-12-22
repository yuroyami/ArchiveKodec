package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.wrapper.ZlibCodec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.EncoderMethod
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.wrapper.Zlib
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** The archive wire methods that DEFLATE and Deflate64 decode and encode. */
@ArchiveKodecSpi public object DeflateMethods {
    /** ZIP method 9 for writing: one raw Deflate64 stream. It takes no options. */
    public val ZIP_DEFLATE64_ENCODER: MethodEncoder = EncoderMethod(Deflate64Encoding)

    /** 7z's DEFLATE coder (`040108`) for writing: one raw DEFLATE stream, no properties. Takes [DeflateOptions] or a level. */
    public val SEVEN_ZIP_DEFLATE_ENCODER: MethodEncoder = EncoderMethod(DeflateEncoding)

    /** 7z's Deflate64 coder (`040109`) for writing: one raw Deflate64 stream, no properties. It takes no options. */
    public val SEVEN_ZIP_DEFLATE64_ENCODER: MethodEncoder = EncoderMethod(Deflate64Encoding)

    /** 7z's DEFLATE coder (`040108`): one raw DEFLATE stream of exactly the declared size. */
    public val SEVEN_ZIP_DEFLATE: MethodDecoder = SevenZipDeflateDecoder(CodecId.DEFLATE, deflate64 = false)

    /** 7z's Deflate64 coder (`040109`). */
    public val SEVEN_ZIP_DEFLATE64: MethodDecoder = SevenZipDeflateDecoder(CodecId.DEFLATE64, deflate64 = true)

    /** SquashFS compressor 1: one zlib stream per block. */
    public val SQUASHFS_ZLIB: MethodDecoder = ArrayMethod(CodecId.ZLIB) { input, bytes -> Zlib.decompress(bytes, input.limits) }

    /**
     * SquashFS compressor 1 for writing: one zlib stream per block, level 9 by default as
     * `mksquashfs` writes. Takes [DeflateOptions] (levels 1 to 12, a window of 9 to 15 bits, any
     * strategy, no dictionary) or [io.github.yuroyami.archivekodec.codec.LevelOptions]. Its
     * properties are the image's compressor options (level, window, strategy bit), empty for
     * `mksquashfs`'s defaults (level 9, window 15, default strategy); levels above 9 record 9.
     */
    public val SQUASHFS_ZLIB_ENCODER: MethodEncoder = SquashfsZlibEncoder
}

/** 7z's DEFLATE coders: one raw stream that gives exactly the declared size and takes all of the input. */
@OptIn(ArchiveKodecImplementationApi::class)
private class SevenZipDeflateDecoder(override val id: CodecId, private val deflate64: Boolean) : MethodDecoder {
    private val whole = ArrayMethod(id) { input, bytes -> Inflate.inflateExact(bytes, input.limits, input.expectedSize, deflate64) }

    override fun decodeToArray(input: MethodInput): ByteArray = whole.decodeToArray(input)

    override fun decode(input: MethodInput, sink: ByteSink): Long {
        val source = SourceBuffer(input.source)
        val output = Inflate.Output(input.limits, Int.MAX_VALUE, input.expectedSize, sink = sink)
        Inflate.inflateFrom(source, output, deflate64)
        val total = output.finish()
        if (!source.atEnd()) throw ArchiveFormatException("deflate: trailing bytes after stream", source.streamPosition)
        if (total != input.expectedSize) {
            throw ArchiveFormatException("deflate: output size $total differs from expected size ${input.expectedSize}", source.streamPosition)
        }
        return total
    }
}

/** SquashFS's gzip compressor (1): a zlib stream per block, and its eight-byte compressor options. */
@OptIn(ArchiveKodecImplementationApi::class)
private object SquashfsZlibEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.ZLIB

    private fun settings(options: CodecOptions?): DeflateOptions {
        val settings = if (options == null) DeflateOptions { level = 9 } else deflateOptions(id, options)
        require(settings.level >= 1) { "SquashFS gzip levels are 1 to 12, not ${settings.level}" }
        require(settings.dictionary == null) { "SquashFS gzip blocks cannot use a preset dictionary" }
        return settings
    }

    override fun check(options: CodecOptions?) {
        settings(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val settings = settings(options)
        val out = Zlib.compress(data, settings)
        sink.write(out, 0, out.size)
        return properties(settings)
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray = Zlib.compress(data, settings(options))

    /** The compressor options: u32 level, u16 window bits, u16 strategies, or none for the defaults. */
    private fun properties(settings: DeflateOptions): ByteArray {
        val level = minOf(settings.level, 9)
        val strategy = when (settings.strategy) {
            DeflateStrategy.DEFAULT -> 0
            DeflateStrategy.FILTERED -> 2
            DeflateStrategy.HUFFMAN_ONLY -> 4
            DeflateStrategy.RLE -> 8
            DeflateStrategy.FIXED -> 16
        }
        if (level == 9 && settings.windowBits == 15 && strategy == 0) return ByteArray(0)
        return byteArrayOf(level.toByte(), 0, 0, 0, settings.windowBits.toByte(), 0, strategy.toByte(), 0)
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val settings = settings(options)
        val session = ZlibCodec.encoder(sink, settings)
        return object : MethodEncoderSession, EncoderSession by session {
            override val properties: ByteArray get() = properties(settings)
        }
    }
}
