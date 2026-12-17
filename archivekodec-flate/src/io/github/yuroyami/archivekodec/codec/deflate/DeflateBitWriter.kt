package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/** LSB-first DEFLATE bit writer for the near-optimal and Zopfli encoders. */
internal class DeflateBitWriter(capacity: Int) {
    private val out = ByteArrayBuilder(maxOf(64, capacity))
    private var buffer = 0L

    /** Bits pending in the buffer, 0 to 7 between calls. */
    var bitCount: Int = 0
        private set

    /** Append the low [n] bits of [value], least significant first; [n] at most 32. */
    fun writeBits(value: Int, n: Int) {
        if (n == 0) return
        buffer = buffer or ((value.toLong() and ((1L shl n) - 1)) shl bitCount)
        bitCount += n
        while (bitCount >= 8) {
            out.append(buffer.toByte())
            buffer = buffer ushr 8
            bitCount -= 8
        }
    }

    /** Append a Huffman code given most-significant bit first, as Zopfli and RFC 1951 order it. */
    fun writeHuffman(code: Int, length: Int) {
        writeBits(reverseBits(code, length), length)
    }

    /** Pad with zero bits to the next byte boundary. */
    fun alignToByte() {
        if (bitCount > 0) {
            out.append(buffer.toByte())
            buffer = 0
            bitCount = 0
        }
    }

    /**
     * Write `data[from, to)` as stored blocks of at most 65,535 bytes each, the last one final
     * when [final] is set, as libdeflate's `deflate_flush_block` and Zopfli's `AddNonCompressedBlock`.
     */
    fun writeStored(data: ByteArray, from: Int, to: Int, final: Boolean) {
        var position = from
        do {
            val length = minOf(to - position, 65_535)
            val last = position + length == to
            writeBits(if (final && last) 1 else 0, 1)
            writeBits(0, 2)
            alignToByte()
            writeBits(length, 16)
            writeBits(length.inv() and 0xFFFF, 16)
            out.append(data, position, length)
            position += length
        } while (position < to)
    }

    /** The bytes written, with any pending bits padded to a byte. */
    fun toByteArray(): ByteArray {
        alignToByte()
        return out.toByteArray()
    }

    companion object {
        /** The low [length] bits of [code] in reverse order. */
        fun reverseBits(code: Int, length: Int): Int {
            var reversed = 0
            var c = code
            for (i in 0 until length) {
                reversed = (reversed shl 1) or (c and 1)
                c = c ushr 1
            }
            return reversed
        }
    }
}
