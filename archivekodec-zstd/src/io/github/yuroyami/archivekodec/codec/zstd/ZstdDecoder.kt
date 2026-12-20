package io.github.yuroyami.archivekodec.codec.zstd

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
                pos = Frame(input, pos + 4, out, limits, dictionaries).decode()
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
        frames(SourceBuffer(source), sink, limits, member = false, dictionaries)

    /** Decode the one frame at the start of [source] to [sink], after any skippable frames; return the bytes of [source] it took. */
    fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits, dictionaries: List<ZstdDictionary> = emptyList()): Long {
        val input = SourceBuffer(source)
        frames(input, sink, limits, member = true, dictionaries)
        return input.streamPosition
    }

    private fun frames(input: SourceBuffer, sink: ByteSink, limits: ArchiveLimits, member: Boolean, dictionaries: List<ZstdDictionary>): Long {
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
                Frame(ByteArray(0), 0, out, limits, dictionaries, input).decode()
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

        fun decode(): Int {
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
                        repeat(size) { out.put(value) }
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
            val blockOutputStart = out.produced
            var p = start
            fun failAt(message: String): Nothing = fail(message, p)
            if (p >= end) failAt("empty compressed block")
            // Literals section.
            val b0 = input[p].toInt() and 0xFF
            val literalsType = b0 and 3
            val sizeFormat = (b0 ushr 2) and 3
            val literals: ByteArray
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
                    literals = input.copyOfRange(p, p + regenerated)
                    p += regenerated
                } else {
                    if (end - p < 1) failAt("truncated RLE literals")
                    literals = ByteArray(regenerated) { input[p] }
                    p++
                }
            } else {
                val headerSize = when (sizeFormat) { 0, 1 -> 3; 2 -> 4; else -> 5 }
                if (end - p < headerSize) failAt("truncated literals header")
                var value = 0L
                for (i in headerSize - 1 downTo 0) value = value shl 8 or (input[p + i].toLong() and 0xFF)
                val sizeBits = when (headerSize) { 3 -> 10; 4 -> 14; else -> 18 }
                val regenerated = ((value ushr 4) and ((1L shl sizeBits) - 1)).toInt()
                val compressed = ((value ushr (4 + sizeBits)) and ((1L shl sizeBits) - 1)).toInt()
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
                literals = ByteArray(regenerated)
                if (streams == 1) {
                    decodeStream(table, q, literalsEnd, literals, 0, regenerated)
                } else {
                    if (literalsEnd - q < 6) failAt("truncated literals jump table")
                    val s1 = (input[q].toInt() and 0xFF) or (input[q + 1].toInt() and 0xFF shl 8)
                    val s2 = (input[q + 2].toInt() and 0xFF) or (input[q + 3].toInt() and 0xFF shl 8)
                    val s3 = (input[q + 4].toInt() and 0xFF) or (input[q + 5].toInt() and 0xFF shl 8)
                    q += 6
                    if (s1 + s2 + s3 > literalsEnd - q) failAt("literals jump table exceeds the section")
                    val segment = (regenerated + 3) / 4
                    if (segment * 3 > regenerated) failAt("too few literals for four streams")
                    decodeStream(table, q, q + s1, literals, 0, segment)
                    decodeStream(table, q + s1, q + s1 + s2, literals, segment, segment)
                    decodeStream(table, q + s1 + s2, q + s1 + s2 + s3, literals, 2 * segment, segment)
                    decodeStream(table, q + s1 + s2 + s3, literalsEnd, literals, 3 * segment, regenerated - 3 * segment)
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
                out.put(literals, 0, literals.size)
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

            decodeSequences(p, end, count, ll, of, ml, literals, blockOutputStart, blockMaximum)
        }

        /** The sequences of a block, from its bitstream at input[[p] until [end]), with its [literals]. */
        private fun decodeSequences(
            p: Int, end: Int, count: Int, ll: FseTable, of: FseTable, ml: FseTable,
            literals: ByteArray, blockOutputStart: Long, blockMaximum: Int,
        ) {
            fun failAt(message: String): Nothing = fail(message, p)
            val bits = BackwardBits(input, p, end)
            val llSymbols = ll.symbols; val llBits = ll.bits; val llBase = ll.baselines
            val ofSymbols = of.symbols; val ofBits = of.bits; val ofBase = of.baselines
            val mlSymbols = ml.symbols; val mlBits = ml.bits; val mlBase = ml.baselines
            var llState = bits.read(ll.accuracyLog)
            var ofState = bits.read(of.accuracyLog)
            var mlState = bits.read(ml.accuracyLog)
            var literal = 0
            for (n in 0 until count) {
                val ofCode = ofSymbols[ofState]
                val mlCode = mlSymbols[mlState]
                val llCode = llSymbols[llState]
                if (ofCode > 31) failAt("offset code $ofCode is too large")
                if (llCode > 35 || mlCode > 52) failAt("invalid sequence code")
                val offsetValue = (1L shl ofCode) + bits.read(ofCode).toLong()
                val matchLength = ML_BASE[mlCode] + bits.read(ML_BITS[mlCode])
                val literalLength = LL_BASE[llCode] + bits.read(LL_BITS[llCode])
                val offset: Int
                if (offsetValue > 3) {
                    if (offsetValue - 3 > Int.MAX_VALUE) failAt("offset exceeds the output")
                    offset = (offsetValue - 3).toInt()
                    reps[2] = reps[1]; reps[1] = reps[0]; reps[0] = offset
                } else {
                    val index = (offsetValue - 1).toInt() + if (literalLength == 0) 1 else 0
                    if (index == 0) {
                        offset = reps[0]
                    } else {
                        offset = if (index == 3) reps[0] - 1 else reps[index]
                        if (offset <= 0) failAt("repeat offset reached zero")
                        if (index > 1) reps[2] = reps[1]
                        reps[1] = reps[0]
                        reps[0] = offset
                    }
                }
                if (n != count - 1) {
                    llState = llBase[llState] + bits.read(llBits[llState])
                    mlState = mlBase[mlState] + bits.read(mlBits[mlState])
                    ofState = ofBase[ofState] + bits.read(ofBits[ofState])
                }
                if (bits.overflowed) failAt("sequence bitstream is too short")
                if (literalLength > literals.size - literal) failAt("sequence uses more literals than exist")
                out.put(literals, literal, literalLength)
                literal += literalLength
                val available = frameOutput()
                if (out.produced - blockOutputStart + matchLength > blockMaximum) failAt("block output exceeds the block maximum")
                if (offset <= available) {
                    if (offset > windowSize) failAt("match offset $offset is too far back")
                    out.copy(offset - 1, matchLength)
                } else {
                    // The match starts in the dictionary and may run on into the frame's output.
                    val content = dictionaryContent ?: failAt("match offset $offset is too far back")
                    // RFC 8878 section 5: the dictionary is reachable only within the first window.
                    if (available > windowSize) failAt("match offset $offset is too far back")
                    val back = offset - available
                    if (back > content.size) failAt("match offset $offset reaches before the dictionary")
                    val fromDictionary = minOf(back, matchLength.toLong()).toInt()
                    out.put(content, content.size - back.toInt(), fromDictionary)
                    if (matchLength > fromDictionary) {
                        if (!out.hasDistance(offset - 1)) failAt("match offset $offset is too far back")
                        out.copy(offset - 1, matchLength - fromDictionary)
                    }
                }
            }
            if (!bits.finished) failAt("sequence bitstream has unused bits")
            out.put(literals, literal, literals.size - literal)
            if (out.produced - blockOutputStart > blockMaximum) failAt("block output exceeds the block maximum")
        }

        private fun decodeStream(table: HuffmanTable, start: Int, end: Int, target: ByteArray, offset: Int, count: Int) {
            val bits = BackwardBits(input, start, end)
            for (i in offset until offset + count) target[i] = table.decode(bits).toByte()
            // Reading past the start gives zeros, so checking once at the end finds the same streams.
            checkEnd(bits, start)
        }

        private fun checkEnd(bits: BackwardBits, start: Int) {
            if (bits.overflowed) fail("Huffman stream is too short", start)
            if (!bits.finished) fail("Huffman stream has unused bits", start)
        }
    }
}
