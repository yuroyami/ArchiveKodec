package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.checksum.Crc32

/**
 * A test-only RAR 2.0 compressor for the multimedia ("audio") blocks no available archive
 * has: it predicts each byte as RAR 2.0's decoder does (the predictor of XADMaster's
 * `RARAudioDecoder.c`) and writes the differences with fixed Huffman codes. Between audio
 * blocks it can write an LZ block of literals, switching with the codes RAR 2.0 reserves for
 * that (256 in an audio block, 269 in an LZ block). It writes only what the decoder must read;
 * `unar` and `7z` read its archives, which is how the decoder is checked against them.
 */
internal object Rar20TestWriter {
    /**
     * One block: audio with [channels] channels, or (channels 0) literals, over [length] bytes.
     * A block that [continues] goes on with the tables in effect, as a solid member may.
     */
    class Block(val channels: Int, val length: Int, val continues: Boolean = false)

    /** One solid stream: the predictor and the tables in effect carry from one member to the next. */
    class Stream {
        private val state = Predictor()
        private var current = -1 // channels of the block in effect, 0 for literals, -1 before the first

        /** RAR 2.0 packed data for [data], cut into [blocks] that cover it. */
        fun pack(data: ByteArray, blocks: List<Block>): ByteArray {
            val out = Bits()
            var at = 0
            for (block in blocks) {
                if (block.continues) {
                    check(block.channels == current)
                } else {
                    // Leave the block in effect with its reserved code, which reads new tables.
                    if (current > 0) code(out, 256) else if (current == 0) code(out, 269)
                    tables(out, block.channels)
                    current = block.channels
                    if (block.channels > 0) {
                        if (state.channel >= block.channels) state.channel = 0
                        state.channels = block.channels
                    }
                }
                repeat(block.length) {
                    val value = data[at++].toInt() and 0xFF
                    code(out, if (block.channels > 0) state.encode(value) else value)
                }
            }
            check(at == data.size)
            return out.bytes()
        }
    }

    /** RAR 2.0 packed data for [data] as a stream of its own. */
    fun pack(data: ByteArray, blocks: List<Block>): ByteArray = Stream().pack(data, blocks)

    /**
     * Symbols 0 to 254 take 8 bits, the code value itself; 255 and the switch code (256 or 269)
     * take 9: 510 and 511.
     */
    private fun code(out: Bits, symbol: Int) = when {
        symbol < 255 -> out.put(symbol, 8)
        symbol == 255 -> out.put(510, 9)
        else -> out.put(511, 9)
    }

    /** New tables: the block kind, a cleared table, the precode, then the lengths through it. */
    private fun tables(out: Bits, channels: Int) {
        out.put(if (channels > 0) 1 else 0, 1)
        out.put(0, 1) // clear the previous lengths
        if (channels > 0) out.put(channels - 1, 2)
        // Precode: 8, 9, 17 and 18 of length 2, as 00, 01, 10 and 11.
        for (symbol in 0 until 19) out.put(if (symbol == 8 || symbol == 9 || symbol == 17 || symbol == 18) 2 else 0, 4)
        fun length(value: Int) = out.put(if (value == 8) 0 else 1, 2)
        fun zeros(count: Int) {
            out.put(3, 2)
            out.put(count - 11, 7)
        }
        if (channels > 0) {
            repeat(channels) {
                repeat(255) { length(8) }
                length(9); length(9)
            }
        } else {
            repeat(255) { length(8) }
            length(9) // 255
            zeros(13) // 256 to 268
            length(9) // 269
            zeros(104) // 270 to 297 and the offset and length codes
        }
    }

    /** RAR 2.0's per-channel audio predictor, run forward: the difference to code for a byte. */
    private class Predictor {
        var channels = 1
        var channel = 0
        private var channelDelta = 0
        private val weights = Array(4) { IntArray(5) }
        private val deltas = Array(4) { IntArray(4) }
        private val lastDelta = IntArray(4)
        private val errors = Array(4) { IntArray(11) }
        private val count = IntArray(4)
        private val lastByte = IntArray(4)

        fun encode(value: Int): Int {
            val c = channel
            val w = weights[c]
            val d = deltas[c]
            count[c]++
            d[3] = d[2]
            d[2] = d[1]
            d[1] = lastDelta[c] - d[0]
            d[0] = lastDelta[c]
            val predicted = ((8 * lastByte[c] + w[0] * d[0] + w[1] * d[1] + w[2] * d[2] + w[3] * d[3] + w[4] * channelDelta) shr 3) and 0xFF
            val delta = (predicted - value) and 0xFF
            val error = delta.toByte().toInt() shl 3
            val e = errors[c]
            e[0] += abs(error)
            e[1] += abs(error - d[0]); e[2] += abs(error + d[0])
            e[3] += abs(error - d[1]); e[4] += abs(error + d[1])
            e[5] += abs(error - d[2]); e[6] += abs(error + d[2])
            e[7] += abs(error - d[3]); e[8] += abs(error + d[3])
            e[9] += abs(error - channelDelta); e[10] += abs(error + channelDelta)
            lastDelta[c] = (value - lastByte[c]).toByte().toInt()
            channelDelta = lastDelta[c]
            lastByte[c] = value
            if (count[c] and 0x1F == 0) {
                var min = 0
                for (i in 1 until 11) if (e[i] < e[min]) min = i
                e.fill(0)
                if (min > 0) {
                    val k = (min - 1) / 2
                    if (min % 2 == 1) { if (w[k] >= -16) w[k]-- } else { if (w[k] < 16) w[k]++ }
                }
            }
            if (++channel == channels) channel = 0
            return delta
        }

        private fun abs(x: Int) = if (x < 0) -x else x
    }

    private class Bits {
        private val out = ArrayList<Byte>()
        private var acc = 0
        private var count = 0
        fun put(value: Int, bits: Int) {
            for (i in bits - 1 downTo 0) {
                acc = (acc shl 1) or ((value ushr i) and 1)
                if (++count == 8) { out.add(acc.toByte()); acc = 0; count = 0 }
            }
        }
        fun bytes(): ByteArray { while (count != 0) put(0, 1); return out.toByteArray() }
    }

    /** A RAR 2.0 archive (unpack version 20, method "best") of the members, in order; later ones solid when [solid]. */
    fun archive(members: List<Pair<String, Pair<ByteArray, ByteArray>>>, solid: Boolean): ByteArray {
        fun block(bytes: ByteArray): ByteArray {
            val crc = Crc32().apply { update(bytes, 2, bytes.size - 2) }.value()
            bytes[0] = crc.toByte(); bytes[1] = (crc ushr 8).toByte()
            return bytes
        }
        fun put(into: ByteArray, at: Int, value: Long, bytes: Int) { for (i in 0 until bytes) into[at + i] = (value ushr (8 * i)).toByte() }
        var out = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
        out += block(ByteArray(13).also { it[2] = 0x73; put(it, 3, if (solid) 0x0008 else 0, 2); put(it, 5, 13, 2) })
        for ((index, member) in members.withIndex()) {
            val (name, data) = member
            val (packed, content) = data
            val nameBytes = name.encodeToByteArray()
            val h = ByteArray(32 + nameBytes.size)
            h[2] = 0x74
            put(h, 3, 0x8000L or (if (solid && index > 0) 0x10L else 0L), 2)
            put(h, 5, h.size.toLong(), 2)
            put(h, 7, packed.size.toLong(), 4)
            put(h, 11, content.size.toLong(), 4)
            h[15] = 3 // Unix
            put(h, 16, Crc32.of(content), 4)
            put(h, 20, 0x5A210000L, 4) // 2025-01-01
            h[24] = 20
            h[25] = 0x35
            put(h, 26, nameBytes.size.toLong(), 2)
            put(h, 28, 0x81A4, 4)
            nameBytes.copyInto(h, 32)
            out += block(h) + packed
        }
        return out
    }
}
