package io.github.yuroyami.archivekodec.codec.packbits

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
 * val row = PackBits.decode(strip, PackBitsOptions { expectedSize = rowBytes.toLong() }).output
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
    public fun decode(input: ByteArray): ByteArray = decode(input, 0, input.size, PackBitsOptions.DEFAULT).output

    /**
     * Decode the whole of [input] under [options]. See the overload with a range.
     *
     * @throws ArchiveFormatException for damaged input, unless [PackBitsOptions.keepPartialOutput] is set.
     * @throws DecompressionBombException if the output or the ratio exceeds [PackBitsOptions.limits].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun decode(input: ByteArray, options: PackBitsOptions): DecodeResult = decode(input, 0, input.size, options)

    /**
     * Decode the data that starts at [offset] and lies within the next [length] bytes of [input].
     *
     * Without [PackBitsOptions.expectedSize], the data ends where the input ends, or at the length
     * byte 128 of [PackBitsVariant.PDF_RUN_LENGTH]. With it, the decode stops once it has that many
     * bytes, and fewer bytes is damage. With [PackBitsOptions.keepPartialOutput], damage gives the
     * bytes decoded before it, and [DecodeResult.error] holds the failure. A limit always throws.
     *
     * @throws IllegalArgumentException if [offset] and [length] do not lie inside [input].
     * @throws ArchiveFormatException for damaged input, unless [PackBitsOptions.keepPartialOutput] is set.
     * @throws DecompressionBombException if the output or the ratio exceeds [PackBitsOptions.limits].
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    public fun decode(input: ByteArray, offset: Int, length: Int, options: PackBitsOptions): DecodeResult {
        require(offset >= 0 && length >= 0 && offset <= input.size && length <= input.size - offset) {
            "invalid PackBits slice: offset $offset, length $length, size ${input.size}"
        }
        val limits = options.limits
        val expected = options.expectedSize
        if (expected >= 0) limits.checkOutputSize(expected)
        if (expected > Int.MAX_VALUE - 8L) throw DecompressionBombException("packbits: expected size $expected exceeds the ByteArray maximum")
        val endsAt128 = options.variant == PackBitsVariant.PDF_RUN_LENGTH

        val cap = if (expected >= 0) expected.toInt() else Int.MAX_VALUE
        // The expected size is only a claim: grow toward it under the limits instead of reserving it.
        var out = ByteArray(minOf(maxOf(length * 2, 64), 1 shl 20, cap))
        var size = 0
        var i = offset
        val end = offset + length
        var error: ArchiveFormatException? = null

        fun ensure(extra: Int) {
            val needed = minOf(size.toLong() + extra, cap.toLong())
            if (needed <= out.size) return
            limits.checkOutputSize(needed)
            limits.checkRatio(length.toLong(), needed)
            if (needed > Int.MAX_VALUE - 8L) throw DecompressionBombException("packbits: output exceeds the ByteArray maximum")
            out = out.copyOf(minOf(maxOf(out.size.toLong() * 2, needed), Int.MAX_VALUE - 8L, cap.toLong()).toInt())
        }

        while (size < cap && i < end) {
            val n = input[i].toInt()
            when {
                n >= 0 -> {
                    val run = n + 1
                    if (run > end - i - 1) {
                        error = ArchiveFormatException("packbits: a literal run of $run bytes passes the end of the data", i.toLong())
                        break
                    }
                    val take = minOf(run, cap - size)
                    ensure(take)
                    input.copyInto(out, size, i + 1, i + 1 + take)
                    size += take
                    i += 1 + run
                }
                n == -128 -> {
                    i++
                    if (endsAt128) break
                }
                else -> {
                    if (i + 1 >= end) {
                        error = ArchiveFormatException("packbits: a repeat has no byte to repeat", i.toLong())
                        break
                    }
                    val take = minOf(1 - n, cap - size)
                    ensure(take)
                    out.fill(input[i + 1], size, size + take)
                    size += take
                    i += 2
                }
            }
        }
        if (error == null && expected >= 0 && size < expected) {
            error = ArchiveFormatException("packbits: data ended after $size of $expected bytes", i.toLong())
        }
        if (error != null && !options.keepPartialOutput) throw error
        limits.checkOutputSize(size.toLong())
        limits.checkRatio(length.toLong(), size.toLong())
        return DecodeResult(if (size == out.size) out else out.copyOf(size), i - offset, error)
    }

    /**
     * Decode the stream read from [input] to [sink] as [variant] says, to the input's end or a
     * PDF end byte, and return the byte count. Memory is a 64 KiB buffer.
     */
    internal fun decode(
        input: io.github.yuroyami.archivekodec.codec.SourceBuffer, sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        variant: PackBitsVariant, limits: ArchiveLimits,
    ): Long {
        val start = input.streamPosition
        val out = io.github.yuroyami.archivekodec.codec.lzw.SinkOutput(sink, limits, { input.streamPosition - start })
        val literal = ByteArray(128)
        while (true) {
            val at = input.streamPosition
            val n = input.read()
            if (n < 0) break
            when {
                n < 128 -> {
                    val run = n + 1
                    var got = 0
                    while (got < run) {
                        if (!input.ensure(1)) throw ArchiveFormatException("packbits: a literal run of $run bytes passes the end of the data", at)
                        val take = minOf(run - got, input.end - input.position)
                        input.buffer.copyInto(literal, got, input.position, input.position + take)
                        input.position += take
                        got += take
                    }
                    out.put(literal, 0, run)
                }
                n == 128 -> if (variant == PackBitsVariant.PDF_RUN_LENGTH) break
                else -> {
                    val b = input.read()
                    if (b < 0) throw ArchiveFormatException("packbits: a repeat has no byte to repeat", at)
                    out.fill(b.toByte(), 257 - n)
                }
            }
        }
        return out.finish()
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
