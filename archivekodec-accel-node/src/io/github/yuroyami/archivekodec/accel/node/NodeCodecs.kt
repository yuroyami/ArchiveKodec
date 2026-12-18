package io.github.yuroyami.archivekodec.accel.node

import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import io.github.yuroyami.archivekodec.codec.brotli.encoder.BrotliEncoderCodec
import io.github.yuroyami.archivekodec.codec.deflate.DeflateCodec
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.deflate.DeflateStrategy
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.wrapper.GzipCodec
import io.github.yuroyami.archivekodec.wrapper.ZlibCodec

/**
 * DEFLATE, zlib, gzip and brotli through Node's own zlib (D4 of design/stage-5-speed.md).
 *
 * Each codec here is the pure codec of the same id with two calls handed to Node when it runs
 * in Node.js ([isAvailable]):
 *
 * - `decompress(data, limits)`: Node decodes under an output cap of what [limits] allow (the
 *   smaller of `maxUncompressedBytes` and `maxCompressionRatio` times the input). The result
 *   is used only if Node read the whole input; on anything else (trailing bytes, an error, the
 *   cap reached) the pure codec decodes the input, so the result and the error, limit errors
 *   included, are the pure codec's.
 * - `compress(data)` and `compress(data, options)` with a plain level (DEFLATE, zlib and gzip
 *   0 to 9, brotli 0 to 11): Node's zlib or brotli encodes. The output is Node's, deterministic
 *   for a Node version but not the pure encoder's bytes; every decoder reads it. Other options
 *   go to the pure encoder, which also checks them.
 *
 * Streaming calls (`decompress` from a source or to a sink, `encoder`) stay with the pure codecs,
 * whose memory is bounded. Outside Node every call goes to the pure codec.
 */
public object NodeCodecs {
    /** Whether Node's zlib is reachable here: Node.js with `process.getBuiltinModule` (Node 20.16, 22.3 and later). */
    public val isAvailable: Boolean get() = NodeZlib.module != null

    /** DEFLATE (raw), through `inflateRawSync` and `deflateRawSync`. */
    public val DEFLATE: Codec = NodeCodec(DeflateCodec, Kind.DEFLATE)

    /** zlib, through `inflateSync` and `deflateSync`. */
    public val ZLIB: Codec = NodeCodec(ZlibCodec, Kind.ZLIB)

    /** gzip, every member, through `gunzipSync` and `gzipSync`. */
    public val GZIP: Codec = NodeCodec(GzipCodec, Kind.GZIP)

    /** Brotli, through `brotliDecompressSync` and `brotliCompressSync`. */
    public val BROTLI: Codec = NodeCodec(BrotliEncoderCodec, Kind.BROTLI)

    /** [registry] with the four codecs here in place of its own for the same ids. */
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-accel-node", SpiVersion.CURRENT, registry).with(DEFLATE).with(ZLIB).with(GZIP).with(BROTLI)
}

internal enum class Kind(val decode: String, val encode: String) {
    DEFLATE("inflateRawSync", "deflateRawSync"),
    ZLIB("inflateSync", "deflateSync"),
    GZIP("gunzipSync", "gzipSync"),
    BROTLI("brotliDecompressSync", "brotliCompressSync"),
}

/** The pure codec [pure], with whole-array calls through Node when it can take them. */
internal class NodeCodec(private val pure: Codec, private val kind: Kind) : Codec, Decoder by pure, Encoder by pure {
    override val id: CodecId get() = pure.id

    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        NodeZlib.decode(kind, data, limits) ?: pure.decompress(data, limits)

    override fun decompress(data: ByteArray): ByteArray = decompress(data, ArchiveLimits.DEFAULT)

    override fun compress(data: ByteArray): ByteArray =
        NodeZlib.encode(kind, data, if (kind == Kind.BROTLI) BROTLI_DEFAULT_QUALITY else DEFLATE_DEFAULT_LEVEL) ?: pure.compress(data)

    override fun compress(data: ByteArray, options: CodecOptions): ByteArray {
        val level = nodeLevel(options) ?: return pure.compress(data, options)
        return NodeZlib.encode(kind, data, level) ?: pure.compress(data, options)
    }

    /** The level Node encodes [options] at, or null when they are for the pure encoder alone. */
    private fun nodeLevel(options: CodecOptions): Int? = if (kind == Kind.BROTLI) {
        when (options) {
            is LevelOptions -> options.level.takeIf { it in 0..11 }
            is BrotliOptions -> options.quality.takeIf { options.window == null && !options.largeWindow }
            else -> null
        }
    } else {
        when (options) {
            is LevelOptions -> options.level.takeIf { it in 0..9 }
            is DeflateOptions -> options.level.takeIf {
                it in 0..9 && options.strategy == DeflateStrategy.DEFAULT && options.windowBits == 15 &&
                    options.dictionary == null && options.iterations == 0 && !options.usePlatformDeflater
            }
            else -> null
        }
    }

    override fun toString(): String = "NodeCodecs.${kind.name}"

    private companion object {
        const val DEFLATE_DEFAULT_LEVEL = 6
        const val BROTLI_DEFAULT_QUALITY = 11
    }
}

internal object NodeZlib {
    /** `node:zlib`, or null outside Node. */
    val module: dynamic by lazy {
        val process: dynamic = js("typeof process === 'undefined' ? undefined : process")
        if (process == undefined || jsTypeOf(process.getBuiltinModule) != "function") {
            null
        } else {
            try {
                process.getBuiltinModule("node:zlib")
            } catch (_: dynamic) {
                null
            }
        }
    }

    /** The most output [limits] allow from [inputSize] bytes, as checkOutputSize and checkRatio allow it. */
    private fun allowed(limits: ArchiveLimits, inputSize: Int): Long {
        var max = limits.maxUncompressedBytes
        if (inputSize > 0) {
            val ratio = limits.maxCompressionRatio.toLong()
            if (ratio <= Long.MAX_VALUE / inputSize) max = minOf(max, ratio * inputSize)
        }
        return max
    }

    /** [data] decoded by Node, or null when the pure codec should decode it. */
    fun decode(kind: Kind, data: ByteArray, limits: ArchiveLimits): ByteArray? {
        val zlib = module ?: return null
        // Node takes a cap of at least one byte; a ByteArray holds at most this many.
        val cap = minOf(allowed(limits, data.size), MAX_ARRAY.toLong())
        if (cap < 1) return null
        val options: dynamic = js("({})")
        options.info = true
        options.maxOutputLength = cap.toDouble()
        val result: dynamic = try {
            zlib[kind.decode](view(data), options)
        } catch (_: dynamic) {
            return null
        }
        // Trailing bytes Node skipped are for the pure codec to judge.
        if (result.engine.bytesWritten != data.size) return null
        return copy(result.buffer)
    }

    /** [data] encoded by Node at [level], or null outside Node. */
    fun encode(kind: Kind, data: ByteArray, level: Int): ByteArray? {
        val zlib = module ?: return null
        val options: dynamic = js("({})")
        if (kind == Kind.BROTLI) {
            val params: dynamic = js("({})")
            params[zlib.constants.BROTLI_PARAM_QUALITY] = level
            params[zlib.constants.BROTLI_PARAM_SIZE_HINT] = data.size
            options.params = params
        } else {
            options.level = level
        }
        val buffer: dynamic = try {
            zlib[kind.encode](view(data), options)
        } catch (_: dynamic) {
            return null
        }
        return copy(buffer)
    }

    /** The bytes of [data] as a Uint8Array over the same memory (a ByteArray is an Int8Array). */
    @Suppress("UNUSED_VARIABLE")
    private fun view(data: ByteArray): dynamic {
        val bytes = data.asDynamic()
        return js("new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.length)")
    }

    /** A Buffer's bytes in a ByteArray of their own: small Buffers share a pool with others. */
    @Suppress("UNUSED_PARAMETER")
    private fun copy(buffer: dynamic): ByteArray {
        val out: dynamic = js("new Int8Array(buffer.buffer, buffer.byteOffset, buffer.length).slice()")
        return out.unsafeCast<ByteArray>()
    }

    private const val MAX_ARRAY = Int.MAX_VALUE - 8
}
