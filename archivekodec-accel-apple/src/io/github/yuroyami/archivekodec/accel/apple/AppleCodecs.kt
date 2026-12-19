package io.github.yuroyami.archivekodec.accel.apple

import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.deflate.DeflateCodec
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.deflate.DeflateStrategy
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.wrapper.GzipCodec
import io.github.yuroyami.archivekodec.wrapper.ZlibCodec
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.pin
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import platform.zlib.ZLIB_VERSION
import platform.zlib.Z_BUF_ERROR
import platform.zlib.Z_DEFAULT_STRATEGY
import platform.zlib.Z_DEFLATED
import platform.zlib.Z_FINISH
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.deflate
import platform.zlib.deflateEnd
import platform.zlib.deflateInit2_
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2_
import platform.zlib.inflateReset
import platform.zlib.z_stream
import platform.zlib.zlibVersion

/**
 * DEFLATE, zlib and gzip through the libz that ships with every Apple OS (D4 of
 * design/stage-5-speed.md). Nothing is bundled: Kotlin/Native's `platform.zlib` links the
 * system's `libz.dylib`.
 *
 * Each codec here is the pure codec of the same id with two calls handed to libz:
 *
 * - `decompress(data, limits)`: libz decodes into at most one byte more than [limits] allow
 *   (the smaller of `maxUncompressedBytes` and `maxCompressionRatio` times the input). The
 *   result is used only if libz reached the end of the stream (of every gzip member) and read
 *   the whole input within what the limits allow; on anything else (trailing bytes, an error,
 *   a preset dictionary, the cap passed) the pure codec decodes the input, so the result and
 *   the error, limit errors included, are the pure codec's.
 * - `compress(data)` and `compress(data, options)` with a plain level 0 to 9: libz encodes. The
 *   output is libz's, deterministic for a libz version but not the pure encoder's bytes; every
 *   decoder reads it. Other options go to the pure encoder, which also checks them.
 *
 * Streaming calls (`decompress` from a source or to a sink, `encoder`) stay with the pure codecs,
 * whose memory is bounded. The Compression framework's codecs (LZFSE, LZ4, LZMA) are not here
 * yet.
 */
public object AppleCodecs {
    /** The version of the system libz these codecs call, as `zlibVersion()` gives it. */
    public val libzVersion: String get() = zlibVersion()?.toKString() ?: ""

    /** DEFLATE (raw), through `inflate` and `deflate` with a window of -15 bits. */
    public val DEFLATE: Codec = LibzCodec(DeflateCodec, Kind.DEFLATE)

    /** zlib, through `inflate` and `deflate` with a window of 15 bits. */
    public val ZLIB: Codec = LibzCodec(ZlibCodec, Kind.ZLIB)

    /** gzip, every member, through `inflate` and `deflate` with a window of 31 bits. */
    public val GZIP: Codec = LibzCodec(GzipCodec, Kind.GZIP)

    /** [registry] with the three codecs here in place of its own for the same ids. */
    public fun register(registry: CodecRegistry): CodecRegistry =
        SpiVersion.checked("archivekodec-accel-apple", SpiVersion.CURRENT, registry).with(DEFLATE).with(ZLIB).with(GZIP)
}

/** The three framings, by the `windowBits` libz takes for each. */
internal enum class Kind(val windowBits: Int) {
    DEFLATE(-15),
    ZLIB(15),
    GZIP(31),
}

/** The pure codec [pure], with whole-array calls through libz when it can take them. */
internal class LibzCodec(private val pure: Codec, private val kind: Kind) : Codec, Decoder by pure, Encoder by pure {
    override val id: CodecId get() = pure.id

    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray =
        Libz.decode(kind, data, limits) ?: pure.decompress(data, limits)

    override fun decompress(data: ByteArray): ByteArray = decompress(data, ArchiveLimits.DEFAULT)

    override fun compress(data: ByteArray): ByteArray =
        Libz.encode(kind, data, DEFAULT_LEVEL) ?: pure.compress(data)

    override fun compress(data: ByteArray, options: CodecOptions): ByteArray {
        val level = libzLevel(options) ?: return pure.compress(data, options)
        return Libz.encode(kind, data, level) ?: pure.compress(data, options)
    }

    /** The level libz encodes [options] at, or null when they are for the pure encoder alone. */
    private fun libzLevel(options: CodecOptions): Int? = when (options) {
        is LevelOptions -> options.level.takeIf { it in 0..9 }
        is DeflateOptions -> options.level.takeIf {
            it in 0..9 && options.strategy == DeflateStrategy.DEFAULT && options.windowBits == 15 &&
                options.dictionary == null && options.iterations == 0 && !options.usePlatformDeflater
        }
        else -> null
    }

    override fun toString(): String = "AppleCodecs.${kind.name}"

    private companion object {
        const val DEFAULT_LEVEL = 6
    }
}

internal object Libz {
    /** The most output [limits] allow from [inputSize] bytes, as checkOutputSize and checkRatio allow it. */
    private fun allowed(limits: ArchiveLimits, inputSize: Int): Long {
        var max = limits.maxUncompressedBytes
        if (inputSize > 0) {
            val ratio = limits.maxCompressionRatio.toLong()
            if (ratio <= Long.MAX_VALUE / inputSize) max = minOf(max, ratio * inputSize)
        }
        return max
    }

    /** [data] decoded by libz, or null when the pure codec should decode it. */
    fun decode(kind: Kind, data: ByteArray, limits: ArchiveLimits): ByteArray? {
        // An empty input is no stream: the pure codec says how it fails.
        if (data.isEmpty()) return null
        val cap = minOf(allowed(limits, data.size), (MAX_ARRAY - 1).toLong())
        if (cap < 0) return null
        // One byte past the cap tells output over the limits from output that ends at it.
        val room = cap.toInt() + 1
        return memScoped {
            val stream = alloc<z_stream>()
            stream.zalloc = null
            stream.zfree = null
            stream.opaque = null
            stream.next_in = null
            stream.avail_in = 0u
            if (inflateInit2_(stream.ptr, kind.windowBits, ZLIB_VERSION, sizeOf<z_stream>().toInt()) != Z_OK) return@memScoped null
            val input = data.pin()
            try {
                stream.next_in = input.addressOf(0).reinterpret()
                stream.avail_in = data.size.toUInt()
                inflateAll(stream, kind, room)?.takeIf { it.size <= cap }
            } finally {
                input.unpin()
                inflateEnd(stream.ptr)
            }
        }
    }

    /** What [stream] inflates to, at most [room] bytes, or null when libz did not read it cleanly to its end. */
    private fun inflateAll(stream: z_stream, kind: Kind, room: Int): ByteArray? {
        var out = ByteArray(minOf(room.toLong(), maxOf(INITIAL_OUTPUT.toLong(), stream.avail_in.toLong() * 4)).toInt())
        var written = 0
        while (true) {
            if (written == out.size) {
                if (out.size == room) return null
                out = out.copyOf(minOf(room.toLong(), out.size * 2L).toInt())
            }
            val output = out.pin()
            val code = try {
                stream.next_out = output.addressOf(written).reinterpret()
                stream.avail_out = (out.size - written).toUInt()
                inflate(stream.ptr, Z_NO_FLUSH)
            } finally {
                written = out.size - stream.avail_out.toInt()
                output.unpin()
            }
            when (code) {
                Z_STREAM_END -> when {
                    stream.avail_in == 0u -> return out.copyOf(written)
                    // Another gzip member; libz's own gunzip reads them the same way.
                    kind == Kind.GZIP -> if (inflateReset(stream.ptr) != Z_OK) return null
                    // Trailing bytes are for the pure codec to judge.
                    else -> return null
                }
                // Out of output room: grow and go on. Room left over: libz ran out of input, a truncated stream.
                Z_OK, Z_BUF_ERROR -> if (written < out.size) return null
                // A preset dictionary, damaged data, or anything else.
                else -> return null
            }
        }
    }

    /** [data] encoded by libz at [level], or null when libz cannot take it. */
    fun encode(kind: Kind, data: ByteArray, level: Int): ByteArray? = memScoped {
        val stream = alloc<z_stream>()
        stream.zalloc = null
        stream.zfree = null
        stream.opaque = null
        stream.next_in = null
        stream.avail_in = 0u
        val init = deflateInit2_(
            stream.ptr, level, Z_DEFLATED, kind.windowBits, MEM_LEVEL, Z_DEFAULT_STRATEGY, ZLIB_VERSION, sizeOf<z_stream>().toInt(),
        )
        if (init != Z_OK) return@memScoped null
        try {
            val input = data.pin()
            try {
                // A pinned array needs an element to point at; an empty input gives libz no bytes to read.
                stream.next_in = if (data.isEmpty()) null else input.addressOf(0).reinterpret()
                stream.avail_in = data.size.toUInt()
                deflateAll(stream, data.size)
            } finally {
                input.unpin()
            }
        } finally {
            deflateEnd(stream.ptr)
        }
    }

    /**
     * What [stream] deflates to with `Z_FINISH`, or null when libz fails. The first buffer is zlib's
     * documented bound (compressBound, plus the gzip wrapper's extra bytes), which libz never passes;
     * the buffer still grows if it does. deflateBound itself takes and returns a uLong, 32 bits wide
     * on watchosArm64 and 64 elsewhere, which shared Apple code cannot call.
     */
    private fun deflateAll(stream: z_stream, size: Int): ByteArray? {
        val bound = size.toLong() + (size shr 12) + (size shr 14) + (size shr 25) + 13 + GZIP_EXTRA
        var out = ByteArray(minOf(bound, MAX_ARRAY.toLong()).toInt())
        var written = 0
        while (true) {
            if (written == out.size) {
                if (out.size == MAX_ARRAY) return null
                out = out.copyOf(minOf(MAX_ARRAY.toLong(), out.size * 2L).toInt())
            }
            val output = out.pin()
            val code = try {
                stream.next_out = output.addressOf(written).reinterpret()
                stream.avail_out = (out.size - written).toUInt()
                deflate(stream.ptr, Z_FINISH)
            } finally {
                written = out.size - stream.avail_out.toInt()
                output.unpin()
            }
            when (code) {
                Z_STREAM_END -> return out.copyOf(written)
                // Z_FINISH stops short only when the output is full.
                Z_OK, Z_BUF_ERROR -> if (written < out.size) return null
                else -> return null
            }
        }
    }

    private const val MAX_ARRAY = Int.MAX_VALUE - 8
    private const val INITIAL_OUTPUT = 64 * 1024
    private const val MEM_LEVEL = 8

    /** The gzip wrapper's header and trailer (18 bytes) less the zlib wrapper's (6) that compressBound counts. */
    private const val GZIP_EXTRA = 12
}
