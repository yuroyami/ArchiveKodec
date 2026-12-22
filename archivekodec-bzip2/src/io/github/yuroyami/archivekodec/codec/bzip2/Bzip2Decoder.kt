package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.codec.MsbBits
import io.github.yuroyami.archivekodec.codec.MsbPrefixTable
import io.github.yuroyami.archivekodec.codec.runSteps
import io.github.yuroyami.archivekodec.codec.SteppedSource
import io.github.yuroyami.archivekodec.codec.Steps
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * bzip2 decoder: Huffman with up to six tables and a selector per 50 symbols, then
 * move-to-front, RUNA/RUNB zero runs, the inverse Burrows-Wheeler transform and the
 * initial run-length stage. Concatenated streams decode as one output, as `bzip2 -d`
 * does. Block and stream CRCs are verified, and output is checked against the limits
 * before each write. Deprecated randomised blocks are supported.
 */
internal object Bzip2Decoder {
    private const val GROUP_SIZE = 50
    private const val MAX_GROUPS = 6
    private const val MAX_SELECTORS = 18_002 // keep at most this many, as libbzip2 does since CVE-2019-12900
    private const val MAX_CODE_LENGTH = 20
    private const val RUN_A = 0
    private const val RUN_B = 1

    fun decompress(input: ByteArray, limits: ArchiveLimits): ByteArray {
        limits.checkOutputSize(0)
        limits.checkRatio(input.size.toLong(), 0)
        val out = Output(limits, input.size)
        runSteps { decodeAll(MsbBits(SourceBuffer(input), "bzip2"), out) }
        return out.take()
    }

    /**
     * Decode every stream read from [source] to [sink] and return the byte count. Input is
     * read as it is needed and output written as each block decodes, so memory stays near
     * one block (at most 900 kB of data and its 3.6 MB table) whatever the stream's size.
     */
    fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = runSteps { streams(source, sink, limits) }

    /** The output of [decompress] as a source, decoded a block at a time. */
    fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = SteppedSource(source) { streams(source, it, limits) }

    private suspend fun Steps.streams(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        limits.checkOutputSize(0)
        val bits = MsbBits(SourceBuffer(source), "bzip2")
        val out = Output(limits, Int.MAX_VALUE, sink) { bits.byteOffset }
        decodeAll(bits, out)
        return out.finish()
    }

    /** Decode the one stream at the start of [source] to [sink]; return the bytes of [source] it took. */
    fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        limits.checkOutputSize(0)
        val bits = MsbBits(SourceBuffer(source), "bzip2")
        val out = Output(limits, Int.MAX_VALUE, sink) { bits.byteOffset }
        runSteps { decodeStream(bits, out) }
        out.finish()
        return bits.byteOffset
    }

    /** The block table, allocated at a stream's first block and kept for the streams after it. */
    private class Table(var tt: IntArray? = null)

    private suspend fun Steps.decodeAll(bits: MsbBits, out: Output) {
        var streams = 0
        val table = Table()
        while (streams == 0 || !atEndAfterZeros(bits)) {
            decodeStream(bits, out, table)
            streams++
        }
    }

    /**
     * True when no byte is left but zeros, which may pad the end of the file. False with another
     * byte next, which must start a new stream.
     */
    private fun atEndAfterZeros(bits: MsbBits): Boolean {
        if (!bits.has(8)) return true
        if (bits.window() ushr 24 != 0) return false
        while (bits.has(8)) {
            if (bits.window() ushr 24 != 0) throw ArchiveFormatException("bzip2: data after zero padding", bits.byteOffset)
            bits.drop(8)
        }
        return true
    }

    private suspend fun Steps.decodeStream(bits: MsbBits, out: Output, table: Table = Table()) {
        val start = bits.byteOffset
        if (!bits.has(32)) throw ArchiveFormatException("bzip2: truncated stream header", start)
        if (bits.read(8) != 'B'.code || bits.read(8) != 'Z'.code || bits.read(8) != 'h'.code) {
            throw ArchiveFormatException("bzip2: missing BZh signature", start)
        }
        val level = bits.read(8) - '0'.code
        if (level !in 1..9) throw ArchiveFormatException("bzip2: invalid block size level", start + 3)
        val maxBlock = level * 100_000
        out.checkDecoderMemory(4L * maxBlock)
        var combined = 0
        while (true) {
            val magic = bits.read(24).toLong() shl 24 or bits.read(24).toLong()
            when (magic) {
                0x177245385090L -> {
                    val stored = bits.read(32)
                    if (stored != combined) throw ArchiveFormatException("bzip2: stream CRC mismatch", bits.byteOffset)
                    bits.alignToByte()
                    return
                }
                0x314159265359L -> {
                    // An empty stream allocates nothing: a run of them costs no memory.
                    val tt = table.tt?.takeIf { it.size >= maxBlock } ?: IntArray(maxBlock).also { table.tt = it }
                    val crc = decodeBlock(bits, out, tt, maxBlock)
                    combined = (combined shl 1 or (combined ushr 31)) xor crc
                    out.endBlock()
                    yield(Unit)
                }
                else -> throw ArchiveFormatException("bzip2: invalid block signature", bits.byteOffset)
            }
        }
    }

    /** Decode one block into [out] and return its verified CRC. */
    private fun decodeBlock(bits: MsbBits, out: Output, tt: IntArray, maxBlock: Int): Int {
        val blockOffset = bits.byteOffset
        fun fail(message: String): Nothing = throw ArchiveFormatException("bzip2: $message", bits.byteOffset)
        val storedCrc = bits.read(32)
        val randomised = bits.bit() == 1
        val origPtr = bits.read(24)

        // Symbol map: which byte values occur, in sixteen groups of sixteen.
        val mtf = IntArray(256)
        var inUse = 0
        val groups = bits.read(16)
        for (i in 0 until 16) {
            if (groups and (0x8000 ushr i) == 0) continue
            val members = bits.read(16)
            for (j in 0 until 16) if (members and (0x8000 ushr j) != 0) mtf[inUse++] = i * 16 + j
        }
        if (inUse == 0) fail("block uses no symbols")
        val alphaSize = inUse + 2
        val endOfBlock = inUse + 1

        val nGroups = bits.read(3)
        if (nGroups !in 2..MAX_GROUPS) fail("invalid Huffman table count $nGroups")
        val nSelectors = bits.read(15)
        if (nSelectors < 1) fail("block has no selectors")
        val selectorOrder = IntArray(nGroups) { it }
        val kept = minOf(nSelectors, MAX_SELECTORS)
        val selectors = ByteArray(kept)
        for (i in 0 until nSelectors) {
            var j = 0
            while (bits.bit() == 1) if (++j >= nGroups) fail("invalid selector")
            // Undo the selector move-to-front coding.
            val table = selectorOrder[j]
            while (j > 0) { selectorOrder[j] = selectorOrder[j - 1]; j-- }
            selectorOrder[0] = table
            if (i < kept) selectors[i] = table.toByte()
        }

        val tables = Array(nGroups) {
            val lengths = IntArray(alphaSize)
            var current = bits.read(5)
            for (symbol in 0 until alphaSize) {
                while (true) {
                    if (current !in 1..MAX_CODE_LENGTH) fail("invalid code length $current")
                    if (bits.bit() == 0) break
                    current += if (bits.bit() == 0) 1 else -1
                }
                lengths[symbol] = current
            }
            // A table that no code can use fails when a symbol is read with it.
            MsbPrefixTable(alphaSize, MAX_CODE_LENGTH).apply { build(lengths) }
        }

        // Huffman, move-to-front and RUNA/RUNB decoding into tt's low bytes.
        val counts = IntArray(256)
        var size = 0
        var run = 0
        var weight = 1
        var group = 0
        decode@ while (true) {
            if (group >= kept) fail("selectors exhausted")
            val table = tables[selectors[group++].toInt()]
            for (i in 0 until GROUP_SIZE) {
                val symbol = bits.decode(table)
                if (symbol <= RUN_B) {
                    run += weight shl symbol // RUNA adds 1×weight, RUNB 2×weight
                    weight = weight shl 1
                    if (weight > maxBlock || run > maxBlock) fail("zero run exceeds the block size")
                    continue
                }
                if (run != 0) {
                    if (run > maxBlock - size) fail("block exceeds its declared size")
                    val value = mtf[0]
                    counts[value] += run
                    tt.fill(value, size, size + run)
                    size += run
                    run = 0
                    weight = 1
                }
                if (symbol == endOfBlock) break@decode
                if (size >= maxBlock) fail("block exceeds its declared size")
                val position = symbol - 1
                val value = mtf[position]
                if (position > 16) mtf.copyInto(mtf, 1, 0, position)
                else for (k in position downTo 1) mtf[k] = mtf[k - 1]
                mtf[0] = value
                counts[value]++
                tt[size++] = value
            }
        }
        if (origPtr !in 0 until size) fail("original pointer $origPtr outside block of $size")

        // Inverse Burrows-Wheeler transform: link each position to its successor.
        val starts = IntArray(256)
        var sum = 0
        for (i in 0 until 256) { starts[i] = sum; sum += counts[i] }
        for (i in 0 until size) {
            val value = tt[i] and 0xFF
            tt[starts[value]] = tt[starts[value]] or (i shl 8)
            starts[value]++
        }

        // Walk the chain, undo randomisation and the initial run-length stage, and check the CRC.
        var next = tt[origPtr] ushr 8
        var randomIndex = 0
        var randomCountdown = 0
        var previous = -1
        var repeat = 0
        for (i in 0 until size) {
            val entry = tt[next]
            next = entry ushr 8
            var value = entry and 0xFF
            if (randomised) {
                // libbzip2's BZ_RAND_UPD_MASK, then BZ_RAND_MASK.
                if (randomCountdown == 0) {
                    randomCountdown = RNUMS[randomIndex]
                    randomIndex = (randomIndex + 1) and 511
                }
                randomCountdown--
                if (randomCountdown == 1) value = value xor 1
            }
            if (repeat == 4) {
                for (k in 0 until value) out.write(previous)
                repeat = 0
                previous = -1
                continue
            }
            if (value == previous) repeat++ else { repeat = 1; previous = value }
            out.write(value)
        }
        // A fourth equal byte is always followed by its run length, as libbzip2 requires.
        if (repeat == 4) fail("block ends inside a run without its length")
        val actual = out.takeCrc()
        if (actual != storedCrc) throw ArchiveFormatException("bzip2: block CRC mismatch", blockOffset)
        return actual
    }

    /** Apply the randomisation mask to the first [n] bytes of [block], which is its own inverse. */
    internal fun randomise(block: ByteArray, n: Int) {
        var index = 0
        var countdown = 0
        for (i in 0 until n) {
            if (countdown == 0) {
                countdown = RNUMS[index]
                index = (index + 1) and 511
            }
            countdown--
            if (countdown == 1) block[i] = (block[i].toInt() xor 1).toByte()
        }
    }

    /** Output bounded by the caller's limits before each growth. */
    private class Output(
        private val limits: ArchiveLimits, private val compressedBytes: Int,
        /** With a sink, output goes there in chunks instead of growing one array. */
        private val sink: ByteSink? = null,
        /** For streamed input, the compressed bytes read so far, for the ratio. */
        private val compressedProgress: (() -> Long)? = null,
    ) {
        /** Check the block table a stream header asks for against [ArchiveLimits.maxDecoderMemory]. */
        fun checkDecoderMemory(bytes: Long) {
            if (bytes > limits.maxDecoderMemory) {
                throw DecompressionBombException("bzip2: a $bytes B block table exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
            }
        }

        private val builder = ByteArrayBuilder(4096)
        private val chunk = ByteArray(64 * 1024)
        private var pending = 0
        private var crc = Bzip2Crc()
        /** The bytes of [chunk] that [crc] has. */
        private var checked = 0
        private var size = 0L

        private fun reserve(n: Int) {
            limits.checkOutputSize(size + n)
            if (compressedProgress != null) limits.checkStreamRatio(compressedProgress.invoke(), size + n)
            else limits.checkRatio(compressedBytes.toLong(), size + n)
            size += n
        }

        fun write(value: Int) {
            if (pending == chunk.size) flush()
            chunk[pending++] = value.toByte()
        }

        /** The CRC of what was written since the last call. */
        fun takeCrc(): Int {
            crc.update(chunk, checked, pending - checked)
            checked = pending
            return crc.value().also { crc = Bzip2Crc() }
        }

        private fun flush() {
            crc.update(chunk, checked, pending - checked)
            checked = 0
            reserve(pending)
            if (sink != null) sink.write(chunk, 0, pending) else builder.append(chunk, 0, pending)
            pending = 0
        }

        /** Write what is pending to the sink, so a pause leaves nothing behind. */
        fun endBlock() {
            if (sink != null) flush()
        }

        /** Write what is pending to the sink and return the byte count. */
        fun finish(): Long {
            flush()
            return size
        }

        fun take(): ByteArray {
            flush()
            return builder.takeByteArray()
        }
    }

    // libbzip2's BZ2_rNums, the offsets between toggled bytes in randomised blocks.
    private val RNUMS = intArrayOf(
        619, 720, 127, 481, 931, 816, 813, 233, 566, 247, 985, 724, 205, 454, 863, 491,
        741, 242, 949, 214, 733, 859, 335, 708, 621, 574, 73, 654, 730, 472, 419, 436,
        278, 496, 867, 210, 399, 680, 480, 51, 878, 465, 811, 169, 869, 675, 611, 697,
        867, 561, 862, 687, 507, 283, 482, 129, 807, 591, 733, 623, 150, 238, 59, 379,
        684, 877, 625, 169, 643, 105, 170, 607, 520, 932, 727, 476, 693, 425, 174, 647,
        73, 122, 335, 530, 442, 853, 695, 249, 445, 515, 909, 545, 703, 919, 874, 474,
        882, 500, 594, 612, 641, 801, 220, 162, 819, 984, 589, 513, 495, 799, 161, 604,
        958, 533, 221, 400, 386, 867, 600, 782, 382, 596, 414, 171, 516, 375, 682, 485,
        911, 276, 98, 553, 163, 354, 666, 933, 424, 341, 533, 870, 227, 730, 475, 186,
        263, 647, 537, 686, 600, 224, 469, 68, 770, 919, 190, 373, 294, 822, 808, 206,
        184, 943, 795, 384, 383, 461, 404, 758, 839, 887, 715, 67, 618, 276, 204, 918,
        873, 777, 604, 560, 951, 160, 578, 722, 79, 804, 96, 409, 713, 940, 652, 934,
        970, 447, 318, 353, 859, 672, 112, 785, 645, 863, 803, 350, 139, 93, 354, 99,
        820, 908, 609, 772, 154, 274, 580, 184, 79, 626, 630, 742, 653, 282, 762, 623,
        680, 81, 927, 626, 789, 125, 411, 521, 938, 300, 821, 78, 343, 175, 128, 250,
        170, 774, 972, 275, 999, 639, 495, 78, 352, 126, 857, 956, 358, 619, 580, 124,
        737, 594, 701, 612, 669, 112, 134, 694, 363, 992, 809, 743, 168, 974, 944, 375,
        748, 52, 600, 747, 642, 182, 862, 81, 344, 805, 988, 739, 511, 655, 814, 334,
        249, 515, 897, 955, 664, 981, 649, 113, 974, 459, 893, 228, 433, 837, 553, 268,
        926, 240, 102, 654, 459, 51, 686, 754, 806, 760, 493, 403, 415, 394, 687, 700,
        946, 670, 656, 610, 738, 392, 760, 799, 887, 653, 978, 321, 576, 617, 626, 502,
        894, 679, 243, 440, 680, 879, 194, 572, 640, 724, 926, 56, 204, 700, 707, 151,
        457, 449, 797, 195, 791, 558, 945, 679, 297, 59, 87, 824, 713, 663, 412, 693,
        342, 606, 134, 108, 571, 364, 631, 212, 174, 643, 304, 329, 343, 97, 430, 751,
        497, 314, 983, 374, 822, 928, 140, 206, 73, 263, 980, 736, 876, 478, 430, 305,
        170, 514, 364, 692, 829, 82, 855, 953, 676, 246, 369, 970, 294, 750, 807, 827,
        150, 790, 288, 923, 804, 378, 215, 828, 592, 281, 565, 555, 710, 82, 896, 831,
        547, 261, 524, 462, 293, 465, 502, 56, 661, 821, 976, 991, 658, 869, 905, 758,
        745, 193, 768, 550, 608, 933, 378, 286, 215, 979, 792, 961, 61, 688, 793, 644,
        986, 403, 106, 366, 905, 644, 372, 567, 466, 434, 645, 210, 389, 550, 919, 135,
        780, 773, 635, 389, 707, 100, 626, 958, 165, 504, 920, 176, 193, 713, 857, 265,
        203, 50, 668, 108, 645, 990, 626, 197, 510, 357, 358, 850, 858, 364, 936, 638,
    )
}
