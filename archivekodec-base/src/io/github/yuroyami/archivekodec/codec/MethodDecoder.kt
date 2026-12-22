package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * A decoder for one wire method of one archive format: ZIP's method 14, 7z's coder `030101`,
 * SquashFS's compressor 4. Unlike a [Decoder], it knows the format's own framing of the method
 * and takes the coder properties and expected size the format stores. Archive readers resolve
 * their methods through [CodecRegistry.method], so a reader never calls a codec's internals.
 *
 * The reader keeps its own checks: sizes, checksums and error offsets. A method decoder must
 * enforce [MethodInput.limits] while it produces output and throw [ArchiveException]s.
 *
 * Calling one is stable. Implementing one requires opting in to
 * [ArchiveKodecImplementationApi], because members may be added to this interface.
 */
@SubclassOptInRequired(ArchiveKodecImplementationApi::class)
public interface MethodDecoder {
    /** The codec this method decodes with, which names it in listings and errors. */
    public val id: CodecId

    /**
     * Decode [input] into [sink] and return the number of bytes written.
     * @throws ArchiveException for malformed input, a limit, or a failure of the source or sink.
     */
    @Throws(ArchiveException::class)
    public fun decode(input: MethodInput, sink: ByteSink): Long

    /**
     * Decode [input] into a new array. The default collects [decode]'s output.
     * @throws ArchiveException as [decode] does.
     */
    @Throws(ArchiveException::class)
    public fun decodeToArray(input: MethodInput): ByteArray {
        val expected = input.expectedSize
        val out = ByteArrayBuilder(if (expected in 0..(1L shl 20)) expected.toInt() else 1 shl 16)
        decode(input, ByteSink { bytes, offset, length -> out.append(bytes, offset, length) })
        return out.takeByteArray()
    }
}

/**
 * What an archive reader hands a [MethodDecoder]: one coded stream and what the format stores
 * about it.
 */
public class MethodInput(
    /** The format's id, as [io.github.yuroyami.archivekodec.archive.ArchiveFormat.name] spells it: `zip`, `7z`. */
    @JvmField public val format: String,
    /** The wire id of the method as the format spells it: `14` for ZIP, `030101` for 7z. */
    @JvmField public val method: String,
    /** The method's stored properties, or an empty array when the format stores none. */
    @JvmField public val properties: ByteArray,
    /** The size the format declares for the output, or -1 when it declares none. */
    @JvmField public val expectedSize: Long,
    /** The limits to enforce while decoding. */
    @JvmField public val limits: ArchiveLimits,
    /** The coded bytes. */
    @JvmField public val source: ByteSource,
    /**
     * The sizes of the coded blocks, for a method whose data is a run of separately framed
     * blocks, such as CAB's MSZIP; null for one stream.
     */
    @JvmField public val blocks: IntArray? = null,
) {
    /** The coded bytes as one array: the array itself when [source] came from [ByteSource.of] over a whole array. */
    internal fun bytes(): ByteArray = (source as? ArraySource)?.whole() ?: run {
        val out = ByteArrayBuilder(64 * 1024)
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val n = source.read(chunk, 0, chunk.size)
            if (n < 0) break
            if (n == 0) throw io.github.yuroyami.archivekodec.base.ArchiveFormatException("the source returned 0 bytes for a read of ${chunk.size}", out.size.toLong())
            out.append(chunk, 0, n)
        }
        out.takeByteArray()
    }

    /**
     * [limits] with the output capped at [expectedSize], so a stream that runs past it fails with a
     * [io.github.yuroyami.archivekodec.security.DecompressionBombException] naming that size.
     */
    public fun capped(): ArchiveLimits =
        if (expectedSize >= 0 && expectedSize < limits.maxUncompressedBytes) limits.copy { maxUncompressedBytes = expectedSize } else limits

    override fun toString(): String = "MethodInput(format=$format, method=$method, expectedSize=$expectedSize)"
}

/** A method decoder backed by a function from the whole input to the whole output. */
@ArchiveKodecSpi public class ArrayMethod(override val id: CodecId, private val run: (MethodInput, ByteArray) -> ByteArray) : MethodDecoder {
    override fun decode(input: MethodInput, sink: ByteSink): Long {
        val out = decodeToArray(input)
        if (out.isNotEmpty()) sink.write(out, 0, out.size)
        return out.size.toLong()
    }

    override fun decodeToArray(input: MethodInput): ByteArray = run(input, input.bytes())
}

/** A method decoder that runs a plain [Decoder] over the stream: the binding of a codec to a method number. */
internal class DecoderMethod(private val decoder: Decoder) : MethodDecoder {
    override val id: CodecId get() = decoder.id
    override fun decode(input: MethodInput, sink: ByteSink): Long = decoder.decompress(input.source, sink, input.limits)
    override fun decodeToArray(input: MethodInput): ByteArray = decoder.decompress(input.bytes(), input.limits)
}
