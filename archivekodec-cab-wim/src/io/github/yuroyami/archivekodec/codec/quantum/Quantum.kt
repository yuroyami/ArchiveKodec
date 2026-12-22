package io.github.yuroyami.archivekodec.codec.quantum

import io.github.yuroyami.archivekodec.util.copyMatch
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink

/**
 * Quantum decoder, as used by Microsoft cabinets. Quantum (David Stafford, Cinematronics) is an
 * LZ77 compressor over a 2^10 to 2^21 byte window whose symbols are coded with a 16-bit
 * arithmetic coder driven by adaptive frequency models: a selector picks one of four literal
 * models (64 byte values each) or one of three match kinds (3 bytes, 4 bytes, or 5 to 259
 * bytes), and a match's position and length slots carry raw extra bits read from the same
 * bit stream, most significant first.
 *
 * Written from Matthew Russotto's description of the format
 * (http://www.russotto.net/quantumcomp.html). libmspack's `qtmd.c` (LGPL-2.1) was read as a
 * description only, for the cabinet framing; no code was taken from it.
 *
 * In a cabinet each data block holds one 32 KiB frame: the arithmetic coder starts afresh
 * at each block and no match crosses a frame, while the models and the window carry on
 * through the folder. Memory is the window, a frame and the models.
 */
internal class Quantum private constructor(windowBits: Int) {
    private val window = 1 shl windowBits

    private val selector = Model(0, 7)
    private val literals = Array(4) { Model(64 * it, 64) }
    private val short = Model(0, minOf(2 * windowBits, 24))
    private val medium = Model(0, minOf(2 * windowBits, 36))
    private val long = Model(0, 2 * windowBits)
    private val longLength = Model(0, 27)

    // The arithmetic coder: the interval [low, high] and the code value, all 16 bits.
    private var low = 0
    private var high = 0
    private var code = 0

    // The current data block, read a byte at a time.
    private var input = ByteArray(0)
    private var position = 0
    private var bitBuffer = 0
    private var bitCount = 0
    private var blockIndex = 0

    /**
     * One adaptive model: `symbols[k]` at rank k, `cumulative[k]` the total frequency of ranks k
     * and above, so `cumulative[0]` is the model's total and `cumulative[entries]` stays 0.
     */
    private class Model(first: Int, val entries: Int) {
        val symbols = IntArray(entries + 1) { first + it }
        val cumulative = IntArray(entries + 1) { entries - it }
        var rescales = 4

        /** Give rank [rank] eight more, and rescale once the total passes 3800. */
        fun update(rank: Int) {
            for (k in 0..rank) cumulative[k] += 8
            if (cumulative[0] <= 3800) return
            if (--rescales != 0) {
                // Halve the cumulative frequencies, keeping every frequency at least 1.
                for (k in entries - 1 downTo 0) {
                    cumulative[k] = cumulative[k] ushr 1
                    if (cumulative[k] <= cumulative[k + 1]) cumulative[k] = cumulative[k + 1] + 1
                }
                return
            }
            rescales = 50
            // Halve the frequencies, rounding up, then order the ranks by frequency with the
            // format's exchange sort (not stable: its order of swaps is part of the format).
            for (k in 0 until entries) cumulative[k] = (cumulative[k] - cumulative[k + 1] + 1) ushr 1
            for (i in 0 until entries - 1) {
                for (j in i + 1 until entries) {
                    if (cumulative[i] < cumulative[j]) {
                        val f = cumulative[i]; cumulative[i] = cumulative[j]; cumulative[j] = f
                        val s = symbols[i]; symbols[i] = symbols[j]; symbols[j] = s
                    }
                }
            }
            for (k in entries - 1 downTo 0) cumulative[k] += cumulative[k + 1]
        }
    }

    private fun fail(message: String): Nothing = throw ArchiveFormatException("Quantum: data block $blockIndex: $message")

    /** The next input byte; past the block's end, the 0xFF trailer cabextract appends and then zeros, briefly. */
    private fun nextByte(): Int {
        val at = position++
        return when {
            at < input.size -> input[at].toInt() and 0xFF
            at == input.size -> 0xFF
            at < input.size + OVERRUN -> 0
            else -> fail("the coded data runs past the end of the block")
        }
    }

    private fun bits(count: Int): Int {
        if (count == 0) return 0
        while (bitCount < count) {
            bitBuffer = (bitBuffer shl 8) or nextByte()
            bitCount += 8
        }
        bitCount -= count
        return (bitBuffer ushr bitCount) and ((1 shl count) - 1)
    }

    /** Start the arithmetic coder on data block [block]. */
    private fun start(block: ByteArray, index: Int) {
        input = block
        position = 0
        bitBuffer = 0
        bitCount = 0
        blockIndex = index
        low = 0
        high = 0xFFFF
        code = bits(16)
    }

    /** Decode one symbol with [model]. Every input decodes to some symbol: only the matches are checked. */
    private fun symbol(model: Model): Int {
        val cumulative = model.cumulative
        val total = cumulative[0]
        val range = high - low + 1
        // low <= high always holds and the range stays above 2^14, so the slots never vanish;
        // the code value may lie outside the interval in damaged data, and then picks rank 0.
        val target = (((code - low + 1) * total - 1).toUInt() / range.toUInt()).toInt() and 0xFFFF
        var rank = 1
        while (rank < model.entries && cumulative[rank] > target) rank++
        rank--
        val symbol = model.symbols[rank]
        high = low + cumulative[rank] * range / total - 1
        low += cumulative[rank + 1] * range / total
        model.update(rank)
        while (true) {
            if ((low xor high) and 0x8000 != 0) {
                // Underflow: the interval straddles the middle closely; widen it about the middle.
                if (low and 0x4000 == 0 || high and 0x4000 != 0) break
                code = code xor 0x4000
                low = low and 0x3FFF
                high = high or 0x4000
            }
            low = (low shl 1) and 0xFFFF
            high = ((high shl 1) or 1) and 0xFFFF
            code = ((code shl 1) or bits(1)) and 0xFFFF
        }
        return symbol
    }

    /**
     * Decode one frame into `out[at, at + length)`; [produced] bytes of the folder come before
     * it, and the window bytes before [at] in [out] hold their tail. A short last frame may end
     * in a match that runs on past [length] (within 32 KiB, as cabextract allows): [out] has
     * room for it after the frame, and the excess is not output.
     */
    private fun frame(out: ByteArray, at: Int, length: Int, produced: Long) {
        var i = at
        val end = at + length
        val frameEnd = at + FRAME
        while (i < end) {
            val kind = symbol(selector)
            if (kind < 4) {
                out[i++] = symbol(literals[kind]).toByte()
                continue
            }
            val matchLength: Int
            val slot: Int
            when (kind) {
                4 -> { slot = symbol(short); matchLength = 3 }
                5 -> { slot = symbol(medium); matchLength = 4 }
                else -> {
                    val lengthSlot = symbol(longLength)
                    matchLength = LENGTH_BASE[lengthSlot] + bits(LENGTH_EXTRA[lengthSlot]) + 5
                    slot = symbol(long)
                }
            }
            val offset = POSITION_BASE[slot] + bits(POSITION_EXTRA[slot]) + 1
            val back = produced + (i - at)
            if (offset > back) fail("a match reaches $offset bytes back, before the start of the folder")
            if (offset > window) fail("a match reaches $offset bytes back, beyond the $window byte window")
            if (matchLength > frameEnd - i) fail("a match of $matchLength bytes crosses the end of its frame")
            copyMatch(out, i, offset, matchLength)
            i += matchLength
        }
    }

    internal companion object {
        /** The output of one data block, the unit no match crosses. */
        const val FRAME = 32768

        /** Bytes a frame may read past its block's end (the trailer byte and zeros) before failing. */
        private const val OVERRUN = 8

        private val POSITION_EXTRA = IntArray(42) { if (it < 2) 0 else (it - 2) ushr 1 }
        private val POSITION_BASE = IntArray(42).also {
            var base = 0
            for (k in 0 until 42) { it[k] = base; base += 1 shl POSITION_EXTRA[k] }
        }
        private val LENGTH_EXTRA = IntArray(27) { if (it == 26) 0 else (if (it < 2) 0 else it - 2) ushr 2 }
        private val LENGTH_BASE = IntArray(27).also {
            var base = 0
            for (k in 0 until 26) { it[k] = base; base += 1 shl LENGTH_EXTRA[k] }
            it[26] = 254
        }

        /** Room after a short last frame for a match that runs past its end. */
        private const val MATCH_SLACK = 259

        /**
         * Decoder memory for a 2^[windowBits] window: twice the window, a frame with its match slack,
         * a data block of up to 64 KiB, and the models with room to spare.
         */
        fun memory(windowBits: Int): Long = (2L shl windowBits) + 3L * FRAME + 4096

        /**
         * Decode a cabinet folder to [sink], a data block (one frame) at a time, stopping after
         * the frame that reaches [wanted] bytes. [sizes] are the blocks' expanded sizes, and
         * [next] gives the blocks in order. Every block but the last expands to 32 KiB.
         */
        fun decodeCabinet(windowBits: Int, sizes: IntArray, wanted: Long, next: () -> ByteArray, sink: ByteSink) {
            if (windowBits !in 10..21) throw ArchiveFormatException("Quantum: window of 2^$windowBits bytes is not 2^10 to 2^21")
            val quantum = Quantum(windowBits)
            val window = 1 shl windowBits
            var length = 0L
            var frames = 0
            while (frames < sizes.size && length < wanted) length += sizes[frames++]
            // A folder that fits beside its window is decoded in place; a longer one slides,
            // keeping the window behind the frame being decoded, about once for each window of output.
            val room = window + maxOf(window, FRAME)
            val sliding = length > room
            val capacity = if (sliding) room else length.toInt()
            val out = ByteArray(capacity + MATCH_SLACK)
            var at = 0
            var produced = 0L
            for (k in 0 until frames) {
                val size = sizes[k]
                if (size > FRAME || (size != FRAME && k != sizes.size - 1)) {
                    throw ArchiveFormatException("Quantum: data block $k expands to $size bytes; only the last may differ from $FRAME")
                }
                if (at + size > capacity) {
                    out.copyInto(out, 0, at - window, at)
                    at = window
                }
                quantum.start(next(), k)
                quantum.frame(out, at, size, produced)
                sink.write(out, at, size)
                at += size
                produced += size
            }
        }
    }
}
