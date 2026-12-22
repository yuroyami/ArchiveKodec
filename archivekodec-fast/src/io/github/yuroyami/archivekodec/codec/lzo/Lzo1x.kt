package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.LzOutput
import io.github.yuroyami.archivekodec.util.commonLength

internal const val M2_MAX_OFFSET: Int = 0x0800
internal const val M3_MAX_OFFSET: Int = 0x4000
internal const val M4_MAX_OFFSET: Int = 0xBFFF

/** One LZO1X block in memory, as SquashFS and lzop store it. [Lzo1xLevels] has the streams. */
internal object Lzo1x {
    /** Decode `input[from, to)` into at most [limit] bytes. */
    fun decode(input: ByteArray, from: Int, to: Int, limit: Int): ByteArray {
        val block = if (from == 0 && to == input.size) input else input.copyOfRange(from, to)
        val out = LzOutput(ArchiveLimits.UNBOUNDED, 0)
        out.sizeHint = limit
        Lzo1xDecoder(SourceBuffer(block), out, limit.toLong()).run()
        return out.take()
    }

    /**
     * Encode [data] as one LZO1X stream that [decode] and liblzo read: greedy matches from a
     * hash of three bytes, written as M2 (up to 8 bytes within 2 KiB), M3 (within 16 KiB) or M4
     * (within 48 KiB) instructions, never the short M1 forms, and the end marker. The hash table
     * has 2^[hashBits] entries: 14 for LZO1X-1, 15 for LZO1X-1(15).
     */
    fun encode(data: ByteArray, hashBits: Int = 14): ByteArray {
        val writer = Lzo1xWriter(data, shortForm = false)
        val head = IntArray(1 shl hashBits) { -1 }
        val shift = 32 - hashBits
        var i = 0
        val last = data.size - 3
        while (i <= last) {
            val h = hash3(data, i) ushr shift
            val candidate = head[h]
            head[h] = i
            val distance = i - candidate
            if (candidate >= 0 && distance <= M4_MAX_OFFSET && data[candidate] == data[i] && data[candidate + 1] == data[i + 1] && data[candidate + 2] == data[i + 2]) {
                val length = commonLength(data, candidate, i, data.size - i)
                writer.match(i, length, distance)
                i += length
            } else {
                i++
            }
        }
        return writer.finish()
    }

    /** The hash of the three bytes at [i], whose high bits are the best mixed. */
    fun hash3(data: ByteArray, i: Int): Int {
        val v = (data[i].toInt() and 0xFF) or ((data[i + 1].toInt() and 0xFF) shl 8) or ((data[i + 2].toInt() and 0xFF) shl 16)
        return v * -0x61c88647
    }
}

/**
 * LZO1X decoder, for every LZO1X compression level (they share one format). Each instruction
 * byte is a literal run or a match of one of four kinds (M1 to M4) whose low two bits carry up
 * to three literals that follow it; runs of zero bytes extend long lengths, and the M4 match
 * with offset zero ends the stream. More than [most] bytes of output fail.
 */
internal class Lzo1xDecoder(private val input: SourceBuffer, private val out: LzOutput, private val most: Long = Long.MAX_VALUE) {
    private fun fail(message: String): Nothing = throw ArchiveFormatException("LZO1X: $message", input.streamPosition)

    private fun byte(): Int {
        if (input.position == input.end && !input.ensure(1)) fail("compressed data ends early")
        return input.buffer[input.position++].toInt() and 0xFF
    }

    private fun literals(count: Int) {
        if (count > most - out.produced) fail("literal run passes the end of the output")
        var left = count
        while (left > 0) {
            if (!input.ensure(1)) fail("literal run passes the end of the data")
            val n = minOf(left, input.available)
            out.put(input.buffer, input.position, n)
            input.position += n
            left -= n
        }
    }

    private fun copy(distance: Int, length: Int) {
        if (distance <= 0 || distance > out.produced) fail("match distance $distance reaches before the output")
        if (length > most - out.produced) fail("match passes the end of the output")
        out.copy(distance - 1, length)
    }

    /** A length continued in zero bytes, each worth 255, then a final nonzero byte. */
    private fun extended(base: Int): Int {
        var zeros = 0
        var b = byte()
        while (b == 0) {
            if (++zeros > MAX_ZERO_BYTES) fail("length is too long")
            b = byte()
        }
        return base + zeros * 255 + b
    }

    /** Decode up to the end marker, which must end the input. */
    fun run() {
        // Literals copied after the last instruction: 0, 1 to 3, or 4 for a longer run.
        var state = 0
        var t = byte()
        if (t > 17) {
            val run = t - 17
            literals(run)
            state = if (run < 4) run else 4
            t = byte()
        }
        while (true) {
            val next: Int
            if (t < 16) {
                if (state == 0) {
                    literals((if (t == 0) extended(15) else t) + 3)
                    state = 4
                    t = byte()
                    continue
                }
                next = t and 3
                val distance = 1 + (t ushr 2) + (byte() shl 2)
                // Three bytes within 3 KiB right after a long literal run, else two within 1 KiB.
                if (state == 4) copy(distance + M2_MAX_OFFSET, 3) else copy(distance, 2)
            } else if (t >= 64) {
                next = t and 3
                copy(1 + ((t ushr 2) and 7) + (byte() shl 3), (t ushr 5) + 1)
            } else {
                val near = t >= 32
                val lengthMask = if (near) 31 else 7
                val length = (if (t and lengthMask == 0) extended(lengthMask) else t and lengthMask) + 2
                val low = byte()
                val word = low or (byte() shl 8)
                next = word and 3
                if (near) {
                    copy(1 + (word ushr 2), length)
                } else {
                    val distance = ((t and 8) shl 11) + (word ushr 2)
                    if (distance == 0) {
                        if (length != 3) fail("end marker has length $length")
                        if (!input.atEnd()) fail("bytes follow the end marker")
                        return
                    }
                    copy(distance + M3_MAX_OFFSET, length)
                }
            }
            if (next != 0) literals(next)
            state = next
            t = byte()
        }
    }

    private companion object {
        /** Zero bytes allowed in one length, so a hostile stream cannot spin on them. */
        const val MAX_ZERO_BYTES = 1 shl 20
    }
}

/**
 * Writes the matches in [data] that a search gives in order, and the literals between them, as
 * one LZO1X stream. With [shortForm], a match of three bytes from 2049 to 3072 bytes back takes the
 * two-byte M1 form after a run of four literals or more.
 */
internal class Lzo1xWriter(private val data: ByteArray, private val shortForm: Boolean) {
    private val out = ByteArrayBuilder(maxOf(64, data.size / 2 + 16))

    // A match waits until the literal count after it is known: its last bits carry 0 to 3.
    private var pendingLength = 0
    private var pendingDistance = 0
    private var pendingRun = 0
    private var first = true

    /** Where the literals since the last match start. */
    var literalStart = 0
        private set

    /** Add the match of [length] bytes at [position], which lies past the first byte. */
    fun match(position: Int, length: Int, distance: Int) {
        val run = position - literalStart
        flushPending(run)
        writeLiterals(position)
        first = false
        pendingLength = length
        pendingDistance = distance
        pendingRun = run
        literalStart = position + length
    }

    /** Write the literals left and the end marker, an M4 match of length 3 at distance 0. */
    fun finish(): ByteArray {
        flushPending(data.size - literalStart)
        writeLiterals(data.size)
        out.append(0x11); out.append(0); out.append(0)
        return out.takeByteArray()
    }

    private fun extendedLength(rest: Int) {
        var remaining = rest
        while (remaining > 255) { out.append(0); remaining -= 255 }
        out.append(remaining.toByte())
    }

    private fun writeLiterals(end: Int) {
        val run = end - literalStart
        if (run == 0) return
        if (first && run <= 238) {
            out.append((17 + run).toByte())
        } else if (run <= 3 && !first) {
            // Already counted in the previous match's last bits.
        } else if (run <= 18) {
            out.append((run - 3).toByte())
        } else {
            out.append(0)
            extendedLength(run - 18)
        }
        out.append(data, literalStart, run)
    }

    private fun flushPending(literalsAfter: Int) {
        if (pendingLength == 0) return
        val next = if (literalsAfter in 1..3) literalsAfter else 0
        val length = pendingLength
        val distance = pendingDistance
        pendingLength = 0
        when {
            shortForm && length == 3 && pendingRun >= 4 && distance in M2_MAX_OFFSET + 1..M2_MAX_OFFSET + 1024 -> {
                val d = distance - 1 - M2_MAX_OFFSET
                out.append((((d and 3) shl 2) or next).toByte())
                out.append((d ushr 2).toByte())
            }
            length <= 8 && distance <= M2_MAX_OFFSET -> {
                val d = distance - 1
                out.append((((length - 1) shl 5) or ((d and 7) shl 2) or next).toByte())
                out.append((d ushr 3).toByte())
            }
            distance <= M3_MAX_OFFSET -> long(32, 31, length, distance - 1, next)
            else -> {
                val d = distance - M3_MAX_OFFSET
                long(16 or ((d ushr 11) and 8), 7, length, d and 0x3FFF, next)
            }
        }
    }

    private fun long(instruction: Int, lengthMask: Int, length: Int, offset: Int, next: Int) {
        if (length - 2 <= lengthMask) {
            out.append((instruction or (length - 2)).toByte())
        } else {
            out.append(instruction.toByte())
            extendedLength(length - 2 - lengthMask)
        }
        out.append16((offset shl 2) or next)
    }
}
