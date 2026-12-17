package io.github.yuroyami.archivekodec.codec.lz4

import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/** The archive wire methods that LZ4 decodes and encodes. */
@InternalArchiveKodecApi public object Lz4Methods {
    /** SquashFS compressor 5: one raw LZ4 block, at most the limits' output size. */
    public val SQUASHFS_LZ4: MethodDecoder = ArrayMethod(CodecId("lz4-block")) { input, bytes ->
        val maximum = input.limits.maxUncompressedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        Lz4.blockDecompress(bytes, 0, bytes.size, maximum, maximum)
    }

    /**
     * SquashFS compressor 5 for writing: one raw LZ4 block per block. Takes [Lz4Options] (its
     * level; no dictionary) or [LevelOptions], level 1 by default; levels 3 and up are LZ4HC.
     * Its properties are the compressor options SquashFS always stores for LZ4: version 1 (the
     * legacy block format) and the HC flag.
     */
    public val SQUASHFS_LZ4_ENCODER: MethodEncoder = SquashfsLz4Encoder
}

/** SquashFS's LZ4 compressor (5): raw blocks, and the version and flags options. */
@OptIn(ExperimentalArchiveImplementation::class)
private object SquashfsLz4Encoder : MethodEncoder {
    override val id: CodecId get() = CodecId("lz4-block")

    private fun level(options: CodecOptions?): Int = when (options) {
        null -> 1
        is Lz4Options -> {
            require(options.dictionary == null) { "SquashFS LZ4 blocks cannot use a dictionary" }
            options.level
        }
        is LevelOptions -> options.level.also { require(it in Lz4Options.LEVELS) { "LZ4 level $it is outside ${Lz4Options.LEVELS}" } }
        else -> throw IllegalArgumentException("SquashFS LZ4 takes Lz4Options or LevelOptions, not ${options::class.simpleName}")
    }

    private fun properties(level: Int): ByteArray = byteArrayOf(1, 0, 0, 0, if (level >= Lz4Hc.MIN_LEVEL) 1 else 0, 0, 0, 0)

    private fun compress(data: ByteArray, level: Int): ByteArray =
        if (level >= Lz4Hc.MIN_LEVEL) Lz4Hc.blockCompress(data, 0, data.size, level, Lz4Hc.matcher(data, level, 0))
        else Lz4.blockCompress(data, 0, data.size)

    override fun check(options: CodecOptions?) {
        level(options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val level = level(options)
        val out = compress(data, level)
        sink.write(out, 0, out.size)
        return properties(level)
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray = compress(data, level(options))

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val level = level(options)
        val buffer = ByteArrayBuilder(1 shl 16)
        // One block: encoded whole at finish.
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
                val out = compress(buffer.takeByteArray(), level)
                sink.write(out, 0, out.size)
            }
        }
    }
}
