package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/** The archive wire methods that zstd decodes and encodes. */
@InternalArchiveKodecApi public object ZstdMethods {
    /**
     * The zstd coder of 7-Zip-zstd and NanaZip (`04F71101`): zstd frames, skippable frames
     * between them, held to the folder's declared size. Its properties (the zstd version and
     * level that wrote it) are not needed to decode.
     */
    public val SEVEN_ZIP_ZSTD: MethodDecoder = object : MethodDecoder {
        override val id: CodecId get() = CodecId.ZSTD
        override fun decode(input: MethodInput, sink: ByteSink): Long = ZstdDecoder.decompress(input.source, sink, input.capped())
    }

    /**
     * 7-Zip-zstd's zstd coder (`04F71101`) for writing: a zstd frame per MiB of the folder
     * (a frame per 128 MiB with long-distance matching), level 3 by default as 7-Zip-zstd writes.
     * Takes [ZstdOptions] without a dictionary, or [LevelOptions]. Its properties are the five
     * bytes 7-Zip-zstd writes: the zstd version (1.5) and the level, then two zero bytes.
     */
    public val SEVEN_ZIP_ZSTD_ENCODER: MethodEncoder = SevenZipZstdEncoder

    /** SquashFS compressor 6: one zstd frame per block. */
    public val SQUASHFS_ZSTD: MethodDecoder = ArrayMethod(CodecId.ZSTD) { input, bytes -> ZstdDecoder.decompress(bytes, input.limits) }

    /**
     * SquashFS compressor 6 for writing: one zstd frame per block, level 15 by default as
     * `mksquashfs` writes. Takes [ZstdOptions] (levels 1 to 22, without long-distance matching
     * or a dictionary) or [LevelOptions]. Its properties are the compressor options, the level,
     * empty for level 15.
     */
    public val SQUASHFS_ZSTD_ENCODER: MethodEncoder = SquashfsZstdEncoder
}

/** SquashFS's zstd compressor (6): a frame per block, and the level option. */
@OptIn(ExperimentalArchiveImplementation::class)
private object SquashfsZstdEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.ZSTD

    private const val DEFAULT_LEVEL = 15

    private fun level(options: CodecOptions?): Int {
        val level = when (options) {
            null -> DEFAULT_LEVEL
            is ZstdOptions -> {
                require(!options.longDistance && options.dictionary == null) { "SquashFS zstd blocks take no long-distance matching or dictionary" }
                options.level
            }
            is LevelOptions -> options.level
            else -> throw IllegalArgumentException("SquashFS zstd takes ZstdOptions or LevelOptions, not ${options::class.simpleName}")
        }
        require(level in 1..22) { "SquashFS zstd levels are 1 to 22, not $level" }
        return level
    }

    private fun properties(level: Int): ByteArray =
        if (level == DEFAULT_LEVEL) ByteArray(0) else byteArrayOf(level.toByte(), 0, 0, 0)

    override fun check(options: CodecOptions?) {
        level(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val level = level(options)
        val out = ZstdEncoder.compress(data, level)
        sink.write(out, 0, out.size)
        return properties(level)
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray = ZstdEncoder.compress(data, level(options))

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val level = level(options)
        val buffer = ByteArrayBuilder(1 shl 16)
        // One block, one frame: encoded whole at finish.
        return object : MethodEncoderSession {
            private var finished = false
            override val properties: ByteArray get() = properties(level)
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(!finished) { "the session is finished" }
                buffer.append(bytes, offset, length)
            }
            override fun flush() {}
            override fun fullFlush() {}
            override fun finish() {
                if (finished) return
                finished = true
                val out = ZstdEncoder.compress(buffer.takeByteArray(), level)
                sink.write(out, 0, out.size)
            }
        }
    }
}

/** 7-Zip-zstd's zstd coder: [ZstdCodec]'s frames, and the version and level as properties. */
@OptIn(ExperimentalArchiveImplementation::class)
private object SevenZipZstdEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId.ZSTD

    private fun options(options: CodecOptions?): CodecOptions {
        if (options is ZstdOptions) require(options.dictionary == null) { "7z zstd folders take no dictionary" }
        val checked = options ?: LevelOptions(ZstdOptions.DEFAULT_LEVEL)
        require(checked is ZstdOptions || checked is LevelOptions) { "7z zstd takes ZstdOptions or LevelOptions, not ${checked::class.simpleName}" }
        return checked
    }

    private fun properties(options: CodecOptions): ByteArray {
        val level = (options as? ZstdOptions)?.level ?: (options as LevelOptions).level
        return byteArrayOf(1, 5, level.toByte(), 0, 0)
    }

    override fun check(options: CodecOptions?) {
        val checked = options(options)
        ZstdCodec.encoder(ByteSink { _, _, _ -> }, checked)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val checked = options(options)
        val session = ZstdCodec.encoder(sink, checked)
        session.write(data, 0, data.size)
        session.finish()
        return properties(checked)
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val checked = options(options)
        val session = ZstdCodec.encoder(sink, checked)
        return object : MethodEncoderSession, EncoderSession by session {
            override val properties: ByteArray get() = properties(checked)
        }
    }
}

