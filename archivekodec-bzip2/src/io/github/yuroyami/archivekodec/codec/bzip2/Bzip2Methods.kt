package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi

/** The archive wire methods that bzip2 decodes and encodes. */
@ArchiveKodecSpi public object Bzip2Methods {
    /**
     * 7z's bzip2 coder (`040202`) for writing: one bzip2 stream, no properties, as `compress`
     * writes it; a session streams that same single stream, since 7z's decoder reads only one.
     * Takes [Bzip2Options] or a level; level 9 without options.
     */
    public val SEVEN_ZIP_BZIP2_ENCODER: MethodEncoder = SevenZipBzip2Encoder

    /** 7z's bzip2 coder (`040202`): a bzip2 stream, held to the declared size. */
    public val SEVEN_ZIP_BZIP2: MethodDecoder = SevenZipBzip2Decoder
}

@OptIn(ArchiveKodecImplementationApi::class)
private object SevenZipBzip2Decoder : MethodDecoder {
    override val id: CodecId get() = CodecId.BZIP2
    private val whole = ArrayMethod(id) { input, bytes -> Bzip2Decoder.decompress(bytes, input.capped()) }
    override fun decode(input: MethodInput, sink: ByteSink): Long = Bzip2Decoder.decompress(input.source, sink, input.capped())
    override fun decodeToArray(input: MethodInput): ByteArray = whole.decodeToArray(input)
}

/** 7z's bzip2 encoder: [Bzip2Encoder.compress] whole, [Bzip2Encoder.SingleStreamSession] streaming. */
@OptIn(ArchiveKodecImplementationApi::class)
private object SevenZipBzip2Encoder : MethodEncoder {
    override val id: CodecId get() = CodecId.BZIP2

    private fun level(options: CodecOptions?): Int = when (options) {
        null -> 9
        is Bzip2Options -> options.level
        is LevelOptions -> Bzip2Encoding.checkedLevel(options)
        else -> throw IllegalArgumentException("7z bzip2 takes Bzip2Options or LevelOptions, not ${options::class.simpleName}")
    }

    override fun check(options: CodecOptions?) {
        level(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val out = Bzip2Encoder.compress(data, level(options))
        sink.write(out, 0, out.size)
        return ByteArray(0)
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val session = Bzip2Encoder.SingleStreamSession(level(options), sink)
        return object : MethodEncoderSession, EncoderSession by session {
            override val properties: ByteArray get() = ByteArray(0)
        }
    }
}
