package io.github.yuroyami.archivekodec.archive

/**
 * A test-only writer of cabinets with one Quantum folder, since no installed tool writes
 * Quantum. It follows Matthew Russotto's description of the format: a greedy matcher reaching
 * back up to the window, the same adaptive models the decoder keeps, and a 16-bit arithmetic
 * coder with bit-plus-follow. Each 32 KiB frame is one data block: the coder restarts there and
 * is flushed at its end, and raw extra bits sit in the stream where a decoder, 16 code bits
 * ahead of the coder, reads them. cabextract decodes what it writes.
 */
internal class QuantumCabinet(private val windowBits: Int = 16) {
    private val window = 1 shl windowBits

    private val selector = Model(0, 7)
    private val literals = Array(4) { Model(64 * it, 64) }
    private val short = Model(0, minOf(2 * windowBits, 24))
    private val medium = Model(0, minOf(2 * windowBits, 36))
    private val long = Model(0, 2 * windowBits)
    private val longLength = Model(0, 27)

    private val history = ByteArray(window + FRAME)
    private var held = 0
    private var position = 0L
    private val heads = LongArray(1 shl 16) { -1 }
    private var headBase = 0L

    /** The adaptive model, as the decoder keeps it: ranks of symbols with cumulative frequencies. */
    private class Model(first: Int, val entries: Int) {
        val symbols = IntArray(entries + 1) { first + it }
        val cumulative = IntArray(entries + 1) { entries - it }
        private var rescales = 4

        fun rankOf(symbol: Int): Int = (0 until entries).first { symbols[it] == symbol }

        fun update(rank: Int) {
            for (k in 0..rank) cumulative[k] += 8
            if (cumulative[0] <= 3800) return
            if (--rescales != 0) {
                for (k in entries - 1 downTo 0) {
                    cumulative[k] = cumulative[k] ushr 1
                    if (cumulative[k] <= cumulative[k + 1]) cumulative[k] = cumulative[k + 1] + 1
                }
                return
            }
            rescales = 50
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

    /** One frame's arithmetic coder: its code bits, and the raw fields placed between them. */
    private class Coder {
        private var low = 0
        private var high = 0xFFFF
        private var follow = 0
        private var shifts = 0
        private val code = Bits()
        private val raws = ArrayList<IntArray>()

        fun encode(model: Model, symbol: Int) {
            val rank = model.rankOf(symbol)
            val total = model.cumulative[0]
            val range = high - low + 1
            high = low + model.cumulative[rank] * range / total - 1
            low += model.cumulative[rank + 1] * range / total
            model.update(rank)
            while (true) {
                if ((low xor high) and 0x8000 == 0) {
                    val bit = low ushr 15
                    code.put(bit)
                    repeat(follow) { code.put(bit xor 1) }
                    follow = 0
                } else if (low and 0x4000 != 0 && high and 0x4000 == 0) {
                    follow++
                    low = low and 0x3FFF
                    high = high or 0x4000
                } else {
                    break
                }
                low = (low shl 1) and 0xFFFF
                high = ((high shl 1) or 1) and 0xFFFF
                shifts++
            }
        }

        /** Raw bits go where the decoder is: 16 code bits ahead of the coder's shifts. */
        fun raw(value: Int, width: Int) {
            if (width > 0) raws += intArrayOf(16 + shifts, value, width)
        }

        /** Flush: a code inside the final interval whatever follows, then the decoder's lookahead in zeros. */
        fun finish(): ByteArray {
            val bit = if (low < 0x4000) 0 else 1
            code.put(bit)
            repeat(follow + 1) { code.put(bit xor 1) }
            while (code.size < 16 + shifts) code.put(0)
            val out = Bits()
            var next = 0
            for (raw in raws) {
                while (next < raw[0]) out.put(code[next++])
                for (b in raw[2] - 1 downTo 0) out.put(raw[1] ushr b and 1)
            }
            while (next < code.size) out.put(code[next++])
            return out.bytes()
        }
    }

    /** Bits, most significant first in each byte. */
    private class Bits {
        private var data = ByteArray(4096)
        var size = 0
            private set

        fun put(bit: Int) {
            if (size shr 3 >= data.size) data = data.copyOf(data.size * 2)
            if (bit != 0) data[size shr 3] = (data[size shr 3].toInt() or (0x80 ushr (size and 7))).toByte()
            size++
        }

        operator fun get(i: Int): Int = (data[i shr 3].toInt() ushr (7 - (i and 7))) and 1

        fun bytes(): ByteArray = data.copyOf((size + 7) shr 3)
    }

    /** Compress the next frame, `data[0, length)` (32 KiB but for the last), to its data block's bytes. */
    fun frame(data: ByteArray, length: Int): ByteArray {
        if (held + length > history.size) {
            val drop = held - window
            history.copyInto(history, 0, drop, held)
            held = window
            headBase += drop
        }
        data.copyInto(history, held, 0, length)
        val coder = Coder()
        val end = held + length
        var at = held
        while (at < end) {
            val (run, offset) = match(at, end)
            val slot = slotOf(offset - 1)
            val kind = when {
                run >= 5 && slot < long.entries -> 6
                run == 4 && slot < medium.entries -> 5
                run == 3 && slot < short.entries -> 4
                else -> -1
            }
            if (kind < 0) {
                val byte = history[at].toInt() and 0xFF
                coder.encode(selector, byte ushr 6)
                coder.encode(literals[byte ushr 6], byte)
                remember(at++)
                continue
            }
            coder.encode(selector, kind)
            when (kind) {
                4 -> coder.encode(short, slot)
                5 -> coder.encode(medium, slot)
                else -> {
                    val lengthSlot = (26 downTo 0).first { LENGTH_BASE[it] <= run - 5 }
                    coder.encode(longLength, lengthSlot)
                    coder.raw(run - 5 - LENGTH_BASE[lengthSlot], LENGTH_EXTRA[lengthSlot])
                    coder.encode(long, slot)
                }
            }
            coder.raw(offset - 1 - POSITION_BASE[slot], POSITION_EXTRA[slot])
            repeat(run) { remember(at++) }
        }
        held = end
        position += length
        return coder.finish()
    }

    private fun slotOf(value: Int): Int = if (value < 0) 99 else (41 downTo 0).first { POSITION_BASE[it] <= value }

    private fun hash(at: Int): Int =
        ((history[at].toInt() and 0xFF) * 506832829 + (history[at + 1].toInt() and 0xFF) * 2654435 + (history[at + 2].toInt() and 0xFF) * 40503 ushr 7) and 0xFFFF

    private fun remember(at: Int) {
        if (at + 3 <= history.size) heads[hash(at)] = headBase + at
    }

    /** The match at [at] from the last place its first 3 bytes were seen, ending by [end]: (length, offset). */
    private fun match(at: Int, end: Int): Pair<Int, Int> {
        if (at + 3 > end) return 0 to 0
        val candidate = heads[hash(at)] - headBase
        if (candidate < 0) return 0 to 0
        val offset = (at - candidate).toInt()
        if (offset <= 0 || offset > window) return 0 to 0
        var length = 0
        while (length < 259 && at + length < end && history[at + length] == history[candidate.toInt() + length]) length++
        return length to offset
    }

    companion object {
        const val FRAME = 32768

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

        /**
         * Write a cabinet whose one Quantum folder, with a 2^[windowBits] window, holds [files]
         * (name and size) end to end, their bytes read through [read] (fill `[0, n)` of the
         * array), to [write]. The total cabinet size at offset 8 is left zero; [build] patches it.
         */
        fun write(files: List<Pair<String, Long>>, windowBits: Int, read: (ByteArray, Int) -> Unit, write: (ByteArray) -> Unit) {
            val total = files.sumOf { it.second }
            val frames = ((total + FRAME - 1) / FRAME).toInt()
            require(frames <= 0xFFFF) { "too many frames for one folder" }
            val names = files.map { it.first.encodeToByteArray() }
            val filesOffset = 36 + 8
            val dataOffset = filesOffset + names.sumOf { 16 + it.size + 1 }
            val head = ByteArray(dataOffset)
            fun u16(at: Int, value: Int) { head[at] = value.toByte(); head[at + 1] = (value ushr 8).toByte() }
            fun u32(at: Int, value: Long) { u16(at, (value and 0xFFFF).toInt()); u16(at + 2, (value ushr 16 and 0xFFFF).toInt()) }
            "MSCF".encodeToByteArray().copyInto(head)
            u32(16, filesOffset.toLong())
            head[24] = 3; head[25] = 1
            u16(26, 1); u16(28, files.size)
            // Type 2 is Quantum; bits 4 to 7 hold a compression level, which decoders ignore.
            u32(36, dataOffset.toLong()); u16(40, frames); u16(42, 2 or (4 shl 4) or (windowBits shl 8))
            var at = filesOffset
            var offset = 0L
            for ((k, file) in files.withIndex()) {
                u32(at, file.second); u32(at + 4, offset); u16(at + 8, 0); u16(at + 10, 0x21); u16(at + 12, 0); u16(at + 14, 0x20)
                names[k].copyInto(head, at + 16)
                at += 16 + names[k].size + 1
                offset += file.second
            }
            write(head)
            val writer = QuantumCabinet(windowBits)
            val frame = ByteArray(FRAME)
            var left = total
            while (left > 0) {
                val n = minOf(left, FRAME.toLong()).toInt()
                read(frame, n)
                val packed = writer.frame(frame, n)
                require(packed.size <= FRAME + 6144) { "a frame packed to ${packed.size} bytes" }
                write(byteArrayOf(0, 0, 0, 0, packed.size.toByte(), (packed.size ushr 8).toByte(), n.toByte(), (n ushr 8).toByte()))
                write(packed)
                left -= n
            }
        }

        /** A cabinet with [files] in one Quantum folder, in memory. */
        fun build(files: List<Pair<String, ByteArray>>, windowBits: Int = 16): ByteArray {
            val all = ByteArray(files.sumOf { it.second.size })
            var at = 0
            for ((_, bytes) in files) { bytes.copyInto(all, at); at += bytes.size }
            var from = 0
            val out = ArrayList<ByteArray>()
            write(files.map { it.first to it.second.size.toLong() }, windowBits, { into, n -> all.copyInto(into, 0, from, from + n); from += n }) { out += it }
            val cab = ByteArray(out.sumOf { it.size })
            at = 0
            for (piece in out) { piece.copyInto(cab, at); at += piece.size }
            for (k in 0 until 4) cab[8 + k] = (cab.size ushr (8 * k)).toByte()
            return cab
        }
    }
}
