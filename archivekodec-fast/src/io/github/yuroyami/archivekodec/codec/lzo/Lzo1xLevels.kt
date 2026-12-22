package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.util.commonLength
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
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

    fun compress(data: ByteArray, level: Int): ByteArray = when {
        level <= 6 -> Lzo1x.encode(data, if (level == 1) 15 else 14)
        else -> Search(data, level).run()
    }

    /** Decode a whole stream, up to its end marker, to a growing array within [limits]. */
    fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = LzOutput(limits, data.size)
        Lzo1xDecoder(SourceBuffer(data), out).run()
        return out.take()
    }

    /** Decode the stream read from [source] to [sink]; memory is the 48 KiB window. */
    fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = M4_MAX_OFFSET + 1)
        out.compressedProgress = { input.streamPosition }
        Lzo1xDecoder(input, out).run()
        out.flush()
        return out.produced
    }

    /** The LZO1X-999 style search of levels 7 to 9. */
    private class Search(private val data: ByteArray, level: Int) {
        private val depth = when (level) { 7 -> 64; 8 -> 512; else -> 4096 }
        private val nice = when (level) { 7 -> 64; 8 -> 256; else -> 2048 }
        private val head = IntArray(1 shl 15) { -1 }
        private val previous = IntArray(data.size)
        private var inserted = 0
        private val writer = Lzo1xWriter(data, shortForm = true)

        private fun insertUntil(p: Int) {
            while (inserted < p && inserted + 3 <= data.size) {
                val h = Lzo1x.hash3(data, inserted) ushr 17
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
            var candidate = head[Lzo1x.hash3(data, p) ushr 17]
            var left = depth
            var longest = 2
            val limit = data.size - p
            while (candidate >= 0 && left-- > 0) {
                val distance = p - candidate
                // A look ahead may have inserted positions from here on.
                if (distance <= 0) { candidate = previous[candidate]; continue }
                if (distance > M4_MAX_OFFSET) break
                if (data[candidate + longest.coerceAtMost(limit - 1)] == data[p + longest.coerceAtMost(limit - 1)]) {
                    val l = commonLength(data, candidate, p, limit)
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

        fun run(): ByteArray {
            var p = 0
            while (p < data.size) {
                val run = p - writer.literalStart
                val gain = search(p, run)
                if (gain <= 0) { p++; continue }
                val length = best[1]
                val distance = best[2]
                // A match one byte later must save more bytes to be worth the literal it leaves behind.
                if (p + 1 < data.size && search(p + 1, run + 1) > gain) { p++; continue }
                writer.match(p, length, distance)
                p += length
            }
            return writer.finish()
        }
    }
}
