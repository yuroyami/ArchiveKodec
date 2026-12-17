package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * An encoder for one wire method of one archive format, the mirror of [MethodDecoder]: ZIP's
 * method 14 with ZIP's own LZMA header and end marker, or a 7z coder. It writes the method's
 * bytes as the format frames them and returns the method's properties: what the format stores
 * outside the coded stream (7z's coder properties), or an empty array when the format stores
 * none, as ZIP does. Archive writers resolve their methods through
 * [CodecRegistry.methodEncoder], so a writer never depends on a codec's module.
 *
 * Output is a function of the data and the options alone: no clock and no random source.
 *
 * Calling one is stable. Implementing one requires opting in to
 * [ExperimentalArchiveImplementation], because members may be added to this interface.
 */
@SubclassOptInRequired(ExperimentalArchiveImplementation::class)
public interface MethodEncoder {
    /** The codec this method encodes with, which names it in listings and errors. */
    public val id: CodecId

    /**
     * Check that this method takes [options] (null for its defaults) without encoding anything,
     * so a writer can refuse an entry before it writes the entry's header.
     * @throws IllegalArgumentException if this method does not take [options]' class or a setting.
     */
    @Throws(IllegalArgumentException::class)
    public fun check(options: CodecOptions?)

    /**
     * Encode all of [data] with [options] (null for the method's defaults) into [sink] and return
     * the method's properties.
     * @throws IllegalArgumentException as [check] does.
     * @throws ArchiveException if the sink fails or the output cannot be held.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray

    /**
     * Open a streaming encoder that writes the method's bytes to [sink] as input arrives.
     * @throws IllegalArgumentException as [check] does.
     */
    @Throws(IllegalArgumentException::class)
    public fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession

    /**
     * Encode all of [data] into a new array, dropping the properties: for formats that store
     * none outside the stream, such as ZIP.
     * @throws IllegalArgumentException as [check] does.
     * @throws ArchiveException if the output cannot be held.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray {
        val out = ByteArrayBuilder(maxOf(64, data.size / 2))
        encode(data, options, ByteSink { bytes, offset, length -> out.append(bytes, offset, length) })
        return out.takeByteArray()
    }
}

/** A streaming [MethodEncoder]: an [EncoderSession] that also gives the method's properties. */
public interface MethodEncoderSession : EncoderSession {
    /** The method's properties, as [MethodEncoder.encode] returns them; complete once [finish] returns. */
    public val properties: ByteArray
}

/**
 * A method encoder that runs a plain [Encoder]: the binding of a codec whose stream is the
 * method's bytes, such as ZIP's bzip2 (12), zstd (93), xz (95) and PPMd (98). It has no properties.
 */
@InternalArchiveKodecApi
@OptIn(ExperimentalArchiveImplementation::class)
public class EncoderMethod(private val encoder: Encoder) : MethodEncoder {
    override val id: CodecId get() = encoder.id

    override fun check(options: CodecOptions?) {
        if (options != null) encoder.compress(ByteArray(0), options)
    }

    override fun encode(data: ByteArray, options: CodecOptions?, sink: ByteSink): ByteArray {
        val out = encodeToArray(data, options)
        if (out.isNotEmpty()) sink.write(out, 0, out.size)
        return ByteArray(0)
    }

    override fun encodeToArray(data: ByteArray, options: CodecOptions?): ByteArray =
        if (options == null) encoder.compress(data) else encoder.compress(data, options)

    override fun encoder(sink: ByteSink, options: CodecOptions?): MethodEncoderSession {
        val session = if (options == null) encoder.encoder(sink) else encoder.encoder(sink, options)
        return object : MethodEncoderSession, EncoderSession by session {
            override val properties: ByteArray get() = ByteArray(0)
        }
    }

    override fun toString(): String = "EncoderMethod(${encoder.id.name})"
}
