package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

import io.github.yuroyami.archivekodec.codec.ArrayMethod
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/** The archive wire methods that LZO1X decodes and encodes. */
@InternalArchiveKodecApi public object LzoMethods {
    /** SquashFS compressor 3: one raw LZO1X block, at most the limits' output size. */
    public val SQUASHFS_LZO: MethodDecoder = ArrayMethod(CodecId("lzo")) { input, bytes ->
        Lzo1x.decode(bytes, 0, bytes.size, input.limits.maxUncompressedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    /**
     * SquashFS compressor 3 for writing: one raw LZO1X block per block, from this module's
     * single-pass LZO1X-1 style encoder. It takes no options. Its properties are the compressor
     * options that name the algorithm, `lzo1x_1` (0), with level 0, since `mksquashfs` assumes
     * `lzo1x_999` when they are absent.
     */
    public val SQUASHFS_LZO_ENCODER: MethodEncoder = SquashfsLzoEncoder
}

/** SquashFS's LZO compressor (3): raw LZO1X blocks, and the algorithm and level options. */
@OptIn(ExperimentalArchiveImplementation::class)
private object SquashfsLzoEncoder : MethodEncoder {
    override val id: CodecId get() = CodecId("lzo")

    private val PROPERTIES = ByteArray(8) // algorithm lzo1x_1 (0), compression level 0

    override fun check(options: CodecOptions?) {
        require(options == null) { "SquashFS LZO takes no options, not ${options!!::class.simpleName}" }
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        check(options)
        val out = Lzo1x.encode(data)
        sink.write(out, 0, out.size)
        return PROPERTIES.copyOf()
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray {
        check(options)
        return Lzo1x.encode(data)
    }

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        check(options)
        val buffer = ByteArrayBuilder(1 shl 16)
        // One block: encoded whole at finish.
        return object : MethodEncoderSession {
            private var finished = false
            override val properties: ByteArray get() = PROPERTIES.copyOf()
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(!finished) { "the session is finished" }
                buffer.append(bytes, offset, length)
            }
            override fun flush() {}
            override fun fullFlush() {}
            override fun finish() {
                if (finished) return
                finished = true
                val out = Lzo1x.encode(buffer.takeByteArray())
                sink.write(out, 0, out.size)
            }
        }
    }
}
