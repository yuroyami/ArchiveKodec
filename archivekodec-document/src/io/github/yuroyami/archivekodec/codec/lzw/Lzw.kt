package io.github.yuroyami.archivekodec.codec.lzw

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.DecodeResult
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * LZW (Lempel-Ziv-Welch) with 9- to 12-bit codes, in the forms that PDF, TIFF and GIF use.
 * [LzwOptions] picks the form: the bit order, the literal size and early change.
 *
 * ```kotlin
 * val bytes = Lzw.decode(stream)                                      // PDF LZWDecode, TIFF LZW
 * val indices = Lzw.decode(data, LzwOptions.gif(minimumCodeSize)).output
 * val packed = Lzw.encode(indices, LzwOptions.gif(minimumCodeSize))
 * ```
 *
 * The decoder accepts data with or without a leading clear code and with or without the end code.
 * A table that fills up stays at 12 bits until the next clear code, as GIF allows. The encoder
 * starts with a clear code, clears again when the table is full, and ends with the end code.
 * Both hold no state between calls, so threads can share them.
 */
public object Lzw {

    private const val MAX_BITS = 12
    private const val TABLE = 1 shl MAX_BITS

    /**
     * Decode [input] with [LzwOptions.DEFAULT], the LZW of PDF and TIFF.
     *
     * @throws ArchiveFormatException for a code past the table or a first code that is not a literal.
     * @throws DecompressionBombException if the output or the ratio exceeds the default limits.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun decode(input: ByteArray): ByteArray = decode(input, 0, input.size, LzwOptions.DEFAULT).output

    /**
     * Decode the whole of [input] under [options]. See the overload with a range.
     *
     * @throws ArchiveFormatException for damaged input, unless [LzwOptions.keepPartialOutput] is set.
     * @throws DecompressionBombException if the output or the ratio exceeds [LzwOptions.limits].
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun decode(input: ByteArray, options: LzwOptions): DecodeResult = decode(input, 0, input.size, options)

    /**
     * Decode the LZW data that starts at [offset] and lies within the next [length] bytes of
     * [input], under [options].
     *
     * Without [LzwOptions.expectedSize], the data ends at its end code or where the input ends,
     * since many PDF writers leave the end code out. With it, the decode stops once it has that
     * many bytes, and fewer bytes is damage. With [LzwOptions.keepPartialOutput], damage gives the
     * bytes decoded before it, and [DecodeResult.error] holds the failure. A limit always throws.
     *
     * @throws IllegalArgumentException if [offset] and [length] do not lie inside [input].
     * @throws ArchiveFormatException for damaged input, unless [LzwOptions.keepPartialOutput] is set.
     * @throws DecompressionBombException if the output or the ratio exceeds [LzwOptions.limits].
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    public fun decode(input: ByteArray, offset: Int, length: Int, options: LzwOptions): DecodeResult {
        require(offset >= 0 && length >= 0 && offset <= input.size && length <= input.size - offset) {
            "invalid LZW slice: offset $offset, length $length, size ${input.size}"
        }
        val limits = options.limits
        val expected = options.expectedSize
        if (expected >= 0) limits.checkOutputSize(expected)
        if (expected > Int.MAX_VALUE - 8L) throw DecompressionBombException("lzw: expected size $expected exceeds the ByteArray maximum")

        val literals = 1 shl options.literalBits
        val clear = literals
        val endCode = literals + 1
        val firstFree = literals + 2
        val minWidth = options.literalBits + 1
        val early = if (options.earlyChange) 1 else 0
        val lsb = options.bitOrder == LzwBitOrder.LSB_FIRST

        val prefix = IntArray(TABLE)
        val suffix = ByteArray(TABLE)
        val first = ByteArray(TABLE)
        val size = IntArray(TABLE)
        for (i in 0 until literals) {
            suffix[i] = i.toByte()
            first[i] = i.toByte()
            size[i] = 1
        }

        val out = Output(expected, length, limits)
        var width = minWidth
        var next = firstFree
        var previous = -1
        var pos = offset
        val end = offset + length
        var bits = 0
        var count = 0
        var error: ArchiveFormatException? = null

        decode@ while (expected < 0 || out.size < expected) {
            // Read one code.
            while (count < width) {
                if (pos == end) {
                    if (expected >= 0) {
                        error = ArchiveFormatException("lzw: data ended after ${out.size} of $expected bytes", pos.toLong())
                    }
                    break@decode
                }
                val b = input[pos++].toInt() and 0xFF
                if (lsb) bits = bits or (b shl count) else bits = (bits shl 8) or b
                count += 8
            }
            val code: Int
            if (lsb) {
                code = bits and ((1 shl width) - 1)
                bits = bits ushr width
            } else {
                code = (bits ushr (count - width)) and ((1 shl width) - 1)
                bits = bits and ((1 shl (count - width)) - 1)
            }
            count -= width

            if (code == clear) {
                width = minWidth
                next = firstFree
                previous = -1
                continue
            }
            if (code == endCode) {
                if (expected >= 0 && out.size < expected) {
                    error = ArchiveFormatException("lzw: end code after ${out.size} of $expected bytes", (pos - count / 8).toLong())
                }
                break
            }
            if (previous < 0) {
                if (code >= literals) {
                    error = ArchiveFormatException("lzw: first code $code after a clear is not a literal", (pos - count / 8).toLong())
                    break
                }
                out.append(code.toByte())
                previous = code
                continue
            }
            val added: Byte
            if (code < next) {
                out.appendChain(code, prefix, suffix, size)
                added = first[code]
            } else if (code == next && next < TABLE) {
                // The code being defined right now: the previous string and its own first byte.
                out.appendChain(previous, prefix, suffix, size)
                out.append(first[previous])
                added = first[previous]
            } else {
                error = ArchiveFormatException("lzw: code $code is past the table ($next)", (pos - count / 8).toLong())
                break
            }
            if (next < TABLE) {
                prefix[next] = previous
                suffix[next] = added
                first[next] = first[previous]
                size[next] = size[previous] + 1
                next++
                if (next + early == (1 shl width) && width < MAX_BITS) width++
            }
            previous = code
        }

        val consumed = pos - offset - count / 8
        if (error != null && !options.keepPartialOutput) throw error
        return DecodeResult(out.toByteArray(), consumed, error)
    }

    /**
     * Decode the stream read from [input] under [options]' code layout to [sink], to its end code
     * or the input's end, and return the byte count. Memory is the code table and a 64 KiB buffer.
     */
    internal fun decode(
        input: io.github.yuroyami.archivekodec.codec.SourceBuffer, sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        options: LzwOptions, limits: ArchiveLimits,
    ): Long {
        val literals = 1 shl options.literalBits
        val clear = literals
        val endCode = literals + 1
        val firstFree = literals + 2
        val minWidth = options.literalBits + 1
        val early = if (options.earlyChange) 1 else 0
        val lsb = options.bitOrder == LzwBitOrder.LSB_FIRST
        val prefix = IntArray(TABLE)
        val suffix = ByteArray(TABLE)
        val first = ByteArray(TABLE)
        val size = IntArray(TABLE)
        for (i in 0 until literals) {
            suffix[i] = i.toByte()
            first[i] = i.toByte()
            size[i] = 1
        }
        val start = input.streamPosition
        val out = io.github.yuroyami.archivekodec.codec.lzw.SinkOutput(sink, limits, { input.streamPosition - start })
        fun chain(code: Int) {
            val n = size[code]
            out.reserve(n)
            var at = out.size + n - 1
            var c = code
            while (at >= out.size) {
                out.bytes[at--] = suffix[c]
                c = prefix[c]
            }
            out.size += n
        }
        var width = minWidth
        var next = firstFree
        var previous = -1
        var bits = 0
        var count = 0
        fun fail(message: String): Nothing = throw ArchiveFormatException("lzw: $message", input.streamPosition - count / 8)
        decode@ while (true) {
            while (count < width) {
                val b = input.read()
                if (b < 0) break@decode
                if (lsb) bits = bits or (b shl count) else bits = (bits shl 8) or b
                count += 8
            }
            val code: Int
            if (lsb) {
                code = bits and ((1 shl width) - 1)
                bits = bits ushr width
            } else {
                code = (bits ushr (count - width)) and ((1 shl width) - 1)
                bits = bits and ((1 shl (count - width)) - 1)
            }
            count -= width
            if (code == clear) {
                width = minWidth
                next = firstFree
                previous = -1
                continue
            }
            if (code == endCode) break
            if (previous < 0) {
                if (code >= literals) fail("first code $code after a clear is not a literal")
                out.put(code.toByte())
                previous = code
                continue
            }
            val added: Byte
            if (code < next) {
                chain(code)
                added = first[code]
            } else if (code == next && next < TABLE) {
                chain(previous)
                out.put(first[previous])
                added = first[previous]
            } else {
                fail("code $code is past the table ($next)")
            }
            if (next < TABLE) {
                prefix[next] = previous
                suffix[next] = added
                first[next] = first[previous]
                size[next] = size[previous] + 1
                next++
                if (next + early == (1 shl width) && width < MAX_BITS) width++
            }
            previous = code
        }
        return out.finish()
    }

    /**
     * Encode [data] under [options]: a clear code first, a clear code whenever the table is full,
     * and the end code last. With [LzwOptions.earlyChange], the table clears at 4094 codes, as
     * libtiff does; without it, at 4096 codes.
     *
     * @throws IllegalArgumentException if a byte of [data] is not below `2^literalBits`.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun encode(data: ByteArray, options: LzwOptions = LzwOptions.DEFAULT): ByteArray {
        val encoder = Encoder(options, data.size / 2 + 16)
        encoder.feed(data, 0, data.size)
        encoder.finish()
        return encoder.out.finish()
    }

    /**
     * The encoder's state between pieces of input, so a session's output equals [encode]'s
     * however the input is split. Codes accumulate in [out]; a session drains it as it grows.
     */
    internal class Encoder(options: LzwOptions, capacity: Int = 1024) {
        private val literals = 1 shl options.literalBits
        private val clear = literals
        private val endCode = literals + 1
        private val firstFree = literals + 2
        private val minWidth = options.literalBits + 1
        private val early = if (options.earlyChange) 1 else 0
        private val full = if (options.earlyChange) TABLE - 2 else TABLE
        val out = BitWriter(options.bitOrder == LzwBitOrder.LSB_FIRST, capacity)
        private val table = CodeTable()
        private var width = minWidth
        private var next = firstFree
        private var current = -1
        private var written = 0
        private var fed = 0L

        init {
            out.write(clear, width)
        }

        fun feed(data: ByteArray, offset: Int, length: Int) {
            if (literals < 256) {
                for (i in offset until offset + length) {
                    require((data[i].toInt() and 0xFF) < literals) {
                        "LZW byte ${data[i].toInt() and 0xFF} at ${fed + i - offset} is not below 2^${minWidth - 1}"
                    }
                }
            }
            var i = offset
            val end = offset + length
            if (current < 0 && i < end) current = data[i++].toInt() and 0xFF
            while (i < end) {
                val k = data[i++].toInt() and 0xFF
                val found = table.get(current, k)
                if (found >= 0) {
                    current = found
                    continue
                }
                out.write(current, width)
                written++
                if (next < full) {
                    table.put(current, k, next++)
                    // The decoder defines each code one code later than the encoder, so the encoder
                    // widens one code later too: at `next > 2^width - early`, not at equality.
                    if (next > (1 shl width) - early && width < MAX_BITS) width++
                } else {
                    out.write(clear, width)
                    table.clear()
                    width = minWidth
                    next = firstFree
                    written = 0
                }
                current = k
            }
            fed += length
        }

        /** Write the last code and the end code; [out] then holds everything but its last partial byte, which [BitWriter.finish] adds. */
        fun finish() {
            if (current >= 0) {
                out.write(current, width)
                // Reading that last code, the decoder defines one more code and may widen before the end
                // code, so the encoder widens with it.
                if (written > 0 && next < TABLE && next + early == (1 shl width) && width < MAX_BITS) width++
            }
            out.write(endCode, width)
        }
    }

    /** Streaming [encode]: the same bytes, written to [sink] about every 64 KiB. */
    internal class Session(options: LzwOptions, private val sink: io.github.yuroyami.archivekodec.codec.ByteSink) : io.github.yuroyami.archivekodec.codec.EncoderSession {
        private val encoder = Encoder(options, DRAIN + 64)
        private var finished = false

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            while (at < end) {
                val n = minOf(end - at, DRAIN)
                encoder.feed(bytes, at, n)
                at += n
                if (encoder.out.size >= DRAIN) encoder.out.drainTo(sink)
            }
        }

        /** Writes the whole bytes coded so far; the codes for the current string wait for more input or [finish]. */
        override fun flush() {
            check(!finished) { "the session is finished" }
            encoder.out.drainTo(sink)
        }

        override fun finish() {
            if (finished) return
            finished = true
            encoder.finish()
            val tail = encoder.out.finish()
            sink.write(tail, 0, tail.size)
        }

        private companion object {
            const val DRAIN = 64 * 1024
        }
    }

    /** The decoder's output: a fixed array when the size is known, else a growing one under the limits. */
    private class Output(expected: Long, private val inputLength: Int, private val limits: ArchiveLimits) {
        private val cap: Int = if (expected >= 0) expected.toInt() else Int.MAX_VALUE
        // The expected size is only a claim: grow toward it under the limits instead of reserving it.
        private var buf = ByteArray(minOf(maxOf(inputLength * 3, 256), 1 shl 20, cap))
        var size = 0
            private set

        fun append(b: Byte) {
            if (size >= cap) return
            ensure(1)
            buf[size++] = b
        }

        /** Write [code]'s string, last byte first, clipped to the expected size. */
        fun appendChain(code: Int, prefix: IntArray, suffix: ByteArray, lengths: IntArray) {
            val n = lengths[code]
            ensure(n)
            val stop = size + n
            var at = stop - 1
            var c = code
            while (at >= size) {
                if (at < cap) buf[at] = suffix[c]
                c = prefix[c]
                at--
            }
            size = minOf(stop, cap)
        }

        private fun ensure(extra: Int) {
            val needed = minOf(size.toLong() + extra, cap.toLong())
            if (needed <= buf.size) return
            limits.checkOutputSize(needed)
            limits.checkRatio(inputLength.toLong(), needed)
            if (needed > Int.MAX_VALUE - 8L) throw DecompressionBombException("lzw: output exceeds the ByteArray maximum")
            var grown = buf.size.toLong() * 2
            if (grown < needed) grown = needed
            buf = buf.copyOf(minOf(grown, Int.MAX_VALUE - 8L, cap.toLong()).toInt())
        }

        fun toByteArray(): ByteArray {
            limits.checkOutputSize(size.toLong())
            limits.checkRatio(inputLength.toLong(), size.toLong())
            return if (size == buf.size) buf else buf.copyOf(size)
        }
    }

    /** Open-addressing map from (prefix code, next byte) to code, small enough to clear per table. */
    internal class CodeTable {
        private val keys = IntArray(SLOTS) { -1 }
        private val values = IntArray(SLOTS)

        fun get(prefix: Int, byte: Int): Int {
            val key = (prefix shl 8) or byte
            var slot = hash(key)
            while (true) {
                val k = keys[slot]
                if (k == -1) return -1
                if (k == key) return values[slot]
                slot = (slot + 1) and (SLOTS - 1)
            }
        }

        fun put(prefix: Int, byte: Int, code: Int) {
            val key = (prefix shl 8) or byte
            var slot = hash(key)
            while (keys[slot] != -1) slot = (slot + 1) and (SLOTS - 1)
            keys[slot] = key
            values[slot] = code
        }

        fun clear() = keys.fill(-1)

        private fun hash(key: Int): Int = (key * -0x61c88647 ushr 19) and (SLOTS - 1)

        private companion object {
            const val SLOTS = 1 shl 13
        }
    }

    /** Packs codes into bytes in either bit order. */
    internal class BitWriter(private val lsb: Boolean, capacity: Int) {
        private val out = ByteArrayBuilder(capacity)

        /** Whole bytes waiting. */
        val size: Int get() = out.size

        /** Write the whole bytes so far to [sink] and forget them; the partial byte stays. */
        fun drainTo(sink: io.github.yuroyami.archivekodec.codec.ByteSink) {
            if (out.size == 0) return
            val bytes = out.takeByteArray()
            sink.write(bytes, 0, bytes.size)
        }
        private var acc = 0
        private var count = 0

        fun write(code: Int, width: Int) {
            if (lsb) {
                acc = acc or (code shl count)
                count += width
                while (count >= 8) {
                    out.append(acc.toByte())
                    acc = acc ushr 8
                    count -= 8
                }
            } else {
                acc = (acc shl width) or code
                count += width
                while (count >= 8) {
                    out.append((acc ushr (count - 8)).toByte())
                    count -= 8
                }
                acc = acc and ((1 shl count) - 1)
            }
        }

        fun finish(): ByteArray {
            if (count > 0) out.append((if (lsb) acc else acc shl (8 - count)).toByte())
            return out.toByteArray()
        }
    }
}
