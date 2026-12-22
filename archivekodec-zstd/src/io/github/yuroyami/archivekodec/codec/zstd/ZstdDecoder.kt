package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.codec.runSteps
import io.github.yuroyami.archivekodec.codec.SteppedSource
import io.github.yuroyami.archivekodec.codec.Steps
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.XxHash64
import io.github.yuroyami.archivekodec.util.LzOutput
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.readI32Le

internal const val ZSTD_MAGIC = 0xFD2FB528.toInt()
internal const val MAX_BLOCK_SIZE = 128 * 1024

/** The largest window a streamed frame may use: an array must hold it and a slide of 1 MiB. */
private const val MAX_STREAM_WINDOW: Long = Int.MAX_VALUE - 8L - (1L shl 20)

internal val LL_BASE = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32, 40,
    48, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536)
internal val LL_BITS = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3,
    4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
internal val ML_BASE = IntArray(53) { if (it < 32) it + 3 else 0 }.also {
    val tail = intArrayOf(35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539)
    tail.copyInto(it, 32)
}
internal val ML_BITS = IntArray(53).also {
    intArrayOf(1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16).copyInto(it, 32)
}
/** A length code as one number: its base in the low 17 bits, then the count of its extra bits. */
private const val CODE_BITS = 17
private const val CODE_BASE = (1 shl CODE_BITS) - 1
private val LL_CODES = IntArray(LL_BASE.size) { LL_BASE[it] or (LL_BITS[it] shl CODE_BITS) }
private val ML_CODES = IntArray(ML_BASE.size) { ML_BASE[it] or (ML_BITS[it] shl CODE_BITS) }
internal val LL_DEFAULT = intArrayOf(4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2,
    2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1)
internal val ML_DEFAULT = intArrayOf(1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
    1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1)
internal val OF_DEFAULT = intArrayOf(1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
    -1, -1, -1, -1, -1)

/**
 * Zstandard decoder (RFC 8878): frames of raw, RLE and compressed blocks, with Huff0
 * literals, FSE-coded sequences, table reuse across blocks, repeat offsets and the
 * xxHash64 content checksum. Skippable frames are ignored and concatenated frames decode
 * as one output. A frame decodes with the first of [dictionaries] when it names none, and with the
 * one of its ID when it names one; a frame that names a dictionary none of them has is refused.
 */
internal object ZstdDecoder {
    private val LL_PREDEFINED = FseTable.build(LL_DEFAULT, 6)
    private val ML_PREDEFINED = FseTable.build(ML_DEFAULT, 6)
    private val OF_PREDEFINED = FseTable.build(OF_DEFAULT, 5)

    fun decompress(input: ByteArray, limits: ArchiveLimits, dictionaries: List<ZstdDictionary> = emptyList()): ByteArray {
        val out = LzOutput(limits, input.size)
        var pos = 0
        var frames = 0
        while (pos < input.size || frames == 0) {
            if (input.size - pos < 4) throw ArchiveFormatException("zstd: truncated frame", pos.toLong())
            val magic = readI32Le(input, pos)
            if (magic and -0x10 == 0x184D2A50) {
                if (input.size - pos < 8) throw ArchiveFormatException("zstd: truncated skippable frame", pos.toLong())
                val size = readI32Le(input, pos + 4).toLong() and 0xFFFFFFFFL
                if (size > input.size - pos - 8L) throw ArchiveFormatException("zstd: truncated skippable frame", pos.toLong())
                pos += 8 + size.toInt()
            } else {
                if (magic != ZSTD_MAGIC) throw ArchiveFormatException("zstd: invalid frame magic", pos.toLong())
                pos = Frame(input, pos + 4, out, limits, dictionaries).let { runSteps { it.run { decode() } } }
            }
            frames++
        }
        return out.take()
    }

    /**
     * Decode every frame read from [source] to [sink] and return the byte count. Each block,
     * at most 128 KiB, is read as it is needed, and output leaves through a window of the
     * frame's window size, which [ArchiveLimits.maxDecoderMemory] bounds.
     */
    fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits, dictionaries: List<ZstdDictionary> = emptyList()): Long =
        runSteps { frames(SourceBuffer(source), sink, limits, member = false, dictionaries) }

    /** The output of [decompress] as a source, decoded a block at a time. */
    fun source(source: ByteSource, limits: ArchiveLimits, dictionaries: List<ZstdDictionary> = emptyList()): ByteSource =
        SteppedSource(source) { frames(SourceBuffer(source), it, limits, member = false, dictionaries) }

    /** Decode the one frame at the start of [source] to [sink], after any skippable frames; return the bytes of [source] it took. */
    fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits, dictionaries: List<ZstdDictionary> = emptyList()): Long {
        val input = SourceBuffer(source)
        runSteps { frames(input, sink, limits, member = true, dictionaries) }
        return input.streamPosition
    }

    private suspend fun Steps.frames(input: SourceBuffer, sink: ByteSink, limits: ArchiveLimits, member: Boolean, dictionaries: List<ZstdDictionary>): Long {
        val begin = input.streamPosition
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink)
        out.compressedProgress = { input.streamPosition - begin }
        var frames = 0
        val magic = ByteArray(8)
        while (frames == 0 || !input.atEnd()) {
            val at = input.streamPosition
            input.readFully(magic, 0, 4, "zstd frame")
            val value = readI32Le(magic, 0)
            if (value and -0x10 == 0x184D2A50) {
                input.readFully(magic, 4, 4, "zstd skippable frame")
                var skip = readI32Le(magic, 4).toLong() and 0xFFFFFFFFL
                while (skip > 0) {
                    if (!input.ensure(1)) throw ArchiveFormatException("zstd: truncated skippable frame", at)
                    val n = minOf(skip, input.available.toLong()).toInt()
                    input.position += n
                    skip -= n
                }
            } else {
                if (value != ZSTD_MAGIC) throw ArchiveFormatException("zstd: invalid frame magic", at)
                Frame(ByteArray(0), 0, out, limits, dictionaries, input).run { decode() }
                if (member) { frames++; break }
            }
            frames++
        }
        out.flush()
        return out.produced
    }

    private class Frame(
        private var input: ByteArray, private var pos: Int, private val out: LzOutput, private val limits: ArchiveLimits,
        private val dictionaries: List<ZstdDictionary>,
        /** With a source, header fields and blocks are read from it as they are needed. */
        private val source: SourceBuffer? = null,
    ) {
        private val frameStart = out.produced
        private fun frameOutput(): Long = out.produced - frameStart
        private var windowSize = 0L
        private val reps = intArrayOf(1, 4, 8)
        private var huffman: HuffmanTable? = null
        private var llTable: FseTable? = null
        private var ofTable: FseTable? = null
        private var mlTable: FseTable? = null
        /** The content of the frame's dictionary, which matches may reach back into, or null. */
        private var dictionaryContent: ByteArray? = null

        private fun fail(message: String, at: Int = pos): Nothing = throw ArchiveFormatException("zstd: $message", at.toLong())
        /** The end of the bytes held in [input]; in streaming mode the array is a reused buffer. */
        private var limit = input.size
        private fun need(n: Int) {
            if (limit - pos >= n) return
            val from = source ?: fail("truncated frame")
            // The bytes before pos are consumed: move the rest to the front and read up to n.
            val kept = limit - pos
            val window = if (input.size >= n) input else ByteArray(maxOf(n, 1 shl 17))
            if (kept > 0) input.copyInto(window, 0, pos, limit)
            from.readFully(window, kept, n - kept, "zstd frame")
            input = window
            limit = n
            pos = 0
        }
        private fun byte(): Int { need(1); return input[pos++].toInt() and 0xFF }
        private fun le(n: Int): Long { need(n); var v = 0L; for (i in n - 1 downTo 0) v = v shl 8 or (input[pos + i].toLong() and 0xFF); pos += n; return v }

        suspend fun Steps.decode(): Int {
            val descriptor = byte()
            val fcsFlag = descriptor ushr 6
            val singleSegment = descriptor and 0x20 != 0
            if (descriptor and 0x08 != 0) fail("reserved frame header bit is set", pos - 1)
            val hasChecksum = descriptor and 0x04 != 0
            val dictionaryBytes = intArrayOf(0, 1, 2, 4)[descriptor and 3]
            if (!singleSegment) {
                val w = byte()
                val exponent = w ushr 3
                val base = 1L shl (10 + exponent)
                windowSize = base + (base / 8) * (w and 7)
            }
            val dictionaryId = le(dictionaryBytes)
            val dictionary = if (dictionaryId != 0L) {
                dictionaries.firstOrNull { it.id == dictionaryId } ?: if (dictionaries.isEmpty()) {
                    throw ArchiveUnsupportedException("zstd: the frame needs dictionary $dictionaryId; decode it with ZstdCodecs.decoder(dictionary)", pos.toLong())
                } else {
                    throw ArchiveFormatException("zstd: the frame needs dictionary $dictionaryId, not ${dictionaries.joinToString { it.id.toString() }}", pos.toLong())
                }
            } else dictionaries.firstOrNull()
            if (dictionary != null) {
                if (dictionary.contentSize > limits.maxDecoderMemory) {
                    throw DecompressionBombException("zstd: a ${dictionary.contentSize} B dictionary exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
                }
                dictionaryContent = dictionary.content
                dictionary.tables?.let { t ->
                    huffman = t.huffman
                    llTable = t.llTable; ofTable = t.ofTable; mlTable = t.mlTable
                    t.reps.copyInto(reps)
                }
            }
            val contentSize = when (fcsFlag) {
                0 -> if (singleSegment) le(1) else -1L
                1 -> le(2) + 256
                2 -> le(4)
                else -> le(8)
            }
            if (singleSegment) windowSize = contentSize
            if (source != null) {
                val dictionarySize = dictionaryContent?.size ?: 0
                if (windowSize + dictionarySize > limits.maxDecoderMemory) {
                    val what = if (dictionarySize > 0) "a $windowSize B window and a $dictionarySize B dictionary exceed" else "a $windowSize B window exceeds"
                    throw DecompressionBombException("zstd: $what the decoder memory limit ${limits.maxDecoderMemory} B")
                }
                // A match may reach through the whole window and on into the dictionary.
                val window = maxOf(windowSize + dictionarySize, 1024L)
                if (window > MAX_STREAM_WINDOW) {
                    throw ArchiveUnsupportedException("zstd: a $windowSize B window is larger than a streamed decoder can hold", pos.toLong())
                }
                out.window = window.toInt()
            }
            val hasher = if (source != null && hasChecksum) XxHash64.Streaming() else null
            out.onWrite = hasher?.let { h -> { b, o, n -> h.update(b, o, n) } }
            if (contentSize >= 0) {
                limits.checkOutputSize(out.produced + contentSize)
                out.sizeHint = minOf(out.produced + contentSize, Int.MAX_VALUE.toLong()).toInt()
            } else if (contentSize < -1) fail("frame content size exceeds Long")
            val blockMaximum = minOf(windowSize, MAX_BLOCK_SIZE.toLong()).toInt()
            while (true) {
                val header = le(3).toInt()
                val last = header and 1 != 0
                val type = (header ushr 1) and 3
                val size = header ushr 3
                when (type) {
                    0 -> {
                        if (size > blockMaximum) fail("raw block exceeds the block maximum")
                        need(size)
                        out.put(input, pos, size)
                        pos += size
                    }
                    1 -> {
                        if (size > blockMaximum) fail("RLE block exceeds the block maximum")
                        val value = byte()
                        out.fill(value, size)
                    }
                    2 -> {
                        if (size > blockMaximum) fail("compressed block exceeds the block maximum")
                        need(size)
                        compressedBlock(pos, pos + size, blockMaximum)
                        pos += size
                    }
                    else -> fail("reserved block type", pos - 3)
                }
                if (last) break
                if (source != null) {
                    out.flush()
                    yield(Unit)
                }
            }
            val produced = frameOutput()
            if (contentSize >= 0 && produced != contentSize) fail("frame decoded $produced bytes, header says $contentSize")
            out.flush()
            out.onWrite = null
            if (hasChecksum) {
                val stored = le(4)
                val actual = (hasher?.value() ?: XxHash64.hash(out.bytes, frameStart.toInt(), produced.toInt())) and 0xFFFFFFFFL
                if (stored != actual) fail("content checksum mismatch", pos - 4)
            }
            return pos
        }

        private fun compressedBlock(start: Int, end: Int, blockMaximum: Int) {
            var p = start
            fun failAt(message: String): Nothing = fail(message, p)
            if (p >= end) failAt("empty compressed block")
            // Literals section.
            val b0 = input[p].toInt() and 0xFF
            val literalsType = b0 and 3
            val sizeFormat = (b0 ushr 2) and 3
            // The literals are literals[literalStart until literalEnd]; raw ones stay where they are.
            val literals: ByteArray
            var literalStart = 0
            val literalEnd: Int
            if (literalsType < 2) {
                val (headerSize, regenerated) = when (sizeFormat) {
                    0, 2 -> 1 to (b0 ushr 3)
                    1 -> { if (end - p < 2) failAt("truncated literals header"); 2 to ((b0 ushr 4) + ((input[p + 1].toInt() and 0xFF) shl 4)) }
                    else -> { if (end - p < 3) failAt("truncated literals header"); 3 to ((b0 ushr 4) + ((input[p + 1].toInt() and 0xFF) shl 4) + ((input[p + 2].toInt() and 0xFF) shl 12)) }
                }
                p += headerSize
                if (regenerated > blockMaximum) failAt("literals exceed the block maximum")
                if (literalsType == 0) {
                    if (end - p < regenerated) failAt("truncated raw literals")
                    literals = input
                    literalStart = p
                    p += regenerated
                    literalEnd = p
                } else {
                    if (end - p < 1) failAt("truncated RLE literals")
                    literals = literalBuffer(regenerated).also { it.fill(input[p], 0, regenerated) }
                    literalEnd = regenerated
                    p++
                }
            } else {
                val headerSize = when (sizeFormat) { 0, 1 -> 3; 2 -> 4; else -> 5 }
                if (end - p < headerSize) failAt("truncated literals header")
                // Two sizes of the same width after the first four bits. The widest header has five bytes.
                val low = b0 or ((input[p + 1].toInt() and 0xFF) shl 8) or ((input[p + 2].toInt() and 0xFF) shl 16) or
                    (if (headerSize > 3) (input[p + 3].toInt() and 0xFF) shl 24 else 0)
                val sizeBits = when (headerSize) { 3 -> 10; 4 -> 14; else -> 18 }
                val sizeMask = (1 shl sizeBits) - 1
                val regenerated = (low ushr 4) and sizeMask
                val compressed = ((low ushr (4 + sizeBits)) or (if (headerSize == 5) (input[p + 4].toInt() and 0xFF) shl 10 else 0)) and sizeMask
                val streams = if (sizeFormat == 0) 1 else 4
                p += headerSize
                if (regenerated > blockMaximum) failAt("literals exceed the block maximum")
                if (end - p < compressed) failAt("truncated compressed literals")
                var q = p
                val literalsEnd = p + compressed
                if (literalsType == 2) {
                    val (table, used) = HuffmanTable.read(input, q, literalsEnd)
                    huffman = table
                    q += used
                }
                val table = huffman ?: failAt("treeless literals before any Huffman table")
                literals = literalBuffer(regenerated)
                literalEnd = regenerated
                if (streams == 1) {
                    table.decode(input, q, literalsEnd, literals, 0, regenerated)
                } else {
                    if (literalsEnd - q < 6) failAt("truncated literals jump table")
                    val s1 = (input[q].toInt() and 0xFF) or (input[q + 1].toInt() and 0xFF shl 8)
                    val s2 = (input[q + 2].toInt() and 0xFF) or (input[q + 3].toInt() and 0xFF shl 8)
                    val s3 = (input[q + 4].toInt() and 0xFF) or (input[q + 5].toInt() and 0xFF shl 8)
                    q += 6
                    if (s1 + s2 + s3 > literalsEnd - q) failAt("literals jump table exceeds the section")
                    val segment = (regenerated + 3) / 4
                    if (segment * 3 > regenerated) failAt("too few literals for four streams")
                    table.decodeFour(input, intArrayOf(q, q + s1, q + s1 + s2, q + s1 + s2 + s3, literalsEnd), literals, segment, regenerated)
                }
                p = literalsEnd
            }

            // Sequences section.
            if (p >= end) failAt("missing sequences section")
            var count = input[p++].toInt() and 0xFF
            if (count >= 128) {
                if (count < 255) {
                    if (p >= end) failAt("truncated sequence count")
                    count = ((count - 128) shl 8) + (input[p++].toInt() and 0xFF)
                } else {
                    if (end - p < 2) failAt("truncated sequence count")
                    count = (input[p].toInt() and 0xFF) + ((input[p + 1].toInt() and 0xFF) shl 8) + 0x7F00
                    p += 2
                }
            }
            if (count == 0) {
                if (p != end) failAt("data after a block with no sequences")
                out.put(literals, literalStart, literalEnd - literalStart)
                return
            }
            if (p >= end) failAt("missing sequence compression modes")
            val modes = input[p++].toInt() and 0xFF
            if (modes and 3 != 0) failAt("reserved sequence mode bits are set")
            fun table(mode: Int, predefined: FseTable, previous: FseTable?, maxSymbol: Int, maxLog: Int): FseTable = when (mode) {
                0 -> predefined
                1 -> {
                    if (p >= end) failAt("truncated RLE sequence table")
                    val symbol = input[p++].toInt() and 0xFF
                    if (symbol > maxSymbol) failAt("RLE symbol $symbol exceeds $maxSymbol")
                    FseTable.rle(symbol)
                }
                2 -> FseTable.read(input, p, end, maxSymbol, maxLog).let { (t, used) -> p += used; t }
                else -> previous ?: failAt("repeat sequence table before any table")
            }
            val ll = table(modes ushr 6, LL_PREDEFINED, llTable, 35, 9).also { llTable = it }
            val of = table((modes ushr 4) and 3, OF_PREDEFINED, ofTable, 31, 8).also { ofTable = it }
            val ml = table((modes ushr 2) and 3, ML_PREDEFINED, mlTable, 52, 9).also { mlTable = it }

            decodeSequences(p, end, count, ll, of, ml, literals, literalStart, literalEnd, blockMaximum)
        }

        /** Room for the literals of a block, kept for the next one, with a few bytes more so they copy eight at a time. */
        private var literalStore = ByteArray(0)
        private fun literalBuffer(size: Int): ByteArray {
            if (literalStore.size < size + 8) literalStore = ByteArray(minOf(maxOf(size, literalStore.size * 2), MAX_BLOCK_SIZE) + 8)
            return literalStore
        }

        /**
         * The sequences of a block, from its bitstream at input[[p] until [end]), with the
         * [literals] from [literalStart] until [literalEnd]. Int arithmetic only, but for matches
         * that reach far back: JavaScript has no fast 64-bit integer.
         */
        private fun decodeSequences(
            p: Int, end: Int, count: Int, ll: FseTable, of: FseTable, ml: FseTable,
            literals: ByteArray, literalStart: Int, literalEnd: Int, blockMaximum: Int,
        ) {
            fun failAt(message: String): Nothing = fail(message, p)
            val bits = BackwardBits(input, p, end)
            val llCells = ll.cells; val ofCells = of.cells; val mlCells = ml.cells
            var llState = bits.read(ll.accuracyLog)
            var ofState = bits.read(of.accuracyLog)
            var mlState = bits.read(ml.accuracyLog)
            var literal = literalStart
            /** The bytes this block has written. */
            var written = 0
            // Every offset up to this one is in the window and in the frame, whatever this block adds.
            val reach = minOf(frameOutput(), windowSize, Int.MAX_VALUE.toLong()).toInt()
            var rep0 = reps[0]; var rep1 = reps[1]; var rep2 = reps[2]
            for (n in 1..count) {
                val ofCell = ofCells[ofState]
                val mlCell = mlCells[mlState]
                val llCell = llCells[llState]
                val ofCode = FseTable.symbol(ofCell)
                val offsetValue = (1 shl ofCode) + bits.read(ofCode)
                val mlCode = ML_CODES[FseTable.symbol(mlCell)]
                val matchLength = (mlCode and CODE_BASE) + bits.read(mlCode ushr CODE_BITS)
                val llCode = LL_CODES[FseTable.symbol(llCell)]
                val literalLength = (llCode and CODE_BASE) + bits.read(llCode ushr CODE_BITS)
                val offset: Int
                // A code of 31 bits makes the value negative.
                if (offsetValue > 3 || offsetValue < 0) {
                    offset = offsetValue - 3
                    if (offset <= 0) failAt("offset exceeds the output")
                    rep2 = rep1; rep1 = rep0; rep0 = offset
                } else {
                    val index = offsetValue - 1 + if (literalLength == 0) 1 else 0
                    if (index == 0) {
                        offset = rep0
                    } else {
                        offset = when (index) { 1 -> rep1; 2 -> rep2; else -> rep0 - 1 }
                        if (offset <= 0) failAt("repeat offset reached zero")
                        if (index > 1) rep2 = rep1
                        rep1 = rep0
                        rep0 = offset
                    }
                }
                if (n != count) {
                    val llBits = FseTable.bits(llCell); val mlBits = FseTable.bits(mlCell); val ofBits = FseTable.bits(ofCell)
                    val total = llBits + mlBits + ofBits
                    if (total <= BackwardBits.MAX_PEEK) {
                        val field = bits.peek(total)
                        bits.skip(total)
                        llState = FseTable.baseline(llCell) + (field ushr (mlBits + ofBits))
                        mlState = FseTable.baseline(mlCell) + ((field ushr ofBits) and ((1 shl mlBits) - 1))
                        ofState = FseTable.baseline(ofCell) + (field and ((1 shl ofBits) - 1))
                    } else {
                        llState = FseTable.baseline(llCell) + bits.read(llBits)
                        mlState = FseTable.baseline(mlCell) + bits.read(mlBits)
                        ofState = FseTable.baseline(ofCell) + bits.read(ofBits)
                    }
                }
                if (bits.overflowed) failAt("sequence bitstream is too short")
                if (literalLength > literalEnd - literal) failAt("sequence uses more literals than exist")
                written += literalLength + matchLength
                if (written > blockMaximum) failAt("block output exceeds the block maximum")
                if (literalLength > 0) {
                    out.put(literals, literal, literalLength)
                    literal += literalLength
                }
                if (offset <= reach) out.copy(offset - 1, matchLength) else farMatch(offset, matchLength, p)
            }
            reps[0] = rep0; reps[1] = rep1; reps[2] = rep2
            if (!bits.finished) failAt("sequence bitstream has unused bits")
            val rest = literalEnd - literal
            if (written + rest > blockMaximum) failAt("block output exceeds the block maximum")
            out.put(literals, literal, rest)
        }

        /** A match whose offset reaches into this block, into the dictionary, or too far; [at] is where to report it. */
        private fun farMatch(offset: Int, matchLength: Int, at: Int) {
            fun tooFar(): Nothing = fail("match offset $offset is too far back", at)
            val available = frameOutput()
            if (offset <= available) {
                if (offset > windowSize) tooFar()
                out.copy(offset - 1, matchLength)
                return
            }
            // The match starts in the dictionary and may run on into the frame's output.
            val content = dictionaryContent ?: tooFar()
            // RFC 8878 section 5: the dictionary is reachable only within the first window.
            if (available > windowSize) tooFar()
            val back = offset - available
            if (back > content.size) fail("match offset $offset reaches before the dictionary", at)
            val fromDictionary = minOf(back, matchLength.toLong()).toInt()
            out.put(content, content.size - back.toInt(), fromDictionary)
            if (matchLength > fromDictionary) {
                if (!out.hasDistance(offset - 1)) tooFar()
                out.copy(offset - 1, matchLength - fromDictionary)
            }
        }
    }
}
