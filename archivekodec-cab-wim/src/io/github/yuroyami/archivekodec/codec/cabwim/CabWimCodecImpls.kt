package io.github.yuroyami.archivekodec.codec.cabwim

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.ChunkedEncoderSession
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.checkedLevel
import io.github.yuroyami.archivekodec.codec.lznt1.Lznt1
import io.github.yuroyami.archivekodec.codec.lzx.Lzx
import io.github.yuroyami.archivekodec.codec.lzx.LzxEncoder
import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import io.github.yuroyami.archivekodec.codec.xpress.XpressEncoder
import io.github.yuroyami.archivekodec.codec.xpress.XpressStream
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// One object per codec: referencing one does not initialize, or keep, the others.

/** An LZX decoder for streams of a 2^[windowBits] window. */
internal class LzxDecoding(private val windowBits: Int) : Decoder {
    override val id: CodecId get() = CodecId.LZX

    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(minOf(maxOf(256, data.size * 3), 1 shl 20))
        decompress(ByteSource.of(data), { b, o, n -> out.append(b, o, n) }, limits, data.size.toLong())
        return out.takeByteArray()
    }

    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = decompress(source, sink, limits, -1)

    private fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits, size: Long): Long {
        limits.checkOutputSize(0)
        var read = 0L
        val pieces = {
            val piece = ByteArray(64 * 1024)
            val n = source.read(piece, 0, piece.size)
            if (n < 0) null else { read += n; if (n == piece.size) piece else piece.copyOf(n) }
        }
        // Only a whole input has its size known from the start.
        return Lzx.decodeStream(windowBits, pieces, { if (size >= 0) limits.checkRatio(size, it) else limits.checkStreamRatio(read, it) }, sink, limits)
    }

    companion object {
        val DEFAULT = LzxDecoding(21)
    }
}

internal object LzxEncoding : Encoder {
    override val id = CodecId.LZX
    override val levels: IntRange get() = 1..100

    fun options(options: CodecOptions): LzxOptions = when (options) {
        is LzxOptions -> options
        is LevelOptions -> LzxOptions { level = checkedLevel(options) }
        else -> throw IllegalArgumentException("$id takes LzxOptions or LevelOptions, not ${options::class.simpleName}")
    }

    override fun compress(data: ByteArray): ByteArray = compress(data, LzxOptions.DEFAULT)

    override fun check(options: CodecOptions) { options(options) }

    override fun compress(data: ByteArray, options: CodecOptions): ByteArray {
        val out = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(maxOf(64, data.size / 2))
        encoder(ByteSink { b, o, n -> out.append(b, o, n) }, options).apply { write(data); finish() }
        return out.takeByteArray()
    }

    override fun encoder(sink: ByteSink): EncoderSession = Session(LzxOptions.DEFAULT, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession = Session(options(options), sink)

    /**
     * Frames of 32 KiB coded as the input fills them. Only the last frame may be short, so
     * [flush] writes nothing until [finish].
     */
    private class Session(options: LzxOptions, private val sink: ByteSink) : EncoderSession {
        private val encoder = LzxEncoder(options.windowBits, options.level, wim = false, e8Size = if (options.e8Translation) LzxEncoder.WIM_E8_SIZE else 0)
        private val frame = ByteArray(LzxEncoder.FRAME)
        private var size = 0
        private var finished = false

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            while (at < end) {
                if (size == frame.size) emit()
                val n = minOf(end - at, frame.size - size)
                bytes.copyInto(frame, size, at, at + n)
                size += n
                at += n
            }
        }

        override fun flush() {
            check(!finished) { "the session is finished" }
        }

        override fun finish() {
            if (finished) return
            finished = true
            emit()
        }

        private fun emit() {
            val out = encoder.frame(frame, 0, size)
            sink.write(out, 0, out.size)
            size = 0
        }
    }
}

@ArchiveKodecSpi public object LzxCodec : Codec, BuiltinCodec, Decoder by LzxDecoding.DEFAULT, Encoder by LzxEncoding {
    override val id: CodecId = CodecId.LZX
    override val decoding: Decoder get() = LzxDecoding.DEFAULT
    override val encoding: Encoder get() = LzxEncoding
}

internal object XpressHuffmanDecoding : Decoder {
    override val id = CodecId.XPRESS_HUFFMAN
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = XpressStream.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = XpressStream.decompress(source, sink, limits)
}

internal object XpressHuffmanEncoding : Encoder {
    const val DEFAULT_LEVEL = 50
    override val id = CodecId.XPRESS_HUFFMAN
    override val levels: IntRange get() = 1..100
    private fun level(options: CodecOptions): Int =
        if (options is LevelOptions) checkedLevel(options) else throw IllegalArgumentException("$id takes LevelOptions, not ${options::class.simpleName}")
    override fun compress(data: ByteArray): ByteArray = XpressEncoder.compress(data, DEFAULT_LEVEL)
    override fun check(options: CodecOptions) { level(options) }
    override fun compress(data: ByteArray, options: CodecOptions): ByteArray = XpressEncoder.compress(data, level(options))
    override fun encoder(sink: ByteSink): EncoderSession = XpressEncoder.Session(DEFAULT_LEVEL, sink)
    override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession = XpressEncoder.Session(level(options), sink)
}

@ArchiveKodecSpi public object XpressHuffmanCodec : Codec, BuiltinCodec, Decoder by XpressHuffmanDecoding, Encoder by XpressHuffmanEncoding {
    override val id: CodecId = CodecId.XPRESS_HUFFMAN
    override val decoding: Decoder get() = XpressHuffmanDecoding
    override val encoding: Encoder get() = XpressHuffmanEncoding
}

internal object Lznt1Decoding : Decoder {
    override val id = CodecId.LZNT1
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Lznt1.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lznt1.decompress(source, sink, limits)
}

internal object Lznt1Encoding : Encoder {
    override val id = CodecId.LZNT1
    override fun compress(data: ByteArray): ByteArray = Lznt1.compress(data)
    // Chunks never refer to each other, so each 64 KiB piece is coded as it fills.
    override fun encoder(sink: ByteSink): EncoderSession = ChunkedEncoderSession(16 * Lznt1.CHUNK, Lznt1::compress, sink)
}

@ArchiveKodecSpi public object Lznt1Codec : Codec, BuiltinCodec, Decoder by Lznt1Decoding, Encoder by Lznt1Encoding {
    override val id: CodecId = CodecId.LZNT1
    override val decoding: Decoder get() = Lznt1Decoding
    override val encoding: Encoder get() = Lznt1Encoding
}
