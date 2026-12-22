package io.github.yuroyami.archivekodec.codec.rar

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.MsbPrefixTable

/**
 * RAR 5.0 decompressor (all methods; they differ only in how hard the encoder searched).
 * Data is a series of blocks, each with a small header, optional new prefix codes and an
 * LZ stream of literals, matches, repeated distances and filter definitions, read most
 * significant bit first. Delta, x86 (E8, E8/E9) and ARM filters run on the decoded file.
 *
 * One unpacker holds a solid stream: the window, codes, distance cache and last length carry
 * from one file to the next. [windowSize] must be a power of two at least the dictionary
 * size the stream may use, or the whole stream's size if that is smaller; [dictionary] is
 * the declared dictionary size, which bounds filter lengths.
 *
 * Input comes in pieces and output leaves from the window: bytes go out once no pending filter
 * covers them, a filter's range once it is whole and filtered. A filter spans at most half the
 * dictionary, so the held-back output always fits the window.
 */
internal class Rar5Unpacker(private val windowSize: Int, private val dictionary: Long) : RarDecoder {
    private val window = ByteArray(windowSize)
    private val mask = windowSize - 1
    private var written = 0L

    private val main = Code(MAIN_SYMBOLS)
    private val distance = Code(DISTANCE_SYMBOLS)
    private val lowDistance = Code(LOW_DISTANCE_SYMBOLS)
    private val repeat = Code(REPEAT_SYMBOLS)
    private var tablesRead = false
    private var end = 0L
    private val distances = LongArray(4)
    private var lastLength = 0

    // ---- Bits: most significant first, over the member's data from its start ----

    private var input = rarBits({ null }, 0)

    private fun fail(message: String): Nothing = input.fail(message)

    private fun bits(count: Int): Int = input.read(count)

    /** A prefix code decoded the way RAR does: bits that no code has count as symbol 0 of 15 bits. */
    private inner class Code(private val size: Int) {
        val lengths = IntArray(size)
        private val table = MsbPrefixTable(size, 15, if (size == MAIN_SYMBOLS) 10 else 7)

        fun build(name: String) {
            if (table.build(lengths) < 0) fail("$name code is oversubscribed")
        }

        fun decode(): Int {
            val entry = table.find(input.window())
            if (entry < 0) {
                input.drop(15)
                return 0
            }
            input.drop(entry and MsbPrefixTable.LENGTH_MASK)
            return entry ushr MsbPrefixTable.LENGTH_BITS
        }
    }

    private fun readTables(start: Int, blockBits: Int) {
        val levels = Code(LEVEL_SYMBOLS)
        var w = 0
        while (w < LEVEL_SYMBOLS) {
            if (input.consumed - start >= blockBits) fail("prefix code lengths run past their block")
            val value = bits(4)
            if (value == 15) {
                val zeros = bits(4)
                if (zeros == 0) levels.lengths[w++] = 15
                else repeat(zeros + 2) { if (w < LEVEL_SYMBOLS) levels.lengths[w++] = 0 }
            } else {
                levels.lengths[w++] = value
            }
        }
        levels.build("level")
        val table = IntArray(TABLE_SIZE)
        var i = 0
        while (i < TABLE_SIZE) {
            if (input.consumed - start >= blockBits) fail("prefix code lengths run past their block")
            val number = levels.decode()
            when {
                number < 16 -> table[i++] = number
                number < 18 -> {
                    val count = if (number == 16) bits(3) + 3 else bits(7) + 11
                    if (i == 0) fail("prefix code lengths repeat before any length")
                    repeat(count) { if (i < TABLE_SIZE) { table[i] = table[i - 1]; i++ } }
                }
                else -> {
                    val count = if (number == 18) bits(3) + 3 else bits(7) + 11
                    repeat(count) { if (i < TABLE_SIZE) table[i++] = 0 }
                }
            }
        }
        var at = 0
        for (code in listOf(main, distance, lowDistance, repeat)) {
            table.copyInto(code.lengths, 0, at, at + code.lengths.size)
            at += code.lengths.size
        }
        main.build("main"); distance.build("distance"); lowDistance.build("low distance"); repeat.build("repeat")
        tablesRead = true
    }

    private fun length(code: Int): Int {
        if (code < 8) return code + 2
        val extra = code / 4 - 1
        return 2 + ((4 or (code and 3)) shl extra) + bits(extra)
    }

    // ---- Files ----

    private class Filter(val start: Long, val length: Int, val type: Int, val channels: Int)

    // The member being decoded: where it starts in the window's stream, its size, its pending
    // filters, and how far its output has left.
    private var fileStart = 0L
    private var size = 0L
    private var sink: ByteSink? = null
    private val filters = ArrayDeque<Filter>()
    private var flushed = 0L
    private var raw = ByteArray(0)
    private var filtered = ByteArray(0)

    /**
     * Decode one file's packed data, [length] bytes that [input] gives in pieces, into [size]
     * bytes written to [sink]; a null sink only runs them through the window, for an earlier
     * file of a solid stream.
     */
    override fun unpack(input: () -> ByteArray?, length: Long, size: Long, sink: ByteSink?) {
        this.input = rarBits(input, length, "RAR5", SLACK)
        end = length
        fileStart = written
        flushed = written
        this.size = size
        this.sink = sink
        filters.clear()
        try {
            decode()
        } finally {
            this.input = rarBits({ null }, 0)
            this.sink = null
            filters.clear()
        }
    }

    private fun position(): Long = written - fileStart

    private fun decode() {
        var filterEnd = 0L
        val flushAt = maxOf(windowSize / 4, 1).toLong()

        fun put(value: Int) {
            if (position() >= size) fail("data exceeds the declared size $size")
            if (written - flushed >= windowSize) fail("held-back output exceeds the window")
            window[(written and mask.toLong()).toInt()] = value.toByte()
            written++
        }

        fun copy(length: Int, distance: Long) {
            if (distance <= 0 || distance > written || distance > windowSize) fail("match distance $distance reaches before the window")
            if (length > size - position()) fail("data exceeds the declared size $size")
            if (written + length - flushed > windowSize) fail("held-back output exceeds the window")
            val to = (written and mask.toLong()).toInt()
            val from = (to - distance.toInt()) and mask
            if (from + length <= windowSize && to + length <= windowSize) {
                if (distance >= length) window.copyInto(window, to, from, from + length)
                else for (k in 0 until length) window[to + k] = window[from + k]
            } else {
                for (k in 0 until length) window[(to + k) and mask] = window[(from + k) and mask]
            }
            written += length
        }

        fun filterValue(): Int {
            val count = bits(2) + 1
            var value = 0L
            for (k in 0 until count) value = value or (bits(8).toLong() shl (8 * k))
            if (value > Int.MAX_VALUE) fail("filter value $value is too large")
            return value.toInt()
        }

        while (true) {
            input.alignToByte()
            val at = input.byteOffset
            if (at >= end) break
            val flags = bits(8)
            val sizeBytes = ((flags ushr 3) and 7) + 1
            if (sizeBytes > 3) fail("block size takes $sizeBytes bytes")
            if (at + 2 + sizeBytes > end) fail("block header runs past the data")
            val stored = bits(8)
            var blockSize = 0
            for (k in 0 until sizeBytes) blockSize = blockSize or (bits(8) shl (8 * k))
            var check = 0x5A xor flags
            for (k in 0 until 3) check = check xor ((blockSize ushr (8 * k)) and 0xFF)
            if ((check and 0xFF) != stored) fail("block header checksum mismatch")
            if (blockSize > end - (at + 2 + sizeBytes)) fail("block runs past the data")
            // At most 2^27 bits. The last byte of a block holds 1 to 8 of them.
            val blockStart = input.consumed
            val blockBits = if (blockSize == 0) 0 else (blockSize - 1) * 8 + (flags and 7) + 1
            if (flags and 0x80 != 0) readTables(blockStart, blockBits)
            if (!tablesRead) fail("block has no prefix codes")
            while (input.consumed - blockStart < blockBits) {
                if (written - flushed >= flushAt) flush()
                val number = main.decode()
                when {
                    number < 256 -> put(number)
                    number >= 262 -> {
                        var length = length(number - 262)
                        val slot = distance.decode()
                        var dist: Long
                        if (slot < 4) {
                            dist = 1L + slot
                        } else {
                            val extra = slot / 2 - 1
                            dist = 1L + ((2L or (slot and 1).toLong()) shl extra)
                            if (extra >= 4) {
                                if (extra > 4) dist += bits(extra - 4).toLong() shl 4
                                dist += lowDistance.decode()
                            } else {
                                dist += bits(extra)
                            }
                        }
                        if (dist > 0x100) { length++; if (dist > 0x2000) { length++; if (dist > 0x40000) length++ } }
                        distances.copyInto(distances, 1, 0, 3)
                        distances[0] = dist
                        lastLength = length
                        copy(length, dist)
                    }
                    number == 256 -> {
                        val start = position() + filterValue()
                        val length = filterValue()
                        val type = bits(3)
                        val channels = if (type == FILTER_DELTA) bits(5) + 1 else 0
                        if (length < 4 || length > MAX_FILTER || length > dictionary / 2 || start < filterEnd) fail("invalid filter")
                        if (type > FILTER_ARM) fail("unknown filter type $type")
                        if (start + length > size) fail("filter runs past the end of the file")
                        filters.addLast(Filter(start, length, type, channels))
                        filterEnd = start + length
                    }
                    number == 257 -> if (lastLength != 0) copy(lastLength, distances[0])
                    else -> {
                        val index = number - 258
                        val dist = distances[index]
                        distances.copyInto(distances, 1, 0, index)
                        distances[0] = dist
                        val length = length(repeat.decode())
                        lastLength = length
                        copy(length, dist)
                    }
                }
            }
            if (input.consumed - blockStart > blockSize * 8) fail("the last code runs past its block")
            if (flags and 0x40 != 0) break
        }
        if (position() != size) fail("data ends after ${position()} of $size bytes")
        flush()
    }

    /**
     * Write out the window from [flushed] up to what is decoded, stopping at a pending filter
     * until its range is whole; a whole range goes out filtered.
     */
    private fun flush() {
        while (flushed < written) {
            val filter = filters.firstOrNull()
            val start = if (filter == null) Long.MAX_VALUE else fileStart + filter.start
            if (flushed < start) {
                val stop = minOf(start, written)
                emit(flushed, stop)
                flushed = stop
                continue
            }
            filter!!
            if (written < start + filter.length) return
            filters.removeFirst()
            val sink = sink
            if (sink != null) {
                if (raw.size < filter.length) { raw = ByteArray(filter.length); filtered = ByteArray(filter.length) }
                for (k in 0 until filter.length) raw[k] = window[((start + k) and mask.toLong()).toInt()]
                raw.copyInto(filtered, 0, 0, filter.length)
                applyFilter(filter, raw, filtered)
                sink.write(filtered, 0, filter.length)
            }
            flushed = start + filter.length
        }
    }

    private fun emit(from: Long, to: Long) {
        val sink = sink ?: return
        var at = from
        while (at < to) {
            val offset = (at and mask.toLong()).toInt()
            val n = minOf(to - at, (windowSize - offset).toLong()).toInt()
            sink.write(window, offset, n)
            at += n
        }
    }

    /** Run [filter] over its range, `raw[0, length)`, into `result[0, length)`; offsets in the file come from its start. */
    private fun applyFilter(filter: Filter, raw: ByteArray, result: ByteArray) {
        val start = filter.start
        val length = filter.length
        when (filter.type) {
            FILTER_DELTA -> {
                var source = 0
                for (channel in 0 until filter.channels) {
                    var previous = 0
                    var target = channel
                    while (target < length) {
                        previous = (previous - raw[source++]) and 0xFF
                        result[target] = previous.toByte()
                        target += filter.channels
                    }
                }
            }
            FILTER_E8, FILTER_E8E9 -> {
                var i = 0
                while (i < length - 4) {
                    val b = raw[i++].toInt() and 0xFF
                    if (b == 0xE8 || (filter.type == FILTER_E8E9 && b == 0xE9)) {
                        val offset = ((i + start) % E8_FILE_SIZE).toInt()
                        val address = readLe32(raw, i)
                        if (address < 0) {
                            if (address + offset >= 0) writeLe32(result, i, address + E8_FILE_SIZE)
                        } else if (address - E8_FILE_SIZE < 0) {
                            writeLe32(result, i, address - offset)
                        }
                        i += 4
                    }
                }
            }
            FILTER_ARM -> {
                var i = 0
                while (i < length - 3) {
                    if (raw[i + 3].toInt() and 0xFF == 0xEB) {
                        var offset = readLe32(raw, i) and 0x00FFFFFF
                        offset -= ((i + start) / 4).toInt()
                        writeLe32(result, i, (offset and 0x00FFFFFF) or 0xEB000000.toInt())
                    }
                    i += 4
                }
            }
        }
    }

    private companion object {
        const val LEVEL_SYMBOLS = 20
        const val MAIN_SYMBOLS = 306
        const val DISTANCE_SYMBOLS = 64
        const val LOW_DISTANCE_SYMBOLS = 16
        const val REPEAT_SYMBOLS = 44
        const val TABLE_SIZE = MAIN_SYMBOLS + DISTANCE_SYMBOLS + LOW_DISTANCE_SYMBOLS + REPEAT_SYMBOLS
        /** Zero bytes a code may read past the end of the data. */
        const val SLACK = 8
        const val MAX_FILTER = 0x400000
        const val FILTER_DELTA = 0
        const val FILTER_E8 = 1
        const val FILTER_E8E9 = 2
        const val FILTER_ARM = 3
        const val E8_FILE_SIZE = 0x1000000

        fun readLe32(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or (b[at + 3].toInt() shl 24)

        fun writeLe32(b: ByteArray, at: Int, v: Int) {
            b[at] = v.toByte(); b[at + 1] = (v ushr 8).toByte(); b[at + 2] = (v ushr 16).toByte(); b[at + 3] = (v ushr 24).toByte()
        }
    }
}

/** A RAR decompressor that decodes a solid stream member by member. */
internal interface RarDecoder {
    /**
     * Decode one member's packed data, [length] bytes that [input] gives in pieces, then null,
     * into [size] bytes written to [sink]. A null sink only decodes, for an earlier member of a
     * solid stream.
     */
    fun unpack(input: () -> ByteArray?, length: Long, size: Long, sink: ByteSink?)
}
