package io.github.yuroyami.archivekodec.codec.lzfse

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.LzOutput
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Apple's LZFSE and LZVN, decode only, ported from the reference implementation
 * (`lzfse 1.0`, BSD-3-Clause). An LZFSE stream is a sequence of raw (`bvx-`), LZFSE (`bvx1`,
 * `bvx2`) and LZVN (`bvxn`) blocks ending with `bvx$`; concatenated streams are decoded one
 * after another. LZVN alone is the raw coder of Apple's compressed files, ending with its
 * end-of-stream opcode.
 *
 * Decoding streams with a 256 KiB window, since no match reaches further back, and holds one
 * block's payload at a time: about 3.4 MiB, declared against [ArchiveLimits.maxDecoderMemory].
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
}

/**
 * The decoders of `archivekodec-lzfse`, for a consumer that depends on this module alone.
 * [register] adds them to a registry.
 */
public object LzfseCodecs {
    /** LZFSE streams (`lzfse -encode`, XAR's `application/x-lzfse`, UDIF `ULFO` chunks). */
    @JvmStatic
    public val LZFSE: Decoder get() = LzfseDecoding

    /** Raw LZVN streams, as in Apple's compressed files. */
    @JvmStatic
    public val LZVN: Decoder get() = LzvnDecoding

    /** Every decoder of this module: LZFSE, LZVN. */
    @JvmStatic
    public val ALL: List<Decoder> get() = listOf(LZFSE, LZVN)

    /** [registry] with the LZFSE and LZVN decoders added. */
    @JvmStatic
    public fun register(registry: CodecRegistry): CodecRegistry = registry.withDecoder(LZFSE).withDecoder(LZVN)
}
