package io.github.yuroyami.archivekodec.codec.lznt1

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.LzOutput

/**
 * LZNT1, the LZ77 variant of NTFS compressed files and `RtlCompressBuffer`'s
 * `COMPRESSION_FORMAT_LZNT1` ([MS-XCA] 2.5). The data is a series of chunks, each the coding of
 * up to 4096 bytes on its own: a 16-bit header (bit 15 set for a compressed chunk, signature 3 in
 * bits 12 to 14, the chunk's size less three in bits 0 to 11), then either the bytes themselves or
 * flag groups: a flag byte whose bits, low first, mark each of up to eight elements as a literal
 * byte or a 16-bit copy. A copy's split between displacement and length moves with the position
 * in the chunk: the displacement takes the bits it needs to reach the chunk's start, 4 to 12, and
 * the length the rest. A zero header, or the end of the data, ends the stream.
 *
 * The encoder writes a compressed chunk for every 4096 bytes with lazy matches from hash chains,
 * or the bytes themselves when that is smaller, and no end header, as Windows leaves it out of
 * the size it reports.
 */
internal object Lznt1 {
    const val CHUNK = 4096
    private const val MIN_MATCH = 3
    private const val SIGNATURE = 3
    private const val HASH_BITS = 12
    private const val CHAIN_DEPTH = 64

    /** The displacement bits at chunk position [u]: the most of 4 to 12 with 2^(bits-1) < u. */
    private fun displacementBits(u: Int): Int {
        var m = 4
        while (m < 12 && (1 shl m) < u) m++
        return m
    }

    /** Decode [data], as [decode] with a sink does. */
    fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = LzOutput(limits, data.size)
        decode(SourceBuffer(ByteSource.of(data)), out)
        return out.take()
    }

    /** Decode the stream read from [source] to [sink]. Memory is one chunk. */
    fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = CHUNK)
        out.compressedProgress = { input.streamPosition }
        decode(input, out)
        out.flush()
        return out.produced
    }

    private fun decode(input: SourceBuffer, out: LzOutput) {
        val chunk = ByteArray(CHUNK + 2)
        while (true) {
            val at = input.streamPosition
            val low = input.read()
            if (low < 0) return
            val high = input.read()
            if (high < 0) throw ArchiveFormatException("LZNT1: chunk header is truncated", at)
            val header = low or (high shl 8)
            if (header == 0) return
            if ((header ushr 12) and 7 != SIGNATURE) throw ArchiveFormatException("LZNT1: chunk signature is ${(header ushr 12) and 7}, not 3", at)
            val size = (header and 0xFFF) + 1
            input.readFully(chunk, 0, size, "LZNT1 chunk")
            if (header and 0x8000 == 0) {
                out.put(chunk, 0, size)
                continue
            }
            var p = 0
            var u = 0
            while (p < size) {
                val flags = chunk[p++].toInt() and 0xFF
                var bit = 0
                while (bit < 8 && p < size) {
                    if (flags and (1 shl bit) == 0) {
                        if (u == CHUNK) throw ArchiveFormatException("LZNT1: chunk expands past 4096 bytes", at)
                        out.put(chunk[p++].toInt())
                        u++
                    } else {
                        if (p + 1 >= size) throw ArchiveFormatException("LZNT1: copy word is cut by the chunk's end", at + 2 + p)
                        val word = (chunk[p].toInt() and 0xFF) or ((chunk[p + 1].toInt() and 0xFF) shl 8)
                        p += 2
                        val m = displacementBits(u)
                        val displacement = (word ushr (16 - m)) + 1
                        val length = (word and ((1 shl (16 - m)) - 1)) + MIN_MATCH
                        if (displacement > u) throw ArchiveFormatException("LZNT1: copy from $displacement bytes back reaches before its chunk", at + p)
                        if (length > CHUNK - u) throw ArchiveFormatException("LZNT1: chunk expands past 4096 bytes", at)
                        out.copy(displacement - 1, length)
                        u += length
                    }
                    bit++
                }
            }
        }
    }

    /** Encode [data] as chunks of 4096 bytes, with no end header. */
    fun compress(data: ByteArray): ByteArray {
        val out = ByteArrayBuilder(maxOf(64, data.size / 2 + 16))
        val head = IntArray(1 shl HASH_BITS)
        val chain = IntArray(CHUNK)
        val body = ByteArray(CHUNK + CHUNK / 8 + 8)
        var start = 0
        while (start < data.size) {
            val length = minOf(CHUNK, data.size - start)
            val packed = chunk(data, start, length, head, chain, body)
            if (packed < 0 || packed >= length) {
                val h = 0x3000 or (length - 1)
                out.append(h.toByte()); out.append((h ushr 8).toByte())
                out.append(data, start, length)
            } else {
                val h = 0x8000 or 0x3000 or (packed + 2 - 3)
                out.append(h.toByte()); out.append((h ushr 8).toByte())
                out.append(body, 0, packed)
            }
            start += length
        }
        return out.takeByteArray()
    }

    /**
     * Code `data[start, start + length)` as flag groups into [body]; return their size, or -1 when
     * they would not fit the 12-bit size field.
     */
    private fun chunk(data: ByteArray, start: Int, length: Int, head: IntArray, chain: IntArray, body: ByteArray): Int {
        head.fill(-1)
        fun hash(i: Int): Int {
            val p = start + i
            val v = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8) or ((data[p + 2].toInt() and 0xFF) shl 16)
            return (v * -0x61c88647) ushr (32 - HASH_BITS)
        }
        var inserted = 0
        fun insertTo(i: Int) {
            while (inserted < i && inserted + MIN_MATCH <= length) {
                val h = hash(inserted)
                chain[inserted] = head[h]
                head[h] = inserted
                inserted++
            }
            if (inserted < i) inserted = i
        }
        // The longest match at [u], as length shl 16 or displacement, or 0.
        fun longest(u: Int): Int {
            if (u + MIN_MATCH > length || u == 0) return 0
            insertTo(u)
            val m = displacementBits(u)
            val maxDisplacement = minOf(u, 1 shl m)
            val maxLength = minOf((1 shl (16 - m)) - 1 + MIN_MATCH, length - u)
            var best = 0
            var bestDisplacement = 0
            var candidate = head[hash(u)]
            var depth = CHAIN_DEPTH
            while (candidate >= 0 && depth-- > 0) {
                val d = u - candidate
                if (d > maxDisplacement) break
                if (data[start + candidate + best] == data[start + u + best]) {
                    var l = 0
                    while (l < maxLength && data[start + candidate + l] == data[start + u + l]) l++
                    if (l > best) {
                        best = l; bestDisplacement = d
                        if (l == maxLength) break
                    }
                }
                candidate = chain[candidate]
            }
            return if (best >= MIN_MATCH) (best shl 16) or bestDisplacement else 0
        }

        var p = 0
        var flagAt = -1
        var bit = 8
        fun element(copy: Boolean): Boolean {
            if (bit == 8) {
                if (p >= body.size - 3) return false
                flagAt = p++
                body[flagAt] = 0
                bit = 0
            }
            if (copy) body[flagAt] = (body[flagAt].toInt() or (1 shl bit)).toByte()
            bit++
            return true
        }
        var u = 0
        var pending = longest(0)
        while (u < length) {
            var match = pending
            if (match != 0 && (match ushr 16) < 32 && u + 1 < length) {
                // Lazy: a longer match one byte on wins over this one.
                insertTo(u + 1)
                val next = longest(u + 1)
                if ((next ushr 16) > (match ushr 16)) match = 0
                pending = next
            } else {
                pending = -1
            }
            if (match == 0) {
                if (!element(false) || p >= body.size) return -1
                body[p++] = data[start + u]
                u++
                if (pending == -1) pending = longest(u)
                continue
            }
            val l = match ushr 16
            val d = match and 0xFFFF
            if (!element(true) || p + 2 > body.size) return -1
            val m = displacementBits(u)
            val word = ((d - 1) shl (16 - m)) or (l - MIN_MATCH)
            body[p++] = word.toByte(); body[p++] = (word ushr 8).toByte()
            u += l
            pending = longest(u)
        }
        return if (p + 2 - 3 > 0xFFF) -1 else p
    }
}
