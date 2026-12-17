package io.github.yuroyami.archivekodec.codec.rar

import io.github.yuroyami.archivekodec.codec.ByteSink

/**
 * The RAR 1.5 decompressor: adaptive LZ77 over a 64 KiB window, where fixed prefix codes pick
 * literals, lengths and offsets through tables that move each value toward the front as it is
 * used, and running averages choose the code for the next symbol.
 *
 * Ported from XADMaster's `XADRAR15Handle.m` (commit 7cb9ee0), with the permission of its
 * copyright holders; see reference/REFERENCES.md.
 *
 * One unpacker decodes one solid stream: [unpack] is called for each member in order, and the
 * window, tables and averages carry from one member to the next.
 */
internal class Rar15Unpacker : RarDecoder {
    private val out = RarLzWindow(WINDOW)
    private lateinit var input: RarBitInput

    private var storedBlock = false
    private var flags = 0
    private var flagBits = 0
    private var literalWeight = 0x80
    private var matchWeight = 0x80
    private var repeatedLiterals = 0
    private var repeatedLastMatches = 0
    private var averageLiteral = 0x3500
    private var averageSelector = 0
    private var averageLength = 0
    private var averageOffset = 0
    private var averageBelowMaximum = 0
    private var maximumOffset = 0x2001
    private var bugFix = false
    private var lastOffset = 0
    private var lastLength = 0
    private val oldOffsets = IntArray(4)
    private var oldOffsetIndex = 0

    private val flagTable = IntArray(256) { ((-it) and 0xFF) shl 8 }
    private val flagReverse = IntArray(256)
    private val literalTable = IntArray(256) { it shl 8 }
    private val literalReverse = IntArray(256)
    private val offsetTable = IntArray(256) { it shl 8 }
    private val offsetReverse = IntArray(256)
    private val shortOffsetTable = IntArray(256) { it }

    init {
        resetTable(offsetTable, offsetReverse)
    }

    override fun unpack(input: () -> ByteArray?, length: Long, size: Long, sink: ByteSink?) {
        this.input = RarBitInput(input, length)
        // A new member restarts the flag bits and leaves stored mode, as XADMaster's startNextFile does.
        flagBits = 0
        storedBlock = false
        repeatedLastMatches = 0
        out.sink = sink
        out.end += size
        try {
            while (out.position < out.end) {
                if (storedBlock) {
                    literal()
                } else {
                    val expectingMatch = matchWeight > literalWeight
                    if (flagBit() != 0) {
                        if (expectingMatch) longMatch() else literal()
                    } else if (flagBit() != 0) {
                        if (!expectingMatch) longMatch() else literal()
                    } else {
                        shortMatch()
                    }
                }
            }
            out.flush(out.end)
        } finally {
            out.sink = null
        }
    }

    private fun flagBit(): Int {
        if (flagBits == 0) {
            val index = HUFFMAN2.decode(input)
            if (index == 256) input.fail("invalid RAR 1.5 flag code")
            flags = lookupByte(flagTable, flagReverse, 0xFF, index)
            flagBits = 8
        }
        flagBits--
        return (flags ushr flagBits) and 1
    }

    private fun literal() {
        var index = when {
            averageLiteral < 0xE00 -> HUFFMAN0
            averageLiteral < 0x3600 -> HUFFMAN1
            averageLiteral < 0x5E00 -> HUFFMAN2
            averageLiteral < 0x7600 -> HUFFMAN3
            else -> HUFFMAN4
        }.decode(input)
        if (storedBlock) {
            if (index == 0) {
                if (input.bit() != 0) {
                    storedBlock = false
                    repeatedLiterals = 0
                    return
                }
                val length = if (input.bit() != 0) 4 else 3
                val offset = (HUFFMAN2.decode(input) shl 5) or input.bits(5)
                out.match(offset, length)
                return
            }
            index--
        } else {
            index = index and 0xFF
            if (repeatedLiterals++ >= 16 && flagBits == 0) storedBlock = true
        }
        averageLiteral += index
        averageLiteral -= averageLiteral ushr 8
        literalWeight += 16
        if (literalWeight > 0xFF) {
            literalWeight = 0x90
            matchWeight = matchWeight ushr 1
        }
        out.literal(lookupByte(literalTable, literalReverse, 0xA1, index))
    }

    private fun longMatch() {
        repeatedLiterals = 0
        matchWeight += 16
        if (matchWeight > 0xFF) {
            matchWeight = 0x90
            literalWeight = literalWeight ushr 1
        }
        var rawLength: Int
        if (averageLength >= 122) {
            rawLength = LENGTH2.decode(input)
        } else if (averageLength >= 64) {
            rawLength = LENGTH1.decode(input)
        } else {
            rawLength = 0
            while (rawLength < 8 && input.bit() == 0) rawLength++
            if (rawLength == 8) rawLength = input.bits(8)
        }
        val offsetIndex = when {
            averageOffset < 0x700 -> HUFFMAN0
            averageOffset < 0x2900 -> HUFFMAN1
            else -> HUFFMAN2
        }.decode(input)
        if (offsetIndex == 0x100) input.fail("invalid RAR 1.5 offset code")
        val offset = (lookupByte(offsetTable, offsetReverse, 0xFF, offsetIndex) shl 7) or input.bits(7)
        var length = rawLength + 3
        if (offset >= maximumOffset) length++
        if (offset <= 256) length += 8
        val oldMaximumOffset = maximumOffset
        maximumOffset = if (averageBelowMaximum > 0xB0 || (averageLiteral >= 0x2A00 && averageLength < 0x40)) 0x7F00 else 0x2001
        averageLength += rawLength
        averageLength -= averageLength ushr 5
        averageOffset += offsetIndex
        averageOffset -= averageOffset ushr 8
        if (rawLength == 0 && offset <= oldMaximumOffset) {
            averageBelowMaximum++
            averageBelowMaximum -= averageBelowMaximum ushr 8
        } else if (rawLength != 1 && rawLength != 4) {
            if (averageBelowMaximum > 0) averageBelowMaximum--
        }
        oldOffsets[oldOffsetIndex++ and 3] = offset
        lastOffset = offset
        lastLength = length
        out.match(offset, length)
    }

    private fun shortMatch() {
        repeatedLiterals = 0
        if (repeatedLastMatches == 2) {
            if (input.bit() != 0) {
                out.match(lastOffset, lastLength)
                return
            }
            repeatedLastMatches = 0
        }
        val selector = if (averageSelector < 37) {
            (if (bugFix) SHORT0 else SHORT1).decode(input)
        } else {
            (if (bugFix) SHORT2 else SHORT3).decode(input)
        }
        when {
            selector < 9 -> {
                repeatedLastMatches = 0
                averageSelector += selector
                averageSelector -= averageSelector ushr 4
                val offsetIndex = HUFFMAN2.decode(input) and 0xFF
                var offset = shortOffsetTable[offsetIndex]
                if (offsetIndex != 0) {
                    shortOffsetTable[offsetIndex] = shortOffsetTable[offsetIndex - 1]
                    shortOffsetTable[offsetIndex - 1] = offset
                }
                offset++
                val length = selector + 2
                oldOffsets[oldOffsetIndex++ and 3] = offset
                lastOffset = offset
                lastLength = length
                out.match(offset, length)
            }
            selector == 9 -> {
                repeatedLastMatches++
                out.match(lastOffset, lastLength)
            }
            selector < 14 -> {
                repeatedLastMatches = 0
                val offset = oldOffsets[(oldOffsetIndex - (selector - 9)) and 3]
                var length = LENGTH1.decode(input) + 2
                if (length == 0x101 && selector == 10) {
                    bugFix = !bugFix
                    return
                }
                if (offset > 256) length++
                if (offset >= maximumOffset) length++
                oldOffsets[oldOffsetIndex++ and 3] = offset
                lastOffset = offset
                lastLength = length
                out.match(offset, length)
            }
            else -> {
                repeatedLastMatches = 0
                val length = LENGTH2.decode(input) + 5
                val offset = input.bits(15) + 0x8000
                lastOffset = offset
                lastLength = length
                out.match(offset, length)
            }
        }
    }

    private fun lookupByte(table: IntArray, reverse: IntArray, limit: Int, index: Int): Int {
        var value = table[index]
        var newIndex = reverse[value and 0xFF]++
        if (value and 0xFF >= limit) {
            resetTable(table, reverse)
            value = table[index]
            newIndex = reverse[value and 0xFF]++
        }
        // The tables hold 256 entries; a damaged stream may push an index past them.
        if (newIndex !in 0..255) input.fail("RAR 1.5 table index out of range")
        table[index] = table[newIndex]
        table[newIndex] = value + 1
        return value ushr 8
    }

    private fun resetTable(table: IntArray, reverse: IntArray) {
        for (i in 0 until 8) for (j in 0 until 32) table[i * 32 + j] = (table[i * 32 + j] and 0xFF.inv()) or (7 - i)
        reverse.fill(0)
        for (i in 0 until 7) reverse[i] = (7 - i) * 32
    }

    private companion object {
        const val WINDOW = 0x10000

        /** Lengths [counts] times each, from runs of (length, count). */
        fun runs(size: Int, vararg runs: Int): IntArray {
            val lengths = IntArray(size)
            var at = 0
            for (i in runs.indices step 2) repeat(runs[i + 1]) { lengths[at++] = runs[i] }
            check(at == size)
            return lengths
        }

        val LENGTH1 = RarPrefixCode.ofLengths(runs(256, 2, 2, 3, 1, 4, 2, 5, 2, 6, 4, 7, 5, 8, 4, 9, 4, 10, 8, 12, 224), maxLength = 12)
        val LENGTH2 = RarPrefixCode.ofLengths(runs(256, 3, 5, 4, 2, 5, 2, 6, 4, 7, 5, 8, 4, 9, 4, 10, 8, 11, 2, 12, 220), maxLength = 12)
        val HUFFMAN0 = RarPrefixCode.ofLengths(runs(257, 4, 8, 5, 8, 6, 8, 7, 9, 12, 224), maxLength = 12)
        val HUFFMAN1 = RarPrefixCode.ofLengths(runs(257, 5, 4, 6, 40, 7, 16, 8, 16, 9, 4, 11, 47, 12, 130), maxLength = 12)
        val HUFFMAN2 = RarPrefixCode.ofLengths(runs(257, 5, 2, 6, 5, 7, 46, 8, 64, 9, 116, 10, 24), maxLength = 10)
        val HUFFMAN3 = RarPrefixCode.ofLengths(runs(257, 6, 2, 7, 14, 8, 202, 9, 33, 10, 6), maxLength = 10)
        val HUFFMAN4 = RarPrefixCode.ofLengths(runs(257, 8, 255, 9, 2), maxLength = 9)

        val SHORT0 = RarPrefixCode.ofCodes(
            0, 0x00, 1, 1, 0x0A, 4, 2, 0x0D, 4, 3, 0x0E, 4, 4, 0x1E, 5, 5, 0x3E, 6, 6, 0x7E, 7, 7, 0xFE, 8,
            8, 0xFF, 8, 9, 0x0C, 4, 10, 0x08, 4, 11, 0x12, 5, 12, 0x26, 6, 13, 0x27, 6, 14, 0x0B, 4,
        )
        val SHORT1 = RarPrefixCode.ofCodes(
            0, 0x00, 1, 1, 0x05, 3, 2, 0x0D, 4, 3, 0x0E, 4, 4, 0x1E, 5, 5, 0x3E, 6, 6, 0x7E, 7, 7, 0xFE, 8,
            8, 0xFF, 8, 9, 0x0C, 4, 10, 0x08, 4, 11, 0x12, 5, 12, 0x26, 6, 13, 0x27, 6,
        )
        val SHORT2 = RarPrefixCode.ofCodes(
            0, 0x00, 2, 1, 0x02, 3, 2, 0x03, 3, 3, 0x0A, 4, 4, 0x0D, 4, 5, 0x3E, 4, 6, 0x1E, 5, 7, 0x3E, 6,
            8, 0x3F, 6, 9, 0x0C, 4, 10, 0x08, 4, 11, 0x12, 5, 12, 0x26, 6, 13, 0x27, 6, 14, 0x0B, 4,
        )
        val SHORT3 = RarPrefixCode.ofCodes(
            0, 0x00, 2, 1, 0x02, 3, 2, 0x03, 3, 3, 0x05, 3, 4, 0x0D, 4, 5, 0x3E, 4, 6, 0x1E, 5, 7, 0x3E, 6,
            8, 0x3F, 6, 9, 0x0C, 4, 10, 0x08, 4, 11, 0x12, 5, 12, 0x26, 6, 13, 0x27, 6,
        )
    }
}
