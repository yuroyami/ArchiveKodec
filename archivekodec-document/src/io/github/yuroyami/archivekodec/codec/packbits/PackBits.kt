package io.github.yuroyami.archivekodec.codec.packbits

import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.LzOutput
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.DecodeResult
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * PackBits run-length coding (TIFF 6.0, section 9) and PDF's `RunLengthDecode` (ISO 32000-1,
 * 7.4.5), which differ only in the length byte 128.
 *
 * A length byte n from 0 to 127 copies the next n + 1 bytes. A length byte from 129 to 255 repeats
 * the next byte 257 - n times. [PackBitsOptions.variant] says what 128 means.
 *
 * ```kotlin
 * val row = PackBits.decode(strip, PackBitsOptions.DEFAULT, expectedSize = rowBytes.toLong()).output
 * val stream = PackBits.encode(data, PackBitsOptions.PDF_RUN_LENGTH)
 * ```
 *
 * Both directions hold no state between calls, so threads can share them.
 */
public object PackBits {

    /**
     * Decode [input] with [PackBitsOptions.DEFAULT].
     *
     * @throws ArchiveFormatException if a literal run or a repeat runs past the end of the input.
     * @throws DecompressionBombException if the output or the ratio exceeds the default limits.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun decode(input: ByteArray): ByteArray = decode(input, PackBitsOptions.DEFAULT).output

    /**
     * Decode the whole of [input] under [options]. See the overload with a range.
     *
     * @throws IllegalArgumentException if [expectedSize] is below -1.
     * @throws ArchiveFormatException for damaged input, unless [keepPartialOutput] is set.
     * @throws DecompressionBombException if the output or the ratio exceeds [limits].
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun decode(
        input: ByteArray, options: PackBitsOptions, expectedSize: Long = -1, limits: ArchiveLimits = ArchiveLimits.DEFAULT,
        keepPartialOutput: Boolean = false,
    ): DecodeResult = decode(input, 0, input.size, options, expectedSize, limits, keepPartialOutput)

    /**
     * Decode the data that starts at [offset] and lies within the next [length] bytes of [input].
     *
     * Without [expectedSize], the data ends where the input ends, or at the length
     * byte 128 of [PackBitsVariant.PDF_RUN_LENGTH]. With it, the decode stops once it has that many
     * bytes, and fewer bytes is damage. With [keepPartialOutput], damage gives the
     * bytes decoded before it, and [DecodeResult.error] holds the failure. A limit always throws.
     *
     * @throws IllegalArgumentException if [offset] and [length] do not lie inside [input], or [expectedSize] is below -1.
     * @throws ArchiveFormatException for damaged input, unless [keepPartialOutput] is set.
     * @throws DecompressionBombException if the output or the ratio exceeds [limits].
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun decode(
        input: ByteArray, offset: Int, length: Int, options: PackBitsOptions, expectedSize: Long = -1,
        limits: ArchiveLimits = ArchiveLimits.DEFAULT, keepPartialOutput: Boolean = false,
    ): DecodeResult {
        require(offset >= 0 && length >= 0 && offset <= input.size && length <= input.size - offset) {
            "invalid PackBits slice: offset $offset, length $length, size ${input.size}"
        }
        require(expectedSize >= -1) { "PackBits expected size must be -1 or more, not $expectedSize" }
        if (expectedSize >= 0) limits.checkOutputSize(expectedSize)
        if (expectedSize > Int.MAX_VALUE - 8L) throw DecompressionBombException("packbits: expected size $expectedSize exceeds the ByteArray maximum")
        val out = LzOutput(limits, length)
        if (expectedSize >= 0) out.sizeHint = expectedSize.toInt()
        val source = SourceBuffer(input, offset, length)
        val error = decode(source, out, options.variant, if (expectedSize >= 0) expectedSize.toInt() else -1)
        if (error != null && !keepPartialOutput) throw error
        return DecodeResult(out.take(), source.position - offset, error)
    }

    /**
     * Decode the stream read from [input] to [sink] as [variant] says, to the input's end or a
     * PDF end byte, and return the byte count. Memory is a 1 MiB buffer.
     */
    internal fun decode(input: SourceBuffer, sink: ByteSink, variant: PackBitsVariant, limits: ArchiveLimits): Long {
        val out = LzOutput(limits, 0, sink = sink)
        val start = input.streamPosition
        out.compressedProgress = { input.streamPosition - start }
        decode(input, out, variant, -1)?.let { throw it }
        out.flush()
        return out.produced
    }

    /** Decode to the end of the data, or to [expected] bytes when that is not -1; what is wrong with the data, or null. */
    private fun decode(input: SourceBuffer, out: LzOutput, variant: PackBitsVariant, expected: Int): ArchiveFormatException? {
        var left = if (expected >= 0) expected else Int.MAX_VALUE
        while (left > 0 && input.ensure(1)) {
            val at = input.streamPosition
            val n = input.buffer[input.position].toInt()
            val take: Int
            if (n >= 0) {
                val run = n + 1
                if (!input.ensure(1 + run)) return ArchiveFormatException("packbits: a literal run of $run bytes passes the end of the data", at)
                take = minOf(run, left)
                out.put(input.buffer, input.position + 1, take)
                input.position += 1 + run
            } else if (n == -128) {
                input.position++
                if (variant == PackBitsVariant.PDF_RUN_LENGTH) break
                continue
            } else {
                if (!input.ensure(2)) return ArchiveFormatException("packbits: a repeat has no byte to repeat", at)
                take = minOf(1 - n, left)
                out.fill(input.buffer[input.position + 1].toInt(), take)
                input.position += 2
            }
            if (expected >= 0) left -= take
        }
        if (expected >= 0 && left > 0) {
            return ArchiveFormatException("packbits: data ended after ${expected - left} of $expected bytes", input.streamPosition)
        }
        return null
    }

    /**
     * Streaming [encode]: input is encoded 64 KiB at a time, so a run may break at a piece's edge,
     * which decodes the same; [PackBitsVariant.PDF_RUN_LENGTH]'s end byte follows at [finish].
     */
    internal class Session(private val variant: PackBitsVariant, private val sink: io.github.yuroyami.archivekodec.codec.ByteSink) :
        io.github.yuroyami.archivekodec.codec.EncoderSession {
        private val piece = ByteArray(64 * 1024)
        private var size = 0
        private var finished = false

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            while (at < end) {
                val n = minOf(end - at, piece.size - size)
                bytes.copyInto(piece, size, at, at + n)
                size += n
                at += n
                if (size == piece.size) emit()
            }
        }

        /** Writes the input so far. */
        override fun flush() {
            check(!finished) { "the session is finished" }
            emit()
        }

        override fun finish() {
            if (finished) return
            finished = true
            emit()
            if (variant == PackBitsVariant.PDF_RUN_LENGTH) sink.write(byteArrayOf(-128), 0, 1)
        }

        private fun emit() {
            if (size == 0) return
            val out = encode(piece.copyOf(size))
            sink.write(out, 0, out.size)
            size = 0
        }
    }

    /**
     * Encode [data]: a run of three or more equal bytes becomes a repeat, everything else literal
     * runs, each at most 128 bytes long. [PackBitsVariant.PDF_RUN_LENGTH] appends the length byte 128.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun encode(data: ByteArray, options: PackBitsOptions = PackBitsOptions.DEFAULT): ByteArray {
        val out = ByteArrayBuilder(data.size + data.size / 128 + 2)
        var i = 0
        val n = data.size
        while (i < n) {
            var run = 1
            while (i + run < n && run < 128 && data[i + run] == data[i]) run++
            if (run >= 3) {
                out.append((1 - run).toByte())
                out.append(data[i])
                i += run
                continue
            }
            // A literal run ends before the next run of three equal bytes, or at 128 bytes.
            val start = i
            i += run
            while (i < n && i - start < 128) {
                if (i + 2 < n && data[i] == data[i + 1] && data[i] == data[i + 2]) break
                i++
            }
            if (i - start > 128) i = start + 128
            out.append((i - start - 1).toByte())
            out.append(data, start, i - start)
        }
        if (options.variant == PackBitsVariant.PDF_RUN_LENGTH) out.append((-128).toByte())
        return out.toByteArray()
    }
}
