package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.checksum.Crc32

/**
 * A test-only RAR5 compressor, since no free tool writes RAR. It writes the RAR 5.0 format with
 * fixed complete codes and greedy matches that reach back up to the dictionary, across files of
 * a solid stream too, and places delta, E8 and ARM filters at chosen ranges, transforming their
 * input forward so a decoder's filters give it back. It exists to drive a decoder through its
 * window and its held-back filter output, not to compress well.
 */
internal class Rar5Compressed(private val dictionaryBits: Int = 0) {
    private val dictionary = 128 * 1024 shl dictionaryBits
    private val history = ByteArray(dictionary + CHUNK)
    private var held = 0
    private var historyBase = 0L
    private val heads = IntArray(1 shl 16) { -1 }
    private var blocks = 0

    private val main = Code(306)
    private val distance = Code(64)
    private val lowDistance = Code(16)
    private val repeat = Code(44)
    private val level = Code(20)

    /** A filter on a file's range: 0 delta (with [channels]), 1 E8, 2 E8/E9, 3 ARM. */
    class Filter(val start: Long, val length: Int, val type: Int, val channels: Int = 4)

    /**
     * Compress one file of [size] bytes, which [read] gives a chunk at a time (fill `[0, n)`), with
     * [filters] in order and apart, each inside one 256 KiB chunk of the file. [write] hears the
     * packed data.
     */
    fun file(size: Long, filters: List<Filter>, read: (ByteArray, Int) -> Unit, write: (ByteArray) -> Unit) {
        val chunk = ByteArray(CHUNK)
        var done = 0L
        var next = 0
        while (done < size) {
            val n = minOf(size - done, CHUNK.toLong()).toInt()
            read(chunk, n)
            val local = ArrayList<Filter>()
            while (next < filters.size && filters[next].start < done + n) {
                val filter = filters[next++]
                require(filter.start >= done && filter.start + filter.length <= done + n) { "a filter must sit inside one chunk" }
                require(filter.length <= dictionary / 2) { "a filter spans at most half the dictionary" }
                forward(filter, chunk, (filter.start - done).toInt())
                local += filter
            }
            write(block(chunk, n, local, done, last = done + n == size))
            done += n
        }
    }

    private fun block(data: ByteArray, length: Int, filters: List<Filter>, fileOffset: Long, last: Boolean): ByteArray {
        if (held + length > history.size) {
            val drop = held - dictionary
            history.copyInto(history, 0, drop, held)
            held = dictionary
            historyBase += drop
        }
        data.copyInto(history, held, 0, length)
        val bits = Bits()
        val tables = blocks++ % 3 == 0
        if (tables) {
            for (code in listOf(level)) for (l in code.lengths) bits.put(l, 4)
            for (code in listOf(main, distance, lowDistance, repeat)) for (l in code.lengths) level.put(bits, l)
        }
        val start = held
        val end = held + length
        var at = start
        var pending = 0
        while (at < end) {
            // Each filter's record goes out a little before its range starts; no match runs past that point.
            val trigger = if (pending < filters.size) (filters[pending].start - 3 - fileOffset).toInt() + start else end
            if (at >= trigger) {
                val filter = filters[pending++]
                main.put(bits, 256)
                value(bits, (filter.start - (fileOffset + (at - start))).toInt())
                value(bits, filter.length)
                bits.put(filter.type, 3)
                if (filter.type == 0) bits.put(filter.channels - 1, 5)
                continue
            }
            val (run, back) = match(at, minOf(end, maxOf(trigger, at + 1)))
            if (run < 5) {
                main.put(bits, history[at].toInt() and 0xFF)
                remember(at++)
                continue
            }
            var stored = run
            if (back > 0x100) { stored--; if (back > 0x2000) { stored--; if (back > 0x40000) stored-- } }
            putLength(bits, stored, main, 262)
            val d = back - 1L
            if (d < 4) {
                distance.put(bits, d.toInt())
            } else {
                var slot = 4
                while (true) {
                    val extra = slot / 2 - 1
                    val base = (2L or (slot and 1).toLong()) shl extra
                    if (d < base + (1L shl extra)) {
                        distance.put(bits, slot)
                        val rest = d - base
                        if (extra >= 4) {
                            if (extra > 4) bits.put((rest ushr 4).toInt(), extra - 4)
                            lowDistance.put(bits, (rest and 15).toInt())
                        } else {
                            bits.put(rest.toInt(), extra)
                        }
                        break
                    }
                    slot++
                }
            }
            repeat(run) { remember(at++) }
        }
        held = end
        val payload = bits.finish()
        val bitsInLast = bits.bitsInLast
        val size = payload.size
        val sizeBytes = if (size < 0x100) 1 else if (size < 0x10000) 2 else 3
        var flags = ((sizeBytes - 1) shl 3) or (bitsInLast - 1)
        if (tables) flags = flags or 0x80
        if (last) flags = flags or 0x40
        var check = 0x5A xor flags
        for (k in 0 until 3) check = check xor ((size ushr (8 * k)) and 0xFF)
        val header = ByteArray(2 + sizeBytes)
        header[0] = flags.toByte(); header[1] = check.toByte()
        for (k in 0 until sizeBytes) header[2 + k] = (size ushr (8 * k)).toByte()
        return header + payload
    }

    private fun putLength(bits: Bits, length: Int, code: Code, first: Int) {
        if (length < 10) { code.put(bits, first + length - 2); return }
        var slot = 8
        while (true) {
            val extra = slot / 4 - 1
            val base = 2 + ((4 or (slot and 3)) shl extra)
            if (length < base + (1 shl extra)) {
                code.put(bits, first + slot)
                bits.put(length - base, extra)
                return
            }
            slot++
        }
    }

    private fun value(bits: Bits, value: Int) {
        val bytes = if (value < 0x100) 1 else if (value < 0x10000) 2 else if (value < 0x1000000) 3 else 4
        bits.put(bytes - 1, 2)
        for (k in 0 until bytes) bits.put((value ushr (8 * k)) and 0xFF, 8)
    }

    private fun hash(at: Int): Int =
        ((history[at].toInt() and 0xFF) * 506832829 + (history[at + 1].toInt() and 0xFF) * 2654435 + (history[at + 2].toInt() and 0xFF) * 40503 +
            (history[at + 3].toInt() and 0xFF) ushr 7) and 0xFFFF

    private fun remember(at: Int) {
        if (at + 4 <= history.size) heads[hash(at)] = (historyBase + at).toInt()
    }

    private fun match(at: Int, end: Int): Pair<Int, Int> {
        if (at + 4 > end) return 0 to 0
        val candidate = heads[hash(at)] - historyBase
        if (candidate < 0) return 0 to 0
        val back = (at - candidate).toInt()
        if (back <= 0 || back > dictionary) return 0 to 0
        var length = 0
        while (length < 1000 && at + length < end && history[at + length] == history[candidate.toInt() + length]) length++
        return length to back
    }

    /** Turn a filter's range of [data] at [at] into what the decoder's filter turns back. */
    private fun forward(filter: Filter, data: ByteArray, at: Int) {
        val n = filter.length
        when (filter.type) {
            0 -> {
                val raw = ByteArray(n)
                var out = 0
                for (channel in 0 until filter.channels) {
                    var previous = 0
                    var target = channel
                    while (target < n) {
                        val value = data[at + target].toInt() and 0xFF
                        raw[out++] = (previous - value).toByte()
                        previous = value
                        target += filter.channels
                    }
                }
                raw.copyInto(data, at)
            }
            1, 2 -> {
                var i = 0
                while (i < n - 4) {
                    val b = data[at + i++].toInt() and 0xFF
                    if (b == 0xE8 || (filter.type == 2 && b == 0xE9)) {
                        val offset = ((i + filter.start) % E8_FILE_SIZE).toInt()
                        val relative = le32(data, at + i)
                        val address = when {
                            relative >= -offset && relative < E8_FILE_SIZE - offset -> relative + offset
                            relative >= E8_FILE_SIZE - offset && relative < E8_FILE_SIZE -> relative - E8_FILE_SIZE
                            else -> relative
                        }
                        putLe32(data, at + i, address)
                        i += 4
                    }
                }
            }
            else -> {
                var i = 0
                while (i < n - 3) {
                    if (data[at + i + 3].toInt() and 0xFF == 0xEB) {
                        val target = le32(data, at + i) and 0x00FFFFFF
                        val stored = (target + ((i + filter.start) / 4).toInt()) and 0x00FFFFFF
                        putLe32(data, at + i, stored or 0xEB000000.toInt())
                    }
                    i += 4
                }
            }
        }
    }

    /** A complete code of two lengths over [size] symbols. */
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

    /** Bits most significant first, byte by byte. */
    private class Bits {
        private var out = ByteArray(1024)
        private var size = 0
        private var current = 0
        private var count = 0
        var bitsInLast = 8
            private set

        fun put(value: Int, width: Int) {
            for (b in width - 1 downTo 0) {
                current = current shl 1 or (value ushr b and 1)
                if (++count == 8) {
                    if (size == out.size) out = out.copyOf(out.size * 2)
                    out[size++] = current.toByte()
                    current = 0; count = 0
                }
            }
        }

        fun finish(): ByteArray {
            if (count > 0) {
                bitsInLast = count
                put(0, 8 - count)
            } else {
                bitsInLast = 8
            }
            return out.copyOf(size)
        }
    }

    companion object {
        const val CHUNK = 1 shl 18
        private const val E8_FILE_SIZE = 0x1000000

        private fun le32(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or (b[at + 3].toInt() shl 24)

        private fun putLe32(b: ByteArray, at: Int, v: Int) {
            b[at] = v.toByte(); b[at + 1] = (v ushr 8).toByte(); b[at + 2] = (v ushr 16).toByte(); b[at + 3] = (v ushr 24).toByte()
        }

        private fun vint(value: Long): ByteArray {
            val out = ArrayList<Byte>()
            var v = value
            while (true) {
                val b = (v and 0x7F).toInt()
                v = v ushr 7
                if (v == 0L) { out += b.toByte(); return out.toByteArray() }
                out += (b or 0x80).toByte()
            }
        }

        private fun le32(value: Long) = ByteArray(4) { (value ushr (8 * it)).toByte() }

        private fun block(body: ByteArray): ByteArray {
            val sized = vint(body.size.toLong()) + body
            return le32(Crc32().apply { update(sized, 0, sized.size) }.value()) + sized
        }

        /** The archive signature and main header; [solid] marks the archive solid. */
        fun start(solid: Boolean): ByteArray =
            byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00) + block(vint(1) + vint(0) + vint(if (solid) 4 else 0))

        /** The header of a compressed file of [size] bytes with CRC-32 [crc] and [packed] bytes of data. */
        fun fileHeader(name: String, size: Long, crc: Long, packed: Long, dictionaryBits: Int, solid: Boolean): ByteArray {
            val raw = name.encodeToByteArray()
            val compression = (3L shl 7) or (dictionaryBits.toLong() shl 10) or (if (solid) 0x40L else 0L)
            return block(vint(2) + vint(2) + vint(packed) + vint(4) + vint(size) + vint(0x1A4) + le32(crc) + vint(compression) + vint(1) +
                vint(raw.size.toLong()) + raw)
        }

        /** The end of archive header. */
        fun end(): ByteArray = block(vint(5) + vint(0) + vint(0))

        /**
         * An archive of [files], each compressed with its filters; with [solid] they share one
         * stream, so matches reach into earlier files.
         */
        fun build(files: List<Triple<String, ByteArray, List<Filter>>>, dictionaryBits: Int = 0, solid: Boolean = false): ByteArray {
            val out = ArrayList<ByteArray>()
            out += start(solid)
            var shared: Rar5Compressed? = null
            for ((k, file) in files.withIndex()) {
                val (name, data, filters) = file
                val compressor = if (solid) (shared ?: Rar5Compressed(dictionaryBits).also { shared = it }) else Rar5Compressed(dictionaryBits)
                val packed = ArrayList<ByteArray>()
                var from = 0
                compressor.file(data.size.toLong(), filters, { into, n -> data.copyInto(into, 0, from, from + n); from += n }) { packed += it }
                val bytes = packed.fold(ByteArray(0)) { a, b -> a + b }
                out += fileHeader(name, data.size.toLong(), Crc32.of(data), bytes.size.toLong(), dictionaryBits, solid && k > 0)
                out += bytes
            }
            out += end()
            return out.fold(ByteArray(0)) { a, b -> a + b }
        }
    }
}
