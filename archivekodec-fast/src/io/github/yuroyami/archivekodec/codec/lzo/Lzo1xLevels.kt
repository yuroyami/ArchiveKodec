package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.LzOutput

/**
 * LZO1X at lzop's levels, and the decoder of a raw LZO1X stream whose size is not known.
 *
 * Levels 1 to 6 are LZO1X-1, as lzop's `-1` to `-6`: greedy matches from one hash table of the last
 * position of each three-byte hash, 2^15 entries at level 1 (lzop's LZO1X-1(15)) and 2^14 above.
 * Levels 7 to 9 are an LZO1X-999 style search, as lzop's `-7` to `-9`: hash chains searched 64,
 * 512 and 4096 deep, each match weighed by the bytes its instruction costs against the literals it
 * replaces, a lazy look one byte ahead, and the short M1 form for a three-byte
 * match from 2049 to 3072 bytes back after a literal run. Written from the format; LZO and lzop
 * (GPL) were read only as a description of the levels.
 */
internal object Lzo1xLevels {
    const val DEFAULT_LEVEL = 3
    private const val M2_MAX_OFFSET = 0x0800
    private const val M3_MAX_OFFSET = 0x4000
    private const val M4_MAX_OFFSET = 0xBFFF

    fun compress(data: ByteArray, level: Int): ByteArray = when {
        level <= 6 -> Lzo1x.encode(data, if (level == 1) 15 else 14)
        else -> Search(data, level).run()
    }

    /** Decode a whole stream, up to its end marker, to a growing array within [limits]. */
    fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = LzOutput(limits, data.size)
        decode(SourceBuffer(ByteSource.of(data)), out)
        return out.take()
    }

    /** Decode the stream read from [source] to [sink]; memory is the 48 KiB window. */
    fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = M4_MAX_OFFSET + 1)
        out.compressedProgress = { input.streamPosition }
        decode(input, out)
        out.flush()
        return out.produced
    }

    private fun decode(input: SourceBuffer, out: LzOutput) {
        fun fail(message: String): Nothing = throw ArchiveFormatException("LZO1X: $message", input.streamPosition)
        fun byte(): Int = input.read().also { if (it < 0) fail("compressed data ends early") }
        val run = ByteArray(4096)
        fun literals(count: Int) {
            var left = count
            while (left > 0) {
                val n = minOf(left, run.size)
                input.readFully(run, 0, n, "LZO1X literal run")
                out.put(run, 0, n)
                left -= n
            }
        }
        fun copy(distance: Int, length: Int) {
            if (distance <= 0 || distance > out.produced) fail("match distance $distance reaches before the output")
            out.copy(distance - 1, length)
        }
        fun extended(base: Int): Int {
            var zeros = 0
            var b = byte()
            while (b == 0) {
                if (++zeros > MAX_ZERO_BYTES) fail("length is too long")
                b = byte()
            }
            return base + zeros * 255 + b
        }
        if (input.atEnd()) fail("stream is empty")
        var state = 0
        var t = byte()
        if (t > 17) {
            val first = t - 17
            literals(first)
            state = if (first < 4) first else 4
            t = byte()
        }
        while (true) {
            val next: Int
            if (t < 16) {
                when (state) {
                    0 -> {
                        literals((if (t == 0) extended(15) else t) + 3)
                        state = 4
                        t = byte()
                        continue
                    }
                    4 -> { next = t and 3; copy(1 + M2_MAX_OFFSET + (t ushr 2) + (byte() shl 2), 3) }
                    else -> { next = t and 3; copy(1 + (t ushr 2) + (byte() shl 2), 2) }
                }
            } else if (t >= 64) {
                next = t and 3
                copy(1 + ((t ushr 2) and 7) + (byte() shl 3), (t ushr 5) + 1)
            } else if (t >= 32) {
                val length = (if (t and 31 == 0) extended(31) else t and 31) + 2
                val word = byte() or (byte() shl 8)
                next = word and 3
                copy(1 + (word ushr 2), length)
            } else {
                val length = (if (t and 7 == 0) extended(7) else t and 7) + 2
                val word = byte() or (byte() shl 8)
                next = word and 3
                val distance = ((t and 8) shl 11) + (word ushr 2)
                if (distance == 0) {
                    if (length != 3) fail("end marker has length $length")
                    if (!input.atEnd()) fail("bytes follow the end marker")
                    return
                }
                copy(distance + 0x4000, length)
            }
            literals(next)
            state = next
            t = byte()
        }
    }

    private const val MAX_ZERO_BYTES = 1 shl 20

    /** The LZO1X-999 style search of levels 7 to 9. */
    private class Search(private val data: ByteArray, level: Int) {
        private val depth = when (level) { 7 -> 64; 8 -> 512; else -> 4096 }
        private val nice = when (level) { 7 -> 64; 8 -> 256; else -> 2048 }
        private val head = IntArray(1 shl 15) { -1 }
        private val previous = IntArray(data.size)
        private var inserted = 0
        private val out = ByteArrayBuilder(maxOf(64, data.size / 2 + 16))

        private fun hash(i: Int): Int {
            val v = (data[i].toInt() and 0xFF) or ((data[i + 1].toInt() and 0xFF) shl 8) or ((data[i + 2].toInt() and 0xFF) shl 16)
            return (v * -0x61c88647) ushr 17
        }

        private fun insertUntil(p: Int) {
            while (inserted < p && inserted + 3 <= data.size) {
                val h = hash(inserted)
                previous[inserted] = head[h]
                head[h] = inserted
                inserted++
            }
        }

        /** The bytes a match's instruction takes, with [run] literals before it, or a large number when it cannot be coded. */
        private fun cost(length: Int, distance: Int, run: Int): Int {
            fun extendedBytes(rest: Int): Int = if (rest <= 0) 0 else 1 + (rest - 1) / 255
            return when {
                length == 3 && run >= 4 && distance in M2_MAX_OFFSET + 1..M2_MAX_OFFSET + 1024 -> 2
                length in 3..8 && distance <= M2_MAX_OFFSET -> 2
                length == 3 -> 1000
                distance <= M3_MAX_OFFSET -> 3 + extendedBytes(length - 2 - 31)
                distance <= M4_MAX_OFFSET -> 3 + extendedBytes(length - 2 - 7)
                else -> 1000
            }
        }

        /** The best match of the last [search]: bytes saved, length and distance. */
        private val best = IntArray(3)

        private fun search(p: Int, run: Int): Int {
            best[0] = 0; best[1] = 0; best[2] = 0
            if (p + 3 > data.size || p == 0) return 0
            insertUntil(p)
            var candidate = head[hash(p)]
            var left = depth
            var longest = 2
            val limit = data.size - p
            while (candidate >= 0 && left-- > 0) {
                val distance = p - candidate
                // A look ahead may have inserted positions from here on.
                if (distance <= 0) { candidate = previous[candidate]; continue }
                if (distance > M4_MAX_OFFSET) break
                if (data[candidate + longest.coerceAtMost(limit - 1)] == data[p + longest.coerceAtMost(limit - 1)]) {
                    var l = 0
                    while (l < limit && data[candidate + l] == data[p + l]) l++
                    if (l >= 3) {
                        // Every match is weighed: a shorter, nearer one may cost fewer bytes.
                        val gain = l - cost(l, distance, run)
                        if (gain > best[0]) { best[0] = gain; best[1] = l; best[2] = distance }
                        if (l == 3 && run >= 4 && distance in M2_MAX_OFFSET + 1..M2_MAX_OFFSET + 1024) {
                            val g = 3 - 2
                            if (g > best[0]) { best[0] = g; best[1] = 3; best[2] = distance }
                        }
                        if (l > longest) longest = l
                        if (l >= nice) break
                    }
                }
                candidate = previous[candidate]
            }
            return best[0]
        }

        private var pendingLength = 0
        private var pendingDistance = 0
        private var literalStart = 0
        private var first = true
        // Literals before the pending match, which decide whether its short M1 form is allowed.
        private var pendingRun = 0

        fun run(): ByteArray {
            var p = 0
            while (p < data.size) {
                val run = p - literalStart
                val gain = search(p, run)
                if (gain <= 0) { p++; continue }
                val length = best[1]
                val distance = best[2]
                // A match one byte later must save more bytes to be worth the literal it leaves behind.
                if (p + 1 < data.size && search(p + 1, run + 1) > gain) { p++; continue }
                emitMatch(p, length, distance)
                p += length
                literalStart = p
            }
            flushPending(data.size - literalStart)
            writeLiterals(data.size)
            out.append(0x11); out.append(0); out.append(0)
            return out.takeByteArray()
        }

        private fun emitMatch(p: Int, length: Int, distance: Int) {
            val run = p - literalStart
            flushPending(run)
            writeLiterals(p)
            first = false
            pendingLength = length
            pendingDistance = distance
            pendingRun = run
        }

        private fun extendedLength(rest: Int) {
            var remaining = rest
            while (remaining > 255) { out.append(0); remaining -= 255 }
            out.append(remaining.toByte())
        }

        private fun writeLiterals(end: Int) {
            val run = end - literalStart
            if (run == 0) return
            if (first && run <= 238) out.append((17 + run).toByte())
            else if (run <= 3 && !first) Unit
            else if (run <= 18) out.append((run - 3).toByte())
            else { out.append(0); extendedLength(run - 18) }
            out.append(data, literalStart, run)
        }

        private fun flushPending(literalsAfter: Int) {
            if (pendingLength == 0) return
            val next = if (literalsAfter in 1..3) literalsAfter else 0
            val length = pendingLength
            val distance = pendingDistance
            when {
                length == 3 && pendingRun >= 4 && distance in M2_MAX_OFFSET + 1..M2_MAX_OFFSET + 1024 -> {
                    val d = distance - 1 - M2_MAX_OFFSET
                    out.append((((d and 3) shl 2) or next).toByte())
                    out.append((d ushr 2).toByte())
                }
                length <= 8 && distance <= M2_MAX_OFFSET -> {
                    val d = distance - 1
                    out.append((((length - 1) shl 5) or ((d and 7) shl 2) or next).toByte())
                    out.append((d ushr 3).toByte())
                }
                distance <= M3_MAX_OFFSET -> {
                    if (length - 2 <= 31) out.append((32 or (length - 2)).toByte()) else { out.append(32); extendedLength(length - 2 - 31) }
                    val word = ((distance - 1) shl 2) or next
                    out.append(word.toByte()); out.append((word ushr 8).toByte())
                }
                else -> {
                    val d = distance - 0x4000
                    val high = (d ushr 11) and 8
                    if (length - 2 <= 7) out.append((16 or high or (length - 2)).toByte()) else { out.append((16 or high).toByte()); extendedLength(length - 2 - 7) }
                    val word = ((d and 0x3FFF) shl 2) or next
                    out.append(word.toByte()); out.append((word ushr 8).toByte())
                }
            }
            pendingLength = 0
        }
    }
}
