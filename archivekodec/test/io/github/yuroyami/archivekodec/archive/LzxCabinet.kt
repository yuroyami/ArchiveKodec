package io.github.yuroyami.archivekodec.archive

/**
 * A test-only writer of cabinets with one LZX folder, since no free tool writes LZX cabinets.
 * Each 32 KiB frame is one verbatim block with fixed complete codes and one data block; a
 * greedy matcher reaches back across frames up to the window, so a folder larger than its
 * window exercises a decoder's sliding window. E8 translation is applied forward, as a
 * compressor does, so decoding gives the input back.
 */
internal class LzxCabinet(private val windowBits: Int = 15, private val e8Size: Int = E8_SIZE) {
    private val window = 1 shl windowBits
    private val slots = when (windowBits) { 15 -> 30; 16 -> 32; 17 -> 34; 18 -> 36; 19 -> 38; 20 -> 42; else -> 50 }
    private val mainCodes = Code(256 + 8 * slots)
    private val lengthCodes = Code(249)
    private val pretree = Code(20)

    private val history = ByteArray(window + FRAME)
    private var held = 0
    private var position = 0L
    private val heads = IntArray(1 shl 16) { -1 }
    private var headBase = 0L
    private var firstFrame = true
    private var firstBlock = true

    /** Compress the next frame, `data[0, length)` (32 KiB but for the last), to its data block's bytes. */
    fun frame(data: ByteArray, length: Int): ByteArray {
        val frame = data.copyOf(length)
        if (e8Size != 0 && position / FRAME < 32768) e8Forward(frame, position.toInt())
        if (held + length > history.size) {
            val drop = held - window
            history.copyInto(history, 0, drop, held)
            held = window
            headBase += drop
        }
        frame.copyInto(history, held)
        val bits = Bits()
        if (firstFrame) {
            if (e8Size != 0) { bits.put(1, 1); bits.put(e8Size ushr 16, 16); bits.put(e8Size and 0xFFFF, 16) } else bits.put(0, 1)
            firstFrame = false
        }
        bits.put(1, 3) // verbatim
        bits.put(length ushr 8, 16); bits.put(length and 0xFF, 8)
        val change = if (firstBlock) { z: Int -> (17 - z) % 17 } else { _: Int -> 0 }
        firstBlock = false
        lengths(bits, mainCodes, 0, 256, change)
        lengths(bits, mainCodes, 256, mainCodes.lengths.size, change)
        lengths(bits, lengthCodes, 0, 249, change)
        val start = held
        val end = held + length
        var at = start
        while (at < end) {
            val (run, distance) = match(at, end)
            if (run < 3) {
                mainCodes.put(bits, history[at].toInt() and 0xFF)
                remember(at)
                at++
                continue
            }
            val header = minOf(run - 2, 7)
            val slot = if (distance == 1) 3 else (4 until slots).first { distance < BASE[it] - 2 + (1 shl EXTRA[it]) }
            mainCodes.put(bits, 256 + (slot shl 3 or header))
            if (header == 7) lengthCodes.put(bits, run - 9)
            if (slot > 3) bits.put(distance - (BASE[slot] - 2), EXTRA[slot])
            repeat(run) { remember(at++) }
        }
        held = end
        position += length
        return bits.finish()
    }

    private fun lengths(bits: Bits, code: Code, from: Int, to: Int, change: (Int) -> Int) {
        for (length in pretree.lengths) bits.put(length, 4)
        for (x in from until to) pretree.put(bits, change(code.lengths[x]))
    }

    private fun hash(at: Int): Int =
        ((history[at].toInt() and 0xFF) * 506832829 + (history[at + 1].toInt() and 0xFF) * 2654435 + (history[at + 2].toInt() and 0xFF) * 40503 ushr 7) and 0xFFFF

    private fun remember(at: Int) {
        if (at + 3 <= history.size) heads[hash(at)] = (headBase + at).toInt()
    }

    private fun match(at: Int, end: Int): Pair<Int, Int> {
        if (at + 3 > end) return 0 to 0
        val candidate = heads[hash(at)] - headBase
        if (candidate < 0) return 0 to 0
        val offset = (at - candidate).toInt()
        if (offset <= 0 || offset > window - 3) return 0 to 0
        var length = 0
        while (length < 257 && at + length < end && history[at + length] == history[candidate.toInt() + length]) length++
        return length to offset
    }

    /** A complete code over [size] symbols of two lengths, as flat as can be. */
    private class Code(size: Int) {
        val lengths = IntArray(size)
        private val codes = IntArray(size)

        init {
            var short = 0
            while (2 shl short <= size) short++
            val shorter = (2 shl short) - size
            for (s in 0 until size) lengths[s] = if (s < shorter) short else short + 1
            var code = 0
            var previous = lengths[0]
            for (s in 0 until size) {
                if (lengths[s] != previous) { code = code shl 1; previous = lengths[s] }
                codes[s] = code++
            }
        }

        fun put(bits: Bits, symbol: Int) = bits.put(codes[symbol], lengths[symbol])
    }

    /** Bits most significant first in little-endian 16-bit words. */
    private class Bits {
        private var out = ByteArray(1024)
        private var size = 0
        private var word = 0
        private var count = 0

        fun put(value: Int, width: Int) {
            for (b in width - 1 downTo 0) {
                word = word shl 1 or (value ushr b and 1)
                if (++count == 16) {
                    if (size + 2 > out.size) out = out.copyOf(out.size * 2)
                    out[size++] = word.toByte(); out[size++] = (word ushr 8).toByte()
                    word = 0; count = 0
                }
            }
        }

        fun finish(): ByteArray {
            if (count > 0) put(0, 16 - count)
            return out.copyOf(size)
        }
    }

    /** Relative `E8` call operands in a frame starting at [base] turned absolute, the inverse of a decoder's. */
    private fun e8Forward(data: ByteArray, base: Int) {
        if (data.size <= 10) return
        var i = 0
        while (i < data.size - 10) {
            if (data[i] != 0xE8.toByte()) { i++; continue }
            val current = base + i
            val relative = (data[i + 1].toInt() and 0xFF) or ((data[i + 2].toInt() and 0xFF) shl 8) or
                ((data[i + 3].toInt() and 0xFF) shl 16) or (data[i + 4].toInt() shl 24)
            val absolute = when {
                relative >= -current && relative < e8Size - current -> relative + current
                relative >= e8Size - current && relative < e8Size -> relative - e8Size
                else -> relative
            }
            data[i + 1] = absolute.toByte(); data[i + 2] = (absolute ushr 8).toByte()
            data[i + 3] = (absolute ushr 16).toByte(); data[i + 4] = (absolute ushr 24).toByte()
            i += 5
        }
    }

    companion object {
        const val FRAME = 32768
        const val E8_SIZE = 12_000_000

        private val EXTRA = IntArray(52).also {
            var j = 0
            for (i in 0 until 52 step 2) {
                it[i] = j; it[i + 1] = j
                if (i != 0 && j < 17) j++
            }
        }
        private val BASE = IntArray(52).also {
            var j = 0
            for (i in 0 until 52) { it[i] = j; j += 1 shl EXTRA[i] }
        }

        /**
         * Write a cabinet whose one LZX folder holds [files] (name and size) end to end, their
         * bytes read through [read] (fill `[0, n)` of the array, return n), to [write]. The total
         * cabinet size at offset 8 is left zero: no reader here needs it, and [build] patches it.
         */
        fun write(
            files: List<Pair<String, Long>>, windowBits: Int, e8Size: Int,
            read: (ByteArray, Int) -> Unit, write: (ByteArray) -> Unit,
        ) {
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
            u32(36, dataOffset.toLong()); u16(40, frames); u16(42, 3 or (windowBits shl 8))
            var at = filesOffset
            var offset = 0L
            for ((k, file) in files.withIndex()) {
                u32(at, file.second); u32(at + 4, offset); u16(at + 8, 0); u16(at + 10, 0x21); u16(at + 12, 0); u16(at + 14, 0x20)
                names[k].copyInto(head, at + 16)
                at += 16 + names[k].size + 1
                offset += file.second
            }
            write(head)
            val writer = LzxCabinet(windowBits, e8Size)
            val frame = ByteArray(FRAME)
            var left = total
            while (left > 0) {
                val n = minOf(left, FRAME.toLong()).toInt()
                read(frame, n)
                val packed = writer.frame(frame, n)
                require(packed.size <= 0xFFFF) { "a frame packed to ${packed.size} bytes" }
                write(byteArrayOf(0, 0, 0, 0, packed.size.toByte(), (packed.size ushr 8).toByte(), n.toByte(), (n ushr 8).toByte()))
                write(packed)
                left -= n
            }
        }

        /** A cabinet with [files] in one LZX folder, in memory. */
        fun build(files: List<Pair<String, ByteArray>>, windowBits: Int = 15, e8Size: Int = E8_SIZE): ByteArray {
            val all = ByteArray(files.sumOf { it.second.size })
            var at = 0
            for ((_, bytes) in files) { bytes.copyInto(all, at); at += bytes.size }
            var from = 0
            val out = ArrayList<ByteArray>()
            write(files.map { it.first to it.second.size.toLong() }, windowBits, e8Size, { into, n -> all.copyInto(into, 0, from, from + n); from += n }) { out += it }
            val cab = ByteArray(out.sumOf { it.size })
            at = 0
            for (piece in out) { piece.copyInto(cab, at); at += piece.size }
            for (k in 0 until 4) cab[8 + k] = (cab.size ushr (8 * k)).toByte()
            return cab
        }

        /** Text-like bytes with repeats near and far and `E8` operands, deterministic from [seed]. */
        fun sample(size: Int, seed: Int): ByteArray {
            val words = listOf("lorem ", "ipsum ", "dolor ", "sit ", "amet, ", "consectetur ", "adipiscing ", "elit; ", "\n")
            val out = ByteArray(size)
            var state = seed
            var at = 0
            while (at < size) {
                state = state * 1103515245 + 12345
                val pick = (state ushr 16) and 0x7FFF
                val piece = when {
                    pick % 53 == 0 -> byteArrayOf(0xE8.toByte(), (pick ushr 3).toByte(), (pick ushr 7).toByte(), 0, 0)
                    pick % 31 == 0 && at > 20000 -> out.copyOfRange(at - 20000 + pick % 1000, at - 20000 + pick % 1000 + 40)
                    else -> words[pick % words.size].encodeToByteArray()
                }
                val n = minOf(piece.size, size - at)
                piece.copyInto(out, at, 0, n)
                at += n
            }
            return out
        }
    }
}
