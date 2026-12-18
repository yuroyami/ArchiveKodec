package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.codec.StreamPart
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * Finds the blocks of bzip2 streams without decoding them, and decodes one block on its own,
 * for the parallel module.
 *
 * Blocks are not byte-aligned and declare no decoded size, so this searches the bits for the
 * 48-bit block and end-of-stream signatures. The same bits can occur inside a block's data; a
 * false match splits a block in two, which then fail to decode, and the caller falls back to
 * the one-thread decoder. Each stream's combined CRC is checked against its blocks' CRCs here,
 * so blocks that decode on their own make up exactly the streams the one-thread decoder reads.
 */
internal object Bzip2Blocks {
    private const val BLOCK_MAGIC = 0x314159265359L
    private const val END_MAGIC = 0x177245385090L
    private const val MASK_48 = (1L shl 48) - 1
    private const val MAX_BLOCK_BITS = (1L shl 28) - 1

    /**
     * Every block of every stream in [input], in order, or null when the layout is not that of
     * whole streams one after another, or there is a single block. A part's [StreamPart.record]
     * holds the block's first bit within its first byte, the stream's level and its bit count.
     */
    fun parts(input: ByteArray): List<StreamPart>? {
        val parts = ArrayList<StreamPart>()
        val totalBits = input.size.toLong() * 8
        var p = 0
        while (p < input.size) {
            if (input.size - p < 14) return null
            if (input[p].toInt() != 'B'.code || input[p + 1].toInt() != 'Z'.code || input[p + 2].toInt() != 'h'.code) return null
            val level = input[p + 3] - '0'.code.toByte()
            if (level !in 1..9) return null
            var bit = (p + 4).toLong() * 8
            var combined = 0
            while (true) {
                if (bit + 80 > totalBits) return null
                val magic = bits(input, bit, 48)
                if (magic == END_MAGIC) {
                    if (bits(input, bit + 48, 32).toInt() != combined) return null
                    p = ((bit + 80 + 7) ushr 3).toInt()
                    break
                }
                if (magic != BLOCK_MAGIC) return null
                val crc = bits(input, bit + 48, 32).toInt()
                val next = findMagic(input, bit + 80)
                if (next < 0 || next - bit > MAX_BLOCK_BITS) return null
                combined = (combined shl 1 or (combined ushr 31)) xor crc
                val start = (bit ushr 3).toInt()
                val end = ((next + 7) ushr 3).toInt()
                parts += StreamPart(start, end, StreamPart.UNKNOWN_SIZE, (bit and 7) or (level.toLong() shl 3) or ((next - bit) shl 7))
                bit = next
            }
        }
        return if (parts.size < 2) null else parts
    }

    /** The block [part] of [input] as a one-block stream, decoded under [limits]. */
    fun decodePart(input: ByteArray, part: StreamPart, limits: ArchiveLimits): ByteArray {
        val shift = (part.record and 7).toInt()
        val level = ((part.record ushr 3) and 15).toInt()
        val count = part.record ushr 7
        val first = part.start.toLong() * 8 + shift
        val crc = bits(input, first + 48, 32)
        val out = ByteArray(((32 + count + 80 + 7) ushr 3).toInt())
        out[0] = 'B'.code.toByte(); out[1] = 'Z'.code.toByte(); out[2] = 'h'.code.toByte(); out[3] = ('0'.code + level).toByte()
        // The block's bits from byte 4 on: whole bytes shifted into place, then the tail.
        val whole = (count ushr 3).toInt()
        val from = part.start
        if (shift == 0) {
            input.copyInto(out, 4, from, from + whole)
        } else {
            for (j in 0 until whole) {
                out[4 + j] = ((input[from + j].toInt() shl shift) or ((input[from + j + 1].toInt() and 0xFF) ushr (8 - shift))).toByte()
            }
        }
        var at = 32 + whole.toLong() * 8
        val rest = (count and 7).toInt()
        if (rest > 0) at = put(out, at, rest, bits(input, first + whole.toLong() * 8, rest))
        at = put(out, at, 24, END_MAGIC ushr 24)
        at = put(out, at, 24, END_MAGIC and 0xFFFFFF)
        put(out, at, 32, crc)
        return Bzip2Decoder.decompress(out, limits)
    }

    /** [n] (at most 57) bits of [input] from bit [at], first bit highest. */
    private fun bits(input: ByteArray, at: Long, n: Int): Long {
        var value = 0L
        var bit = at
        var left = n
        while (left > 0) {
            val byte = input[(bit ushr 3).toInt()].toInt() and 0xFF
            val offset = (bit and 7).toInt()
            val take = minOf(8 - offset, left)
            value = (value shl take) or ((byte ushr (8 - offset - take)).toLong() and ((1L shl take) - 1))
            bit += take
            left -= take
        }
        return value
    }

    /** Write the low [n] bits of [value] into zeroed [out] at bit [at]; return the bit after them. */
    private fun put(out: ByteArray, at: Long, n: Int, value: Long): Long {
        for (i in n - 1 downTo 0) {
            if ((value ushr i) and 1L != 0L) {
                val bit = at + (n - 1 - i)
                val index = (bit ushr 3).toInt()
                out[index] = (out[index].toInt() or (0x80 ushr (bit and 7).toInt())).toByte()
            }
        }
        return at + n
    }

    /** The first bit at or after [from] where a block or end-of-stream signature starts, or -1. */
    private fun findMagic(input: ByteArray, from: Long): Long {
        var window = 0L
        var index = (from ushr 3).toInt()
        while (index < input.size) {
            window = (window shl 8) or (input[index].toLong() and 0xFF)
            index++
            // Signatures that end 7 down to 0 bits before the end of the window, earliest first.
            for (k in 7 downTo 0) {
                val candidate = (window ushr k) and MASK_48
                if (candidate == BLOCK_MAGIC || candidate == END_MAGIC) {
                    val start = index.toLong() * 8 - k - 48
                    if (start >= from) return start
                }
            }
        }
        return -1
    }
}
