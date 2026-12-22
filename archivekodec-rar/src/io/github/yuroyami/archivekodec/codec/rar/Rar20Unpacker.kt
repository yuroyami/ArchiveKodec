package io.github.yuroyami.archivekodec.codec.rar

import io.github.yuroyami.archivekodec.codec.MsbBits
import io.github.yuroyami.archivekodec.codec.MsbPrefixTable
import io.github.yuroyami.archivekodec.codec.ByteSink

/**
 * The RAR 2.0 decompressor (RAR 2.x, unpack versions 20 and 26): LZ77 with Huffman codes over a
 * 1 MiB window, and multimedia blocks that predict up to four interleaved audio channels.
 *
 * Ported from XADMaster's `XADRAR20Handle.m` and the RAR 2.0 half of `RARAudioDecoder.c`
 * (commit 7cb9ee0), with the permission of their copyright holders; see
 * reference/REFERENCES.md.
 *
 * One unpacker decodes one solid stream: [unpack] is called for each member in order. The
 * codes are read once, at the start of the stream, and carry from one member to the next with
 * the window, as in XADMaster.
 */
internal class Rar20Unpacker : RarDecoder {
    private val out = RarLzWindow(WINDOW)
    private lateinit var input: MsbBits
    private var started = false

    private var mainCode: MsbPrefixTable? = null
    private var offsetCode: MsbPrefixTable? = null
    private var lengthCode: MsbPrefixTable? = null
    private val audioCodes = arrayOfNulls<MsbPrefixTable>(4)
    private var audioBlock = false
    private var channels = 1
    private var channel = 0
    private var channelDelta = 0
    private val audio = Array(4) { AudioState() }
    private val lengthTable = IntArray(1028)

    private var lastOffset = 0
    private var lastLength = 0
    private val oldOffsets = IntArray(4)
    private var oldOffsetIndex = 0

    override fun unpack(input: () -> ByteArray?, length: Long, size: Long, sink: ByteSink?) {
        this.input = rarBits(input, length)
        out.sink = sink
        out.end += size
        try {
            if (!started) {
                started = true
                readCodes()
            }
            while (out.position < out.end) step()
            out.flush(out.end)
        } finally {
            out.sink = null
        }
    }

    private fun step() {
        if (audioBlock) {
            val symbol = input.decode(audioCodes[channel]!!)
            if (symbol == 256) {
                readCodes()
                return
            }
            val value = audio[channel].decode(symbol)
            if (++channel == channels) channel = 0
            out.literal(value)
            return
        }
        val symbol = input.decode(mainCode!!)
        val offset: Int
        var length: Int
        when {
            symbol < 256 -> {
                out.literal(symbol)
                return
            }
            symbol == 256 -> {
                offset = lastOffset
                length = lastLength
            }
            symbol <= 260 -> {
                offset = oldOffsets[(oldOffsetIndex - (symbol - 256)) and 3]
                val lengthSymbol = input.decode(lengthCode!!)
                length = LENGTH_BASES[lengthSymbol] + 2 + input.read(LENGTH_BITS[lengthSymbol])
                if (offset >= 0x40000) length++
                if (offset >= 0x2000) length++
                if (offset >= 0x101) length++
            }
            symbol <= 268 -> {
                offset = SHORT_BASES[symbol - 261] + 1 + input.read(SHORT_BITS[symbol - 261])
                length = 2
            }
            symbol == 269 -> {
                readCodes()
                return
            }
            else -> {
                if (symbol - 270 >= LENGTH_BASES.size) input.fail("invalid RAR 2.0 length code")
                length = LENGTH_BASES[symbol - 270] + 3 + input.read(LENGTH_BITS[symbol - 270])
                val offsetSymbol = input.decode(offsetCode!!)
                offset = OFFSET_BASES[offsetSymbol] + 1 + input.read(OFFSET_BITS[offsetSymbol])
                if (offset >= 0x40000) length++
                if (offset >= 0x2000) length++
            }
        }
        oldOffsets[oldOffsetIndex++ and 3] = offset
        lastOffset = offset
        lastLength = length
        out.match(offset, length)
    }

    private fun readCodes() {
        mainCode = null
        offsetCode = null
        lengthCode = null
        audioCodes.fill(null)
        audioBlock = input.bit() != 0
        if (input.bit() == 0) lengthTable.fill(0)
        val count: Int
        if (audioBlock) {
            channels = input.read(2) + 1
            count = channels * 257
            if (channel >= channels) channel = 0
        } else {
            count = 298 + 48 + 28
        }
        val preLengths = IntArray(19) { input.read(4) }
        val preCode = rarCode(preLengths)
        var i = 0
        while (i < count) {
            val value = input.decode(preCode)
            when {
                value < 16 -> {
                    lengthTable[i] = (lengthTable[i] + value) and 0x0F
                    i++
                }
                value == 16 -> {
                    if (i == 0) input.fail("RAR 2.0 code lengths repeat before the first")
                    val n = input.read(2) + 3
                    var j = 0
                    while (j < n && i < count) {
                        lengthTable[i] = lengthTable[i - 1]
                        i++
                        j++
                    }
                }
                else -> {
                    val n = if (value == 17) input.read(3) + 3 else input.read(7) + 11
                    var j = 0
                    while (j < n && i < count) {
                        lengthTable[i++] = 0
                        j++
                    }
                }
            }
        }
        if (audioBlock) {
            for (c in 0 until channels) audioCodes[c] = rarCode(lengthTable, c * 257, 257)
        } else {
            mainCode = rarCode(lengthTable, 0, 298)
            offsetCode = rarCode(lengthTable, 298, 48)
            lengthCode = rarCode(lengthTable, 298 + 48, 28)
        }
    }

    /** One channel's predictor, from `DecodeRAR20Audio`; the last delta is shared across channels. */
    private inner class AudioState {
        private var weight1 = 0
        private var weight2 = 0
        private var weight3 = 0
        private var weight4 = 0
        private var weight5 = 0
        private var delta1 = 0
        private var delta2 = 0
        private var delta3 = 0
        private var delta4 = 0
        private var lastDelta = 0
        private val error = IntArray(11)
        private var count = 0
        private var lastByte = 0

        fun decode(delta: Int): Int {
            count++
            delta4 = delta3
            delta3 = delta2
            delta2 = lastDelta - delta1
            delta1 = lastDelta
            val predicted = ((8 * lastByte + weight1 * delta1 + weight2 * delta2 + weight3 * delta3 +
                weight4 * delta4 + weight5 * channelDelta) shr 3) and 0xFF
            val value = (predicted - delta) and 0xFF
            val predictionError = delta.toByte().toInt() shl 3
            error[0] += abs(predictionError)
            error[1] += abs(predictionError - delta1)
            error[2] += abs(predictionError + delta1)
            error[3] += abs(predictionError - delta2)
            error[4] += abs(predictionError + delta2)
            error[5] += abs(predictionError - delta3)
            error[6] += abs(predictionError + delta3)
            error[7] += abs(predictionError - delta4)
            error[8] += abs(predictionError + delta4)
            error[9] += abs(predictionError - channelDelta)
            error[10] += abs(predictionError + channelDelta)
            lastDelta = (value - lastByte).toByte().toInt()
            channelDelta = lastDelta
            lastByte = value
            if (count and 0x1F == 0) {
                var minError = error[0]
                var minIndex = 0
                for (i in 1 until 11) {
                    if (error[i] < minError) {
                        minError = error[i]
                        minIndex = i
                    }
                }
                error.fill(0)
                when (minIndex) {
                    1 -> if (weight1 >= -16) weight1--
                    2 -> if (weight1 < 16) weight1++
                    3 -> if (weight2 >= -16) weight2--
                    4 -> if (weight2 < 16) weight2++
                    5 -> if (weight3 >= -16) weight3--
                    6 -> if (weight3 < 16) weight3++
                    7 -> if (weight4 >= -16) weight4--
                    8 -> if (weight4 < 16) weight4++
                    9 -> if (weight5 >= -16) weight5--
                    10 -> if (weight5 < 16) weight5++
                }
            }
            return value
        }

        private fun abs(x: Int) = if (x < 0) -x else x
    }

    private companion object {
        const val WINDOW = 0x100000
        val LENGTH_BASES = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16, 20, 24, 28, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224)
        val LENGTH_BITS = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5)
        val OFFSET_BASES = intArrayOf(
            0, 1, 2, 3, 4, 6, 8, 12, 16, 24, 32, 48, 64, 96, 128, 192, 256, 384, 512, 768, 1024, 1536, 2048, 3072, 4096,
            6144, 8192, 12288, 16384, 24576, 32768, 49152, 65536, 98304, 131072, 196608, 262144, 327680, 393216, 458752,
            524288, 589824, 655360, 720896, 786432, 851968, 917504, 983040,
        )
        val OFFSET_BITS = intArrayOf(
            0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13, 14, 14,
            15, 15, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16,
        )
        val SHORT_BASES = intArrayOf(0, 4, 8, 16, 32, 64, 128, 192)
        val SHORT_BITS = intArrayOf(2, 2, 3, 4, 5, 6, 6, 6)
    }
}
