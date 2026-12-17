package io.github.yuroyami.archivekodec.codec.lzms

import io.github.yuroyami.archivekodec.base.ArchiveFormatException

/** A malformed LZMS block; the caller names the chunk. */
internal fun LzmsException(message: String): ArchiveFormatException = ArchiveFormatException("LZMS: $message")

/**
 * LZMS decoder for one block (a WIM chunk), written from the format description in wimlib
 * 1.14.4's `lzms_decompress.c` (LGPL-3.0-or-later, used as a description only; no code from it
 * or `lzms_common.c` is copied). The canonical Huffman construction LZMS requires is ported
 * from wimlib's MIT-licensed `compress_common.c` in [LzmsCode].
 *
 * A block is read in little-endian 16-bit units from both ends: a binary range decoder reads
 * forwards and decides the item type (literal, LZ match, delta match, explicit or repeated
 * source), and a bit reader reads backwards for the five adaptive Huffman codes and the extra
 * bits. Repeated sources sit in two queues of three whose front insertion waits one item.
 * Afterwards the x86 call and RIP-relative operands translated by the compressor are put
 * back. Memory is the block plus [MEMORY] bytes of tables; one instance decodes blocks in turn.
 */
internal class Lzms {
    private val literals = LzmsCode(256, 1024)
    private val lengths = LzmsCode(LENGTH_SLOTS, 512)
    private val powers = LzmsCode(8, 512)
    private var offsetSlots = -1
    private var lzOffsets = LzmsCode(0, 1024)
    private var deltaOffsets = LzmsCode(0, 1024)

    /** Probability entries: zeros among the last 64 bits, and those bits. */
    private val zeros = IntArray(PROBABILITIES)
    private val recent = LongArray(PROBABILITIES)
    private val lastTargetUse = IntArray(65536)

    private var range = 0L
    private var code = 0L
    private var forward = 0
    private var forwardEnd = 0
    private lateinit var input: ByteArray

    /** Decode the block [input] `[from, from + length)` into [out] `[outFrom, outFrom + size)`. */
    fun decode(input: ByteArray, from: Int, length: Int, out: ByteArray, outFrom: Int, size: Int) {
        if (length < 4 || length and 1 != 0) throw LzmsException("block of $length bytes is not an even count of at least 4")
        this.input = input
        forward = from + 4
        forwardEnd = from + length
        range = 0xFFFFFFFFL
        code = (u16(from).toLong() shl 16) or u16(from + 2).toLong()
        val bits = LzmsBackwardBits(input, from, from + length)
        zeros.fill(48)
        recent.fill(0x55555555L)
        val slots = offsetSlotCount(size)
        if (slots != offsetSlots) {
            offsetSlots = slots
            lzOffsets = LzmsCode(slots, 1024)
            deltaOffsets = LzmsCode(slots, 1024)
        }
        literals.reset(); lengths.reset(); powers.reset(); lzOffsets.reset(); deltaOffsets.reset()

        // Queues of recent sources; index 3 is the overflow slot. A source used by an item
        // is inserted at the front only after the next item (pending*), as LZMS requires.
        val lzQueue = longArrayOf(1, 2, 3, 4)
        val deltaQueue = longArrayOf(1, 2, 3, 4) // power shl 32 or raw offset
        var lzPending = -1L
        var deltaPending = -1L
        var mainState = 0
        var matchState = 0
        var lzState = 0
        var deltaState = 0
        val lzRepState = IntArray(2)
        val deltaRepState = IntArray(2)

        var at = outFrom
        val end = outFrom + size
        while (at < end) {
            var newLz = -1L
            var newDelta = -1L
            val main = bit(MAIN, mainState); mainState = ((mainState shl 1) and 15) or main
            if (main == 0) {
                out[at++] = literals.decode(bits).toByte()
            } else {
                val kind = bit(MATCH, matchState); matchState = ((matchState shl 1) and 31) or kind
                if (kind == 0) {
                    val explicit = bit(LZ, lzState); lzState = ((lzState shl 1) and 63) or explicit
                    val offset = if (explicit == 0) {
                        slotValue(lzOffsets.decode(bits), bits)
                    } else {
                        take(lzQueue, repeatIndex(LZ_REP, lzRepState))
                    }
                    newLz = offset
                    val len = lengthValue(bits)
                    if (offset > at - outFrom) throw LzmsException("match offset $offset before the start of the block")
                    if (len > end - at) throw LzmsException("match of $len bytes passes the end of the block")
                    var src = at - offset.toInt()
                    repeat(len.toInt()) { out[at++] = out[src++] }
                } else {
                    val explicit = bit(DELTA, deltaState); deltaState = ((deltaState shl 1) and 63) or explicit
                    val pair = if (explicit == 0) {
                        val power = powers.decode(bits).toLong()
                        (power shl 32) or slotValue(deltaOffsets.decode(bits), bits)
                    } else {
                        take(deltaQueue, repeatIndex(DELTA_REP, deltaRepState))
                    }
                    newDelta = pair
                    val len = lengthValue(bits)
                    val power = (pair ushr 32).toInt()
                    val span = 1 shl power
                    val offset = (pair and 0xFFFFFFFFL) shl power
                    if (offset + span > at - outFrom) throw LzmsException("delta match reaches before the start of the block")
                    if (len > end - at) throw LzmsException("match of $len bytes passes the end of the block")
                    var src = at - offset.toInt()
                    repeat(len.toInt()) {
                        out[at] = (out[src] + out[at - span] - out[src - span]).toByte()
                        at++
                        src++
                    }
                }
            }
            if (lzPending >= 0) insert(lzQueue, lzPending)
            if (deltaPending >= 0) insert(deltaQueue, deltaPending)
            lzPending = newLz
            deltaPending = newDelta
        }
        undoX86(out, outFrom, size)
    }

    /** Which of the three queued sources: zero, one or two more range-decoded bits. */
    private fun repeatIndex(base: Int, states: IntArray): Int {
        for (i in 0 until 2) {
            val b = bit(base + 64 * i, states[i]); states[i] = ((states[i] shl 1) and 63) or b
            if (b == 0) return i
        }
        return 2
    }

    /** Remove and return queue entry [index], closing the gap; the last slot keeps its value. */
    private fun take(queue: LongArray, index: Int): Long {
        val value = queue[index]
        for (i in index until 3) queue[i] = queue[i + 1]
        return value
    }

    private fun insert(queue: LongArray, value: Long) {
        for (i in 3 downTo 1) queue[i] = queue[i - 1]
        queue[0] = value
    }

    private fun slotValue(slot: Int, bits: LzmsBackwardBits): Long {
        val extra = OFFSET_EXTRA[slot]
        return OFFSET_BASE[slot] + if (extra == 0) 0 else bits.read(extra)
    }

    private fun lengthValue(bits: LzmsBackwardBits): Long {
        val slot = lengths.decode(bits)
        val extra = LENGTH_EXTRA[slot]
        return LENGTH_BASE[slot] + if (extra == 0) 0 else bits.read(extra)
    }

    /** Range-decode one bit with probability entry [base] + [state]; the caller shifts the state. */
    private fun bit(base: Int, state: Int): Int {
        val entry = base + state
        if (range and 0xFFFF0000L == 0L) {
            range = range shl 16
            code = (code shl 16) and 0xFFFFFFFFL
            if (forward < forwardEnd) {
                code = code or u16(forward).toLong()
                forward += 2
            }
        }
        var probability = zeros[entry]
        if (probability == 0) probability = 1 else if (probability == 64) probability = 63
        val bound = (range ushr 6) * probability
        val bit: Int
        if (code < bound) {
            range = bound
            bit = 0
        } else {
            range -= bound
            code -= bound
            bit = 1
        }
        val old = recent[entry]
        zeros[entry] += (old ushr 63).toInt() - bit
        recent[entry] = (old shl 1) or bit.toLong()
        return bit
    }

    private fun u16(at: Int): Int = (input[at].toInt() and 0xFF) or ((input[at + 1].toInt() and 0xFF) shl 8)

    /**
     * Undo the compressor's x86 translation: `E8` calls, `FF 15` indirect calls, `F0 83 05`
     * locked adds and REX `8D`/`8B` RIP-relative operands carry absolute targets, translated
     * back only within 1023 bytes (511 for `E8`) of the last position where a target repeated
     * within 64 KiB. The first byte and the last 16 are never opcodes.
     */
    private fun undoX86(data: ByteArray, from: Int, size: Int) {
        if (size <= 17) return
        lastTargetUse.fill(-X86_WINDOW - 1)
        var lastX86 = -X86_MAX_OFFSET - 1
        val tail = size - 16
        var p = 1
        while (p < tail) {
            val b0 = data[from + p].toInt() and 0xFF
            var opcodeBytes = 0
            var maxOffset = X86_MAX_OFFSET
            when (b0) {
                0xFF -> if (data[from + p + 1].toInt() and 0xFF == 0x15) opcodeBytes = 2
                0xF0 -> if (data[from + p + 1].toInt() and 0xFF == 0x83 && data[from + p + 2].toInt() and 0xFF == 0x05) opcodeBytes = 3
                0x48, 0x4C -> {
                    val b1 = data[from + p + 1].toInt() and 0xFF
                    val b2 = data[from + p + 2].toInt() and 0xFF
                    if (b2 and 0x07 == 0x05 && (b1 == 0x8D || (b1 == 0x8B && b0 and 0x04 == 0 && b2 and 0xF0 == 0))) opcodeBytes = 3
                }
                0xE8 -> { opcodeBytes = 1; maxOffset = X86_MAX_OFFSET shr 1 }
                0xE9 -> { p += 5; continue }
                else -> { p++; continue }
            }
            if (opcodeBytes == 0) { p++; continue }
            val i = p
            val operand = from + p + opcodeBytes
            if (i - lastX86 <= maxOffset) {
                val value = readI32(data, operand) - i
                for (k in 0 until 4) data[operand + k] = (value ushr (8 * k)).toByte()
            }
            val target = (i + ((data[operand].toInt() and 0xFF) or ((data[operand + 1].toInt() and 0xFF) shl 8))) and 0xFFFF
            val last = i + opcodeBytes + 3
            if (last - lastTargetUse[target] <= X86_WINDOW) lastX86 = last
            lastTargetUse[target] = last
            p += opcodeBytes + 4
        }
    }

    companion object {
        /** Bytes of tables beyond the block itself, rounded up. */
        const val MEMORY: Long = 512L * 1024

        /** The largest block LZMS can describe. */
        const val MAX_BLOCK: Int = 1 shl 30

        private const val LENGTH_SLOTS = 54
        private const val MAIN = 0
        private const val MATCH = 16
        private const val LZ = 48
        private const val DELTA = 112
        private const val LZ_REP = 176
        private const val DELTA_REP = 304
        private const val PROBABILITIES = 432
        private const val X86_WINDOW = 65535
        private const val X86_MAX_OFFSET = 1023

        private val OFFSET_EXTRA = runs(
            0, 8, 2, 9, 3, 7, 4, 10, 5, 15, 6, 15, 7, 20, 8, 20, 9, 30, 10, 33, 11, 40, 12, 42,
            13, 45, 14, 60, 15, 73, 16, 80, 17, 85, 18, 95, 19, 105, 20, 6, 30, 1,
        )
        private val OFFSET_BASE = bases(OFFSET_EXTRA)
        private val LENGTH_EXTRA = runs(0, 26, 1, 4, 2, 6, 3, 4, 4, 5, 5, 2, 6, 1, 7, 1, 8, 1, 9, 1, 10, 1, 16, 1, 30, 1)
        private val LENGTH_BASE = bases(LENGTH_EXTRA)

        /** Extra-bit counts given as (count, how many slots) pairs. */
        private fun runs(vararg pairs: Int): IntArray {
            val out = ArrayList<Int>()
            for (i in pairs.indices step 2) repeat(pairs[i + 1]) { out.add(pairs[i]) }
            return out.toIntArray()
        }

        /** Slot bases: slot 0 is 1, each next base adds 2^extra of the slot before. */
        private fun bases(extra: IntArray): LongArray {
            val out = LongArray(extra.size + 1)
            out[0] = 1
            for (i in extra.indices) out[i + 1] = out[i] + (1L shl extra[i])
            return out
        }

        /** Offset slots for a block of [size] bytes: enough to reach offset size - 1. */
        fun offsetSlotCount(size: Int): Int {
            if (size < 2) return 0
            val largest = size - 1L
            var slot = 0
            while (slot + 1 < OFFSET_EXTRA.size && OFFSET_BASE[slot + 1] <= largest) slot++
            return slot + 1
        }

        private fun readI32(data: ByteArray, at: Int): Int = (data[at].toInt() and 0xFF) or
            ((data[at + 1].toInt() and 0xFF) shl 8) or ((data[at + 2].toInt() and 0xFF) shl 16) or
            ((data[at + 3].toInt() and 0xFF) shl 24)
    }
}

/**
 * LZMS's backward bit stream: 16-bit little-endian units taken from the end of the block
 * towards its start, most significant bit first. Past the start it reads zeros, as Windows
 * and wimlib do.
 */
internal class LzmsBackwardBits(private val input: ByteArray, private val start: Int, end: Int) {
    private var next = end
    private var buffer = 0L
    private var count = 0

    fun ensure(n: Int) {
        while (count < n) {
            var unit = 0
            if (next - 2 >= start) {
                next -= 2
                unit = (input[next].toInt() and 0xFF) or ((input[next + 1].toInt() and 0xFF) shl 8)
            }
            buffer = (buffer shl 16) or unit.toLong()
            count += 16
        }
    }

    fun peek(n: Int): Int = ((buffer ushr (count - n)) and ((1L shl n) - 1)).toInt()

    fun skip(n: Int) {
        count -= n
    }

    fun read(n: Int): Long {
        ensure(n)
        val value = (buffer ushr (count - n)) and ((1L shl n) - 1)
        count -= n
        return value
    }
}
