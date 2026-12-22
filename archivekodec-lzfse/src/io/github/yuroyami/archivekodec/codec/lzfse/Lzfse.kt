package io.github.yuroyami.archivekodec.codec.lzfse

import io.github.yuroyami.archivekodec.spi.SpiVersion
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.LzOutput
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Apple's LZFSE and LZVN, ported from the reference implementation (`lzfse 1.0`,
 * BSD-3-Clause). An LZFSE stream is a sequence of raw (`bvx-`), LZFSE (`bvx1`, `bvx2`) and LZVN
 * (`bvxn`) blocks ending with `bvx$`; concatenated streams are decoded one after another. LZVN
 * alone is the raw coder of Apple's compressed files, ending with its end-of-stream opcode.
 *
 * Decoding streams with a 256 KiB window, since no match reaches further back, and holds one
 * block's payload at a time: about 3.4 MiB, declared against [ArchiveLimits.maxDecoderMemory].
 * Encoding ([compress]) writes the bytes `lzfse -encode` writes, as one stream; it works on the
 * whole input, which it holds with the output and about 760 KiB of tables.
 */
public object Lzfse {
    /** The codec id of LZFSE streams, `lzfse`. */
    @JvmField
    public val ID: CodecId = CodecId("lzfse")

    /** The codec id of raw LZVN streams, `lzvn`. */
    @JvmField
    public val LZVN_ID: CodecId = CodecId("lzvn")

    /**
     * Decode the LZFSE stream or streams in [data].
     * @throws io.github.yuroyami.archivekodec.base.ArchiveFormatException for a malformed or truncated stream.
     * @throws DecompressionBombException if [limits] are exceeded.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun decompress(data: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray {
        checkMemory(limits)
        val out = LzOutput(limits, data.size)
        decodeAll(SourceBuffer(ByteSource.of(data)), out, limits)
        return out.take()
    }

    /**
     * Decode the LZFSE stream or streams read from [source] to [sink]; return the bytes written.
     * @throws ArchiveException for the failures of [decompress] and those of [source] or [sink].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        checkMemory(limits)
        val input = SourceBuffer(source)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = LzfseDecoder.WINDOW)
        out.compressedProgress = { input.streamPosition }
        decodeAll(input, out, limits)
        out.flush()
        return out.produced
    }

    /**
     * Decode one raw LZVN stream, ending with its end-of-stream opcode; bytes after it are refused.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveFormatException for a malformed or truncated stream.
     * @throws DecompressionBombException if [limits] are exceeded.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun decompressLzvn(data: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray {
        val out = LzOutput(limits, data.size)
        val end = Lzvn.decode(data, 0, data.size, out, -1, 0)
        if (end != data.size) throw io.github.yuroyami.archivekodec.base.ArchiveFormatException("lzvn: ${data.size - end} B after the end-of-stream opcode", end.toLong())
        return out.take()
    }

    /**
     * Decode one raw LZVN stream read from [source] to [sink]; return the bytes written.
     * @throws ArchiveException for the failures of [decompressLzvn] and those of [source] or [sink].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun decompressLzvn(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = Lzvn.MAX_DISTANCE + 1)
        out.compressedProgress = { input.streamPosition }
        Lzvn.decode(input, out)
        if (!input.atEnd()) throw io.github.yuroyami.archivekodec.base.ArchiveFormatException("lzvn: data after the end-of-stream opcode", input.streamPosition)
        out.flush()
        return out.produced
    }

    /**
     * Encode [data] as one LZFSE stream, byte for byte as `lzfse -encode` (lzfse 1.0) writes it:
     * input under 8 bytes as a raw block, under 4 KiB as one LZVN block when that is smaller, and
     * otherwise as LZFSE `bvx2` blocks of up to 10,000 matches and 40,000 literals.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the output cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun compress(data: ByteArray): ByteArray = LzfseEncoder.encode(data)

    /**
     * Encode [data] as one raw LZVN stream, ending with the end-of-stream opcode, as the
     * reference's `lzvn_encode_buffer` writes it for Apple's compressed files.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the output cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun compressLzvn(data: ByteArray): ByteArray = LzvnEncoder.encode(data)

    private fun decodeAll(input: SourceBuffer, out: LzOutput, limits: ArchiveLimits) {
        val decoder = LzfseDecoder(input, out, limits)
        do decoder.decodeStream() while (!input.atEnd())
    }

    private fun checkMemory(limits: ArchiveLimits) {
        if (LzfseDecoder.MEMORY > limits.maxDecoderMemory) {
            throw DecompressionBombException(
                "lzfse: decoding needs ${LzfseDecoder.MEMORY} B, more than the decoder memory limit ${limits.maxDecoderMemory} B", 0, null, null,
            )
        }
    }
}

internal object LzfseDecoding : Decoder {
    override val id: CodecId get() = Lzfse.ID
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Lzfse.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lzfse.decompress(source, sink, limits)
}

internal object LzvnDecoding : Decoder {
    override val id: CodecId get() = Lzfse.LZVN_ID
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Lzfse.decompressLzvn(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lzfse.decompressLzvn(source, sink, limits)
}

internal object LzfseEncoding : Encoder {
    override val id: CodecId get() = Lzfse.ID
    override fun compress(data: ByteArray): ByteArray = Lzfse.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = LzfseEncoder.session(sink)
}

internal object LzvnEncoding : Encoder {
    override val id: CodecId get() = Lzfse.LZVN_ID
    override fun compress(data: ByteArray): ByteArray = Lzfse.compressLzvn(data)
    override fun encoder(sink: ByteSink): EncoderSession = LzvnEncoder.session(sink)
}

internal object LzfseCodec : Codec, Decoder by LzfseDecoding, Encoder by LzfseEncoding {
    override val id: CodecId get() = Lzfse.ID
}

internal object LzvnCodec : Codec, Decoder by LzvnDecoding, Encoder by LzvnEncoding {
    override val id: CodecId get() = Lzfse.LZVN_ID
}

/**
 * The codecs of `archivekodec-lzfse`, for a consumer that depends on this module alone.
 * [register] adds them to a registry.
 */
public object LzfseCodecs {
    /**
     * LZFSE streams (`lzfse -encode`, XAR's `application/x-lzfse`, UDIF `ULFO` chunks). Encoding
     * writes what `lzfse -encode` writes; a streaming encoder keeps up to 1 MiB of the input.
     */
    @JvmStatic
    public val LZFSE: Codec get() = LzfseCodec

    /** Raw LZVN streams, as in Apple's compressed files. */
    @JvmStatic
    public val LZVN: Codec get() = LzvnCodec

    /** Every codec of this module: LZFSE, LZVN. */
    @JvmStatic
    public val ALL: List<Codec> get() = listOf(LZFSE, LZVN)

    /** [registry] with the LZFSE and LZVN codecs added. */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry = SpiVersion.checked("archivekodec-lzfse", SpiVersion.CURRENT, registry).with(LZFSE).with(LZVN)
}
