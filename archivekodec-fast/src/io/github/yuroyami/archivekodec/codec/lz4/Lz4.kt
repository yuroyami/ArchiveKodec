package io.github.yuroyami.archivekodec.codec.lz4

import io.github.yuroyami.archivekodec.util.LzOutput
import io.github.yuroyami.archivekodec.codec.runSteps
import io.github.yuroyami.archivekodec.codec.SteppedSource
import io.github.yuroyami.archivekodec.codec.Steps
import io.github.yuroyami.archivekodec.checksum.XxHash32Streaming
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.ByteSink
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.XxHash32
import io.github.yuroyami.archivekodec.codec.EncoderMatchTable
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.le64
import io.github.yuroyami.archivekodec.util.le32
import io.github.yuroyami.archivekodec.util.byteArrayCapacity
import io.github.yuroyami.archivekodec.util.copyMatch
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.readI64Le
import io.github.yuroyami.archivekodec.util.readU32Le

/**
 * LZ4: block format (the LZ77 token codec) + frame format (`.lz4`, magic
 * `0x184D2204`). Implemented in pure Kotlin, with no entropy stage.
 *
 * Frame decoding supports independent and linked blocks, consumes concatenated frames
 * and skippable metadata, and verifies each
 * frame's declared content size, header and advertised block/content xxHash32 checksums.
 * Encoder writes a minimal frame (block-independent,
 * 4 MiB max block, no optional checksums) with a greedy block compressor that keeps
 * one match candidate per hash-table slot, skips more input after repeated misses, and
 * a stored-block fallback when a block doesn't shrink.
 */
public object Lz4 {

    private const val MAGIC = 0x184D2204L
    private const val LEGACY_MAGIC = 0x184C2102L
    private const val LEGACY_BLOCK = 8 shl 20
    /** LZ4_compressBound of a legacy block: the most compressed bytes 8 MiB can take. */
    private const val LEGACY_BOUND = LEGACY_BLOCK + LEGACY_BLOCK / 255 + 16L
    private const val SKIPPABLE_FIRST = 0x184D2A50L
    private const val SKIPPABLE_LAST = 0x184D2A5FL
    private const val MIN_MATCH = 4
    private const val MF_LIMIT = 12          // last 12 bytes are never the start of a match
    private const val LAST_LITERALS = 5      // last 5 bytes are always literals
    private const val MAX_BLOCK = 4 * 1024 * 1024
    private const val HISTORY_WINDOW = 64 * 1024
    private const val HASH_BITS = 16

    /* ─── Block format ───────────────────────────────────────────────────── */

    /**
     * Decompress one LZ4 block in `src[sOff, sEnd)`. [expectedSize] is a reservation hint and
     * [maximum] caps the output.
     * A final literal sequence is required; after a match it must contain at least five bytes.
     * Empty output is encoded by a zero token, rather than an empty byte sequence.
     */
    @Throws(ArchiveException::class)
    public fun blockDecompress(src: ByteArray, sOff: Int, sEnd: Int, expectedSize: Int = -1, maximum: Int = Int.MAX_VALUE): ByteArray {
        // A reservation hint cannot cause a large allocation for malformed input.
        val out = LzOutput(ArchiveLimits.UNBOUNDED, 0)
        out.sizeHint = maxOf(0, expectedSize)
        decodeBlock(src, sOff, sEnd, out, maximum)
        return out.take()
    }

    /**
     * Decompress one LZ4 block in `src[sOff, sEnd)` whose matches may reach into [dictionary], as
     * liblz4's `LZ4_decompress_safe_usingDict` does: the dictionary's content comes just before
     * the block's output. [maximum] caps the output.
     */
    @Throws(ArchiveException::class)
    public fun blockDecompress(src: ByteArray, sOff: Int, sEnd: Int, dictionary: Lz4Dictionary, maximum: Int = Int.MAX_VALUE): ByteArray {
        val out = LzOutput(ArchiveLimits.UNBOUNDED, 0)
        decodeBlock(src, sOff, sEnd, out, maximum, dictionary = dictionary.content, dictionariesGiven = true)
        return out.take()
    }

    /**
     * Decode the block `src[sOff, sEnd)` into [out]. Its matches may reach into the last
     * [historySize] bytes of [out], and before those into [dictionary]. [srcBase] is the offset
     * of `src[0]` in the whole input, for error positions.
     */
    private fun decodeBlock(
        src: ByteArray, sOff: Int, sEnd: Int, out: LzOutput, blockMaximum: Int,
        srcBase: Long = 0, declaredSize: Long? = null, frameOutput: Long = 0, sizeOffset: Long = 6, historySize: Int = 0,
        dictionaryId: Long? = null, dictionary: ByteArray? = null, dictionariesGiven: Boolean = false,
    ) {
        fun fail(message: String, at: Int): Nothing = throw ArchiveFormatException("lz4: $message", srcBase + at)
        if (sOff < 0 || sEnd < sOff || sEnd > src.size) fail("invalid block slice [$sOff, $sEnd)", sOff)
        var s = sOff
        var hasMatch = false
        // The block is written in place, from start to o, and counted when it ends or needs room.
        var buf = out.bytes
        var o = out.size
        var end = o + out.room
        // Where the block starts in buf; below 0 once that part has left the buffer.
        var start = o
        // Takes the positions as arguments: a local function that captured the vars would box them.
        fun tooLong(required: Long, at: Int): Nothing {
            if (required > blockMaximum) fail("decoded block exceeds maximum $blockMaximum", at)
            throw contentSizeMismatch(frameOutput + required, declaredSize!!, sizeOffset)
        }
        // The most this block may decode, worked out once, so each sequence compares Ints
        // (Long arithmetic is emulated on Kotlin/JS).
        val budget = minOf(blockMaximum.toLong(), if (declaredSize != null) declaredSize - frameOutput else Long.MAX_VALUE).toInt()
        while (s < sEnd) {
            val tokenAt = s
            val token = src[s++].toInt() and 0xFF
            var litLen = token ushr 4
            if (litLen == 15) {
                var b: Int
                do {
                    if (s >= sEnd) fail("truncated block", s)
                    b = src[s++].toInt() and 0xFF
                    if (litLen > Int.MAX_VALUE - 255) fail("length exceeds ByteArray limit", s)
                    litLen += b
                } while (b == 255)
            }
            if (litLen > sEnd - s) fail("truncated block", s)
            if (litLen == sEnd - s && hasMatch && litLen < LAST_LITERALS) {
                fail("final literals after a match must contain at least $LAST_LITERALS bytes", tokenAt)
            }
            if (litLen > budget - (o - start)) tooLong((o - start).toLong() + litLen, s)
            if (litLen > end - o) {
                start -= o
                out.advance(o - out.size)
                out.reserve(litLen)
                buf = out.bytes; o = out.size; end = o + out.room
                start += o
            }
            if (litLen > 0) src.copyInto(buf, o, s, s + litLen)
            o += litLen
            s += litLen
            if (s == sEnd) { // last sequence: literals only
                out.advance(o - out.size)
                return
            }

            if (2 > sEnd - s) fail("truncated block", s)
            val offset = (src[s].toInt() and 0xFF) or ((src[s + 1].toInt() and 0xFF) shl 8)
            s += 2
            if (offset == 0) fail("invalid match offset 0", s - 2)
            val availableHistory = o - start + historySize
            // The bytes of the match that come from the dictionary, which precedes the history.
            val fromDictionary = offset - availableHistory
            if (fromDictionary > 0 && (dictionary == null || fromDictionary > dictionary.size)) {
                if (dictionary != null) {
                    fail("match offset $offset exceeds available history $availableHistory and the ${dictionary.size} B dictionary", s - 2)
                }
                val message = "match offset $offset exceeds available history $availableHistory"
                if (dictionaryId != null) {
                    if (dictionariesGiven) {
                        fail("$message; dictionary ID $dictionaryId is none of those given", s - 2)
                    }
                    throw ArchiveUnsupportedException("lz4: $message; dictionary ID $dictionaryId is not supplied", srcBase + s - 2)
                }
                // Dictionary IDs are optional. Missing history does not establish
                // whether an untagged block needs a dictionary or is malformed.
                fail("$message; an external dictionary may be required", s - 2)
            }
            var matchLen = token and 0xF
            if (matchLen == 15) {
                var b: Int
                do {
                    if (s >= sEnd) fail("truncated block", s)
                    b = src[s++].toInt() and 0xFF
                    if (matchLen > Int.MAX_VALUE - 255 - MIN_MATCH) fail("match length exceeds ByteArray limit", s)
                    matchLen += b
                } while (b == 255)
            }
            matchLen += MIN_MATCH
            if (matchLen > budget - (o - start)) tooLong((o - start).toLong() + matchLen, s)
            if (matchLen > end - o) {
                start -= o
                out.advance(o - out.size)
                out.reserve(matchLen)
                buf = out.bytes; o = out.size; end = o + out.room
                start += o
            }
            // History and this block share one buffer. The distance check above
            // still excludes prior blocks in independent frames and prior frames.
            if (fromDictionary > 0) {
                val head = minOf(matchLen, fromDictionary)
                dictionary!!.copyInto(buf, o, dictionary.size - fromDictionary, dictionary.size - fromDictionary + head)
                o += head
                if (matchLen > head) o = copyMatch(buf, o, offset, matchLen - head)
            } else {
                o = copyMatch(buf, o, offset, matchLen)
            }
            hasMatch = true
        }
        fail("missing final literal sequence", sEnd)
    }

    /**
     * Greedy LZ4 block compressor over a slice. Always produces a conformant block. A
     * [sharedTable] spanning earlier blocks lets matches reach into them (linked blocks).
     */
    @Throws(ArchiveException::class)
    public fun blockCompress(
        data: ByteArray, offset: Int = 0, length: Int = data.size - offset, sharedTable: EncoderMatchTable? = null,
    ): ByteArray {
        require(offset >= 0 && length >= 0 && offset <= data.size && length <= data.size - offset) {
            "lz4: invalid input slice"
        }
        val end = offset + length
        val out = BlockOutput(maxOf(16, length / 2))
        if (length < MF_LIMIT + 1) {
            emitLastLiterals(out, data, offset, end)
            return out.bytes.copyOf(out.size)
        }
        val table = sharedTable ?: EncoderMatchTable(HASH_BITS, length, offset)
        // The first byte a match may reach: a shared table also knows what comes before this block.
        val first = if (sharedTable == null) offset else 0
        val mfLimit = end - MF_LIMIT
        val matchLimit = end - LAST_LITERALS
        var anchor = offset
        var i = offset
        var misses = 0
        while (i < mfLimit) {
            val word = readI32Le(data, i)
            val ref = table.put(hash(word), i)
            if (ref >= 0 && i - ref <= 0xFFFF && readI32Le(data, ref) == word) {
                val len = matchLength(data, ref, i, matchLimit - i)
                // The match may have started before the probe that found it.
                var back = 0
                while (i - back > anchor && ref - back > first && data[i - back - 1] == data[ref - back - 1]) back++
                emitSequence(out, data, anchor, i - back, i - ref, len + back)
                i += len
                anchor = i
                misses = 0
            } else {
                misses++
                // Probe every byte near matches, then cross incompressible runs
                // with a growing step. Cap the addition at the search boundary.
                val step = 1 + (misses ushr 6)
                i += minOf(step, mfLimit - i)
            }
        }
        emitLastLiterals(out, data, anchor, end)
        return out.bytes.copyOf(out.size)
    }

    /**
     * Compress `data[offset, offset + length)` into one LZ4 block whose matches may reach into
     * [dictionary], as liblz4's `LZ4_compress_fast_continue` after `LZ4_loadDict` (level 1 or 2)
     * or LZ4HC's after `LZ4_loadDictHC` (levels 3 to 12). Decode it with the same dictionary.
     */
    @Throws(ArchiveException::class)
    public fun blockCompress(data: ByteArray, offset: Int, length: Int, dictionary: Lz4Dictionary, level: Int = 1): ByteArray {
        require(offset >= 0 && length >= 0 && offset <= data.size && length <= data.size - offset) {
            "lz4: invalid input slice"
        }
        require(level in Lz4Options.LEVELS) { "LZ4 level $level is outside ${Lz4Options.LEVELS}" }
        val content = dictionary.content
        return compressAfter(content + data.copyOfRange(offset, offset + length), content.size, level)
    }

    /** One block of `buffer[start, buffer.size)`, whose matches may reach back to the start of [buffer]. */
    private fun compressAfter(buffer: ByteArray, start: Int, level: Int): ByteArray =
        if (level >= Lz4Hc.MIN_LEVEL) {
            Lz4Hc.blockCompress(buffer, start, buffer.size - start, level, Lz4Hc.matcher(buffer, level, 0))
        } else {
            blockCompress(buffer, start, buffer.size - start, dictionaryTable(buffer, start))
        }

    /** A match table over [buffer] that already holds every position of the dictionary before [dictionaryEnd]. */
    private fun dictionaryTable(buffer: ByteArray, dictionaryEnd: Int): EncoderMatchTable {
        val table = EncoderMatchTable(HASH_BITS, buffer.size)
        var i = 0
        while (i < dictionaryEnd && i <= buffer.size - 4) {
            table.put(hash(readI32Le(buffer, i)), i)
            i++
        }
        return table
    }

    /**
     * The block compressor of a frame with [dictionary]: independent blocks each start from the
     * dictionary, and linked blocks follow it as they follow each other.
     */
    private fun dictionaryCompressor(data: ByteArray, dictionary: ByteArray, options: Lz4Options): (Int, Int) -> ByteArray {
        val level = options.level
        if (!options.linkedBlocks) {
            return { pos, length -> compressAfter(dictionary + data.copyOfRange(pos, pos + length), dictionary.size, level) }
        }
        val buffer = dictionary + data
        val base = dictionary.size
        if (level >= Lz4Hc.MIN_LEVEL) {
            val matcher = Lz4Hc.matcher(buffer, level, 0)
            return { pos, length -> Lz4Hc.blockCompress(buffer, base + pos, length, level, matcher) }
        }
        val table = dictionaryTable(buffer, base)
        return { pos, length -> blockCompress(buffer, base + pos, length, table) }
    }

    /** The first four bytes already match; the final five literals are outside [maximum]. */
    private fun matchLength(data: ByteArray, first: Int, second: Int, maximum: Int): Int {
        var length = MIN_MATCH
        while (length <= maximum - 4) {
            val different = readI32Le(data, first + length) xor readI32Le(data, second + length)
            if (different != 0) {
                // Little-endian words put the first differing byte in the low bits.
                return length + (different.countTrailingZeroBits() ushr 3)
            }
            length += 4
        }
        while (length < maximum && data[first + length] == data[second + length]) length++
        return length
    }

    private fun emitSequence(out: BlockOutput, data: ByteArray, anchor: Int, matchPos: Int, offset: Int, matchLen: Int) {
        val litLen = matchPos - anchor
        val mlen = matchLen - MIN_MATCH
        // Token, lengths (one byte per 255), literals, offset.
        out.room(litLen + litLen / 255 + mlen / 255 + 6)
        val token = ((if (litLen >= 15) 15 else litLen) shl 4) or (if (mlen >= 15) 15 else mlen)
        out.put(token)
        writeLength(out, litLen)
        data.copyInto(out.bytes, out.size, anchor, anchor + litLen)
        out.size += litLen
        out.put(offset)
        out.put(offset ushr 8)
        writeLength(out, mlen)
    }

    private fun emitLastLiterals(out: BlockOutput, data: ByteArray, anchor: Int, end: Int) {
        val litLen = end - anchor
        out.room(litLen + litLen / 255 + 2)
        out.put((if (litLen >= 15) 15 else litLen) shl 4)
        writeLength(out, litLen)
        data.copyInto(out.bytes, out.size, anchor, end)
        out.size += litLen
    }

    /** Write the 255-chunked extension bytes for a length >= 15, into room already made. */
    private fun writeLength(out: BlockOutput, length: Int) {
        if (length < 15) return
        var r = length - 15
        while (r >= 255) { out.put(255); r -= 255 }
        out.put(r)
    }

    /** The block compressor's output: [room] makes space for a sequence, [put] writes a byte. */
    private class BlockOutput(capacity: Int) {
        var bytes = ByteArray(capacity)
        var size = 0

        fun room(extra: Int) {
            if (extra > bytes.size - size) bytes = bytes.copyOf(byteArrayCapacity(bytes.size, size, extra))
        }

        fun put(value: Int) {
            bytes[size++] = value.toByte()
        }
    }

    private fun hash(v: Int): Int = (v * -1640531535) ushr (32 - HASH_BITS)

    /* ─── Frame format (.lz4) ────────────────────────────────────────────── */

    /**
     * Compress [data] into a complete LZ4 frame (no optional checksums, 4 MiB blocks).
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun frameCompress(data: ByteArray): ByteArray = frameCompress(data, Lz4Options.DEFAULT)

    /**
     * Compress [data] into a complete LZ4 frame shaped by [options]: block size, block and
     * content checksums, the content size in the header, linked blocks and the level.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun frameCompress(data: ByteArray, options: Lz4Options): ByteArray {
        val out = ByteArrayBuilder(maxOf(32, data.size / 2))
        out.le32(MAGIC)
        val dictionaryId = options.dictionary?.id
        val flg = 0x40 or (if (options.linkedBlocks) 0 else 0x20) or (if (options.blockChecksum) 0x10 else 0) or
            (if (options.contentSize) 0x08 else 0) or (if (options.contentChecksum) 0x04 else 0) or
            (if (dictionaryId != null) 0x01 else 0)
        val bd = options.blockSize.code shl 4
        val descriptorStart = out.size
        out.append(flg.toByte())
        out.append(bd.toByte())
        if (options.contentSize) out.le64(data.size.toLong())
        if (dictionaryId != null) out.le32(dictionaryId)
        val descriptor = out.toByteArray().copyOfRange(descriptorStart, out.size)
        val hc = (XxHash32.hash(descriptor).toInt() ushr 8) and 0xFF
        out.append(hc.toByte())

        val maxBlock = options.blockSize.bytes
        // Linked blocks share one match table, so a block can match the 64 KiB before it.
        val highCompression = options.level >= Lz4Hc.MIN_LEVEL
        val shared = if (!highCompression && options.linkedBlocks && data.size > maxBlock) EncoderMatchTable(HASH_BITS, data.size) else null
        val linkedMatcher = if (highCompression && options.linkedBlocks) Lz4Hc.matcher(data, options.level, 0) else null
        val withDictionary = options.dictionary?.let { dictionaryCompressor(data, it.content, options) }
        var pos = 0
        while (pos < data.size) {
            val chunkLength = minOf(data.size - pos, maxBlock)
            val comp = if (withDictionary != null) {
                withDictionary(pos, chunkLength)
            } else if (highCompression) {
                Lz4Hc.blockCompress(data, pos, chunkLength, options.level, linkedMatcher ?: Lz4Hc.matcher(data, options.level, pos))
            } else {
                blockCompress(data, pos, chunkLength, shared)
            }
            val blockStart = out.size
            if (comp.size < chunkLength) {
                out.le32(comp.size.toLong())
                out.append(comp)
            } else {
                out.le32(chunkLength.toLong() or 0x80000000L) // high bit = uncompressed
                out.append(data, pos, chunkLength)
            }
            if (options.blockChecksum) {
                val stored = if (comp.size < chunkLength) comp else data.copyOfRange(pos, pos + chunkLength)
                out.le32(XxHash32.hash(stored))
            }
            pos += chunkLength
            check(out.size > blockStart)
        }
        out.le32(0L) // end mark
        if (options.contentChecksum) out.le32(XxHash32.hash(data))
        return out.toByteArray()
    }

    /**
     * Decompress the complete sequence of standard and skippable LZ4 frames.
     * Skippable payloads produce no output; malformed or truncated trailing bytes fail.
     * The combined output obeys [limits]; the compression ratio is that of each standard frame,
     * so other frames and metadata cannot dilute it.
     * Each optional content size is checked before growth and must match that frame's
     * output. Version and reserved bits are validated. Dictionary-tagged self-contained
     * blocks remain readable. Linked blocks can refer to the preceding 64 KiB of
     * this frame's output; independent blocks have no preceding-block history.
     * A match requiring unavailable dictionary history raises
     * [ArchiveUnsupportedException] with the declared ID. An untagged missing-history
     * match remains malformed, since an external dictionary cannot be inferred reliably.
     * Legacy frames (`lz4 -l`) are decoded: independent blocks of up to 8 MiB until the input
     * ends or another frame begins. Empty input is malformed.
     *
     * @throws ArchiveFormatException for malformed frames, invalid matches or failed size/checksum validation.
     * @throws ArchiveUnsupportedException for unavailable declared dictionary history.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if an output or compression-ratio limit is exceeded.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun frameDecompress(input: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray =
        frameDecompress(input, limits, emptyList())

    /**
     * Decompress LZ4 frames as [frameDecompress] does, with [dictionaries] for blocks that match
     * into one, as `lz4 -d -D dict` does. A frame that names a dictionary ID uses the dictionary
     * with that ID, or else the first without an ID; a frame that names none uses the first
     * dictionary. A frame's dictionary counts towards [ArchiveLimits.maxDecoderMemory].
     *
     * @throws ArchiveFormatException as [frameDecompress], and for a match beyond the dictionary
     *   or into a dictionary ID none of [dictionaries] has.
     * @throws ArchiveUnsupportedException for a match into a named dictionary when [dictionaries] is empty.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun frameDecompress(input: ByteArray, limits: ArchiveLimits, dictionaries: List<Lz4Dictionary>): ByteArray {
        val out = LzOutput(limits, input.size)
        runSteps { frames(SourceBuffer(input), out, limits, member = false, dictionaries) }
        return out.take()
    }

    /**
     * Decode every frame read from [source] to [sink] and return the byte count: standard,
     * skippable and legacy frames, as [frameDecompress] reads them. Each block, at most 8 MiB,
     * is read whole, and linked blocks keep the last 64 KiB of output as history, so memory
     * stays near one block. The ratio is measured against the compressed bytes read so far.
     */
    @Throws(ArchiveException::class)
    public fun frameDecompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long =
        frameDecompress(source, sink, limits, emptyList())

    /**
     * Decode every frame read from [source] to [sink], as [frameDecompress] does, with
     * [dictionaries] picked for each frame as the array overload picks them.
     */
    @Throws(ArchiveException::class)
    public fun frameDecompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits, dictionaries: List<Lz4Dictionary>): Long =
        runSteps { frames(source, sink, limits, dictionaries) }

    /** The output of [frameDecompress] as a source, decoded a block at a time. */
    internal fun frameSource(source: ByteSource, limits: ArchiveLimits, dictionaries: List<Lz4Dictionary> = emptyList()): ByteSource =
        SteppedSource(source) { frames(source, it, limits, dictionaries) }

    /**
     * Decode the one frame at the start of [source] to [sink] and return the bytes of [source] it
     * took. A legacy frame has no end mark: it ends at the end of the input or before four bytes
     * that are no block size, such as zero padding or another stream's magic, as the kernel reads
     * an initramfs.
     */
    internal fun decodeMember(
        source: ByteSource, sink: ByteSink, limits: ArchiveLimits, dictionaries: List<Lz4Dictionary> = emptyList(),
    ): Long {
        val input = SourceBuffer(source)
        runSteps { frames(input, slidingOutput(input, sink, limits), limits, member = true, dictionaries) }
        return input.streamPosition
    }

    /** An output for [sink] that keeps the history of linked blocks. */
    private fun slidingOutput(input: SourceBuffer, sink: ByteSink, limits: ArchiveLimits): LzOutput {
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = HISTORY_WINDOW)
        out.compressedProgress = { input.streamPosition }
        return out
    }

    private suspend fun Steps.frames(source: ByteSource, sink: ByteSink, limits: ArchiveLimits, dictionaries: List<Lz4Dictionary>): Long {
        val input = SourceBuffer(source)
        val out = slidingOutput(input, sink, limits)
        frames(input, out, limits, member = false, dictionaries)
        return out.produced
    }

    /** Decode every frame of [input] into [out], or with [member] the first one that carries data. */
    private suspend fun Steps.frames(input: SourceBuffer, out: LzOutput, limits: ArchiveLimits, member: Boolean, dictionaries: List<Lz4Dictionary>) {
        fun need(n: Int, what: String) {
            if (!input.ensure(n)) throw ArchiveFormatException("lz4: truncated $what", input.streamPosition)
        }
        fun u32(what: String): Long {
            need(4, what)
            return readU32Le(input.buffer, input.position).also { input.position += 4 }
        }
        var frames = 0
        while (frames == 0 || (!member && !input.atEnd())) {
            val frameStart = input.streamPosition
            when (val magic = u32("frame")) {
                in SKIPPABLE_FIRST..SKIPPABLE_LAST -> {
                    var skip = u32("frame")
                    val payload = input.streamPosition
                    while (skip > 0) {
                        if (!input.ensure(1)) throw ArchiveFormatException("lz4: truncated skippable payload", payload)
                        val n = minOf(skip, input.available.toLong()).toInt()
                        input.position += n
                        skip -= n
                    }
                    // A skippable frame carries no data; the member is the frame after it.
                    if (member) continue
                }
                // Legacy frames (`lz4 -l`, the kernel's initramfs): independent blocks of up to
                // 8 MiB of output, each after its compressed size, until the input ends or
                // another frame's magic number appears where a size would be.
                LEGACY_MAGIC -> while (if (member) input.ensure(4) else !input.atEnd()) {
                    need(4, "frame")
                    val size = readU32Le(input.buffer, input.position)
                    if (size == MAGIC || size == LEGACY_MAGIC || size in SKIPPABLE_FIRST..SKIPPABLE_LAST) break
                    val invalid = size == 0L || size > LEGACY_BOUND
                    if (invalid && member) break
                    if (invalid) throw ArchiveFormatException("lz4: invalid legacy block size $size", input.streamPosition)
                    input.position += 4
                    // The block and its output, at most LEGACY_BLOCK bytes, are held at once.
                    if (out.slides) limits.checkDecoderMemory(size + LEGACY_BLOCK, "lz4: a $size B legacy block")
                    need(size.toInt(), "frame")
                    val end = input.position + size.toInt()
                    decodeBlock(input.buffer, input.position, end, out, LEGACY_BLOCK, srcBase = input.base)
                    input.position = end
                    out.flush()
                    yield(Unit)
                }
                MAGIC -> frame(input, out, limits, dictionaries, frameStart, ::need)
                else -> throw ArchiveFormatException("lz4: unrecognized frame magic 0x${magic.toString(16)}", frameStart)
            }
            frames++
        }
    }

    /** Decode the frame that starts at [frameStart], whose magic number was read. */
    private suspend fun Steps.frame(
        input: SourceBuffer, out: LzOutput, limits: ArchiveLimits, dictionaries: List<Lz4Dictionary>, frameStart: Long, need: (Int, String) -> Unit,
    ) {
        need(2, "frame")
        val flg = input.buffer[input.position].toInt() and 0xFF
        val bd = input.buffer[input.position + 1].toInt() and 0xFF
        if (flg ushr 6 != 1) throw ArchiveFormatException("lz4: invalid frame version ${flg ushr 6}", frameStart + 4)
        if (flg and 0x02 != 0) throw ArchiveFormatException("lz4: reserved FLG bit is set", frameStart + 4)
        val blockMaximum = when ((bd ushr 4) and 7) {
            4 -> 64 * 1024
            5 -> 256 * 1024
            6 -> 1024 * 1024
            7 -> MAX_BLOCK
            else -> throw ArchiveFormatException("lz4: invalid block maximum descriptor", frameStart + 5)
        }
        if (bd and 0x8F != 0) throw ArchiveFormatException("lz4: reserved BD bits are set", frameStart + 5)
        // A block, its output and the history of linked blocks are held at once.
        if (out.slides) limits.checkDecoderMemory(2L * blockMaximum + 2 * HISTORY_WINDOW, "lz4: a frame of $blockMaximum B blocks")
        val blockChecksum = flg and 0x10 != 0
        val linked = flg and 0x20 == 0
        val sizeBytes = if (flg and 0x08 != 0) 8 else 0
        val descriptorSize = 2 + sizeBytes + (if (flg and 0x01 != 0) 4 else 0)
        need(descriptorSize, "frame")
        if (!input.ensure(descriptorSize + 1)) throw ArchiveFormatException("lz4: truncated header checksum", input.streamPosition + descriptorSize)
        val at = input.position
        val declaredBits = if (sizeBytes > 0) readI64Le(input.buffer, at + 2) else null
        val dictionaryId = if (flg and 0x01 != 0) readU32Le(input.buffer, at + 2 + sizeBytes) else null
        if ((XxHash32.hash(input.buffer, at, descriptorSize) ushr 8).toInt() and 0xFF != input.buffer[at + descriptorSize].toInt() and 0xFF) {
            throw ArchiveFormatException("lz4: header checksum mismatch", input.streamPosition + descriptorSize)
        }
        input.position += descriptorSize + 1
        val dictionary = dictionaryFor(dictionaries, dictionaryId, limits, frameStart)
        val sizeOffset = frameStart + 6
        val frameBase = out.produced
        val declared = declaredBits?.let { size ->
            // Earlier frames use the same budget. Below 0 is a size above Long.MAX_VALUE.
            val remaining = limits.maxUncompressedBytes - frameBase
            if (size < 0 || size > remaining) {
                throw DecompressionBombException(
                    "declared frame output ${size.toULong()} B exceeds remaining output limit $remaining B", sizeOffset, null, null,
                )
            }
            if (!out.slides) {
                // An impossible declaration can fail before any block is read.
                limits.checkRatio(input.streamPosition - frameStart + input.available, size)
                if (size > Int.MAX_VALUE - out.size) {
                    throw ArchiveFormatException("lz4: declared content size $size exceeds remaining ByteArray limit", sizeOffset)
                }
                out.sizeHint = out.size + size.toInt()
            }
            size
        }
        val content = if (flg and 0x04 != 0) XxHash32Streaming() else null
        out.onWrite = content?.let { it::update }
        while (true) {
            need(4, "frame")
            val raw = readU32Le(input.buffer, input.position)
            input.position += 4
            if (raw == 0L) break // the end mark, distinct from an empty stored block
            val size = (raw and 0x7FFFFFFFL).toInt()
            if (size > blockMaximum) throw ArchiveFormatException("lz4: block size $size exceeds maximum $blockMaximum", input.streamPosition - 4)
            need(size, "frame")
            if (blockChecksum) {
                if (!input.ensure(size + 4)) throw ArchiveFormatException("lz4: truncated block checksum", input.streamPosition + size)
                if (XxHash32.hash(input.buffer, input.position, size) != readU32Le(input.buffer, input.position + size)) {
                    throw ArchiveFormatException("lz4: block checksum mismatch", input.streamPosition + size)
                }
            }
            val frameOutput = out.produced - frameBase
            if (raw and 0x80000000L != 0L) {
                if (declared != null && frameOutput + size > declared) throw contentSizeMismatch(frameOutput + size, declared, sizeOffset)
                out.put(input.buffer, input.position, size)
            } else {
                decodeBlock(
                    input.buffer, input.position, input.position + size, out, blockMaximum, input.base, declared, frameOutput, sizeOffset,
                    historySize = if (linked) minOf(frameOutput, HISTORY_WINDOW.toLong()).toInt() else 0,
                    dictionaryId, dictionary, dictionariesGiven = dictionaries.isNotEmpty(),
                )
            }
            input.position += if (blockChecksum) size + 4 else size
            out.flush()
            // Each frame answers for its own ratio, so padding and other frames cannot hide it. An
            // array is measured as a whole, below, so a repetitive start does not fail.
            if (out.slides) limits.checkStreamRatio(input.streamPosition - frameStart, out.produced - frameBase)
            yield(Unit)
        }
        out.onWrite = null
        val frameOutput = out.produced - frameBase
        if (declared != null && frameOutput != declared) throw contentSizeMismatch(frameOutput, declared, sizeOffset)
        if (content != null) {
            need(4, "content checksum")
            if (content.value() != readU32Le(input.buffer, input.position)) {
                throw ArchiveFormatException("lz4: content checksum mismatch", input.streamPosition)
            }
            input.position += 4
        }
        if (!out.slides) limits.checkRatio(input.streamPosition - frameStart, frameOutput)
    }

    /**
     * The dictionary of a frame that names [id], or none: the one with that ID, else the first
     * without an ID; for a frame that names none, the first. Its content is decoder memory.
     */
    private fun dictionaryFor(dictionaries: List<Lz4Dictionary>, id: Long?, limits: ArchiveLimits, offset: Long): ByteArray? {
        if (dictionaries.isEmpty()) return null
        val dictionary = (if (id == null) dictionaries.first() else dictionaries.firstOrNull { it.id == id } ?: dictionaries.firstOrNull { it.id == null })
            ?: return null
        if (dictionary.size > limits.maxDecoderMemory) {
            throw DecompressionBombException(
                "lz4: a ${dictionary.size} B dictionary exceeds the decoder memory limit ${limits.maxDecoderMemory} B", offset, null, null,
            )
        }
        return dictionary.content
    }

    private fun contentSizeMismatch(required: Long, declared: Long, offset: Long) =
        ArchiveFormatException("lz4: content size mismatch: required $required B, declared $declared B", offset)
}
