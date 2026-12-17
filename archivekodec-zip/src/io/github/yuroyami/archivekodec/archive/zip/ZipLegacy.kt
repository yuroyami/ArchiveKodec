package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ExperimentalArchiveImplementation
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException

/**
 * ZIP's legacy methods, which only ZIP uses: Shrink (1), Reduce (2 to 5, compression factors 1
 * to 4) and Implode (6). [ZipReader] and [ZipStreamReader] decode them without a registry, as
 * 7z's reader does BCJ2; a registry that binds one of these method numbers, through
 * [io.github.yuroyami.archivekodec.codec.CodecRegistry.withMethod] or a codec for the number,
 * replaces the built-in decoder.
 *
 * The readers hand Implode the entry's general purpose flags as [MethodInput.properties], two
 * bytes little-endian: bit 1 selects the 8 KiB window, bit 2 the literal tree.
 */
internal object ZipLegacy {
    val SHRINK_ID: CodecId = CodecId("shrink")
    val REDUCE_ID: CodecId = CodecId("reduce")
    val IMPLODE_ID: CodecId = CodecId("implode")

    private val SHRINK: MethodDecoder = Legacy(SHRINK_ID) { input, sink -> ZipUnshrink.decode(input.source, sink, input.capped()) }

    private val REDUCE: MethodDecoder = Legacy(REDUCE_ID) { input, sink ->
        val factor = (input.method.toIntOrNull() ?: 0) - 1
        if (factor !in 1..4) throw ArchiveFormatException("ZIP reduce: method ${input.method} is not 2 to 5")
        ZipExpand.decode(input.source, sink, input.capped(), factor, requireSize(input, "reduce"))
    }

    private val IMPLODE: MethodDecoder = Legacy(IMPLODE_ID) { input, sink ->
        val properties = input.properties
        if (properties.size < 2) throw ArchiveFormatException("ZIP implode: the general purpose flags are missing")
        val flags = (properties[0].toInt() and 0xFF) or ((properties[1].toInt() and 0xFF) shl 8)
        ZipExplode.decode(input.source, sink, input.capped(), flags, requireSize(input, "implode"))
    }

    /** The built-in decoder of ZIP [method], or null when the method is not a legacy one. */
    fun decoder(method: Int): MethodDecoder? = when (method) {
        1 -> SHRINK
        2, 3, 4, 5 -> REDUCE
        6 -> IMPLODE
        else -> null
    }

    /** What the readers pass as [MethodInput.properties] for ZIP [method]: Implode's flags, else nothing. */
    fun properties(method: Int, flags: Int): ByteArray =
        if (method == 6) byteArrayOf(flags.toByte(), (flags ushr 8).toByte()) else EMPTY

    private val EMPTY = ByteArray(0)

    private fun requireSize(input: MethodInput, name: String): Long {
        if (input.expectedSize < 0) throw ArchiveFormatException("ZIP $name: the stream has no end marker, so it needs the declared size")
        return input.expectedSize
    }

    /** Fail before allocating [bytes] of tables when they pass [ArchiveLimits.maxDecoderMemory]. */
    fun checkMemory(limits: ArchiveLimits, bytes: Long, name: String) {
        if (bytes > limits.maxDecoderMemory) {
            throw DecompressionBombException("ZIP $name: $bytes B of decoder tables exceed the decoder memory limit ${limits.maxDecoderMemory} B")
        }
    }
}

@OptIn(ExperimentalArchiveImplementation::class)
private class Legacy(override val id: CodecId, private val run: (MethodInput, ByteSink) -> Long) : MethodDecoder {
    override fun decode(input: MethodInput, sink: ByteSink): Long = run(input, sink)
}

/**
 * The bit order every legacy method uses: least significant bit first, bytes in order.
 * [consumed] counts the bytes taken in so far, for error offsets relative to the data.
 */
internal class LegacyBits(private val source: ByteSource, private val name: String) {
    private val buffer = ByteArray(4096)
    private var at = 0
    private var end = 0
    private var ended = false
    private var bits = 0L
    private var count = 0
    var consumed: Long = 0L
        private set

    private fun refill(): Boolean {
        if (at == end) {
            if (ended) return false
            val n = source.read(buffer, 0, buffer.size)
            if (n <= 0) {
                ended = true
                return false
            }
            at = 0
            end = n
        }
        bits = bits or ((buffer[at++].toLong() and 0xFF) shl count)
        count += 8
        consumed++
        return true
    }

    /** True when [n] more bits (at most 32) are there to read. */
    fun has(n: Int): Boolean {
        while (count < n) if (!refill()) return false
        return true
    }

    /** The next [n] bits, 0 to 32, as an unsigned value. */
    fun read(n: Int): Int {
        if (!has(n)) throw fail("the data ends early")
        val value = (bits and ((1L shl n) - 1)).toInt()
        bits = bits ushr n
        count -= n
        return value
    }

    fun fail(message: String): ArchiveFormatException = ArchiveFormatException("ZIP $name: $message", consumed)
}

/**
 * The output of a legacy decoder: an 8 KiB ring, which is also the history a match copies from,
 * written to the sink each time it fills. History before the start reads as zeros, as Reduce and
 * Implode define it, since the ring starts zeroed and no distance reaches past 8 KiB.
 */
internal class LegacyOutput(private val sink: ByteSink, private val limits: ArchiveLimits) {
    private val ring = ByteArray(WINDOW)
    private var position = 0
    private var flushed = 0
    private val maximum = limits.maxUncompressedBytes
    var total: Long = 0L
        private set

    fun put(value: Int) {
        if (total >= maximum) limits.checkOutputSize(total + 1)
        ring[position] = value.toByte()
        position = (position + 1) and MASK
        total++
        if (position == 0) {
            sink.write(ring, flushed, WINDOW - flushed)
            flushed = 0
        }
    }

    /** Copy [length] bytes from [distance] back, 1 to 8192, overlapping forward. */
    fun copy(distance: Int, length: Int) {
        var from = (position - distance) and MASK
        repeat(length) {
            put(ring[from].toInt())
            from = (from + 1) and MASK
        }
    }

    /** Write what is left and return the output size. */
    fun finish(): Long {
        if (position > flushed) sink.write(ring, flushed, position - flushed)
        flushed = position
        return total
    }

    companion object {
        const val WINDOW: Int = 8192
        private const val MASK = WINDOW - 1
    }
}
