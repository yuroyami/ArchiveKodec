package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.codec.ringSize
import io.github.yuroyami.archivekodec.codec.runSteps
import io.github.yuroyami.archivekodec.codec.SteppedSource
import io.github.yuroyami.archivekodec.codec.Steps
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.LzOutput

/** Default properties for writing: lc=3, lp=0, pb=2, as xz and 7-Zip use. */
internal val DEFAULT_PROPERTIES = LzmaProperties(3, 0, 2)

/**
 * The largest dictionary the .lzma, LZMA2, xz and lzip writers declare up to level 6: 8 MiB, the
 * dictionary of `xz -6` and `lzip -6`, so a decoder needs no more memory for this output than for
 * the tools' default output, whatever the input size. Levels 7 to 9 declare the tools' larger
 * dictionaries (up to 64 MiB for xz, 32 MiB for lzip), never larger than the input rounded up.
 */
@ArchiveKodecSpi public const val WRITER_MAX_DICTIONARY: Int = 8 shl 20

/** Dictionary for writing: the input size rounded up to an LZMA2-encodable size, within 4 KiB and the preset's dictionary. */
internal fun writerDictionarySize(dataSize: Int, preset: LzmaPreset = LzmaPreset.DEFAULT): Int {
    val wanted = dataSize.coerceIn(4096, preset.dictionarySize)
    var bits = 0
    while (lzma2DictionarySize(bits) < wanted) bits++
    return lzma2DictionarySize(bits).toInt()
}

/** The LZMA2 dictionary-size property: `(2 | (bits & 1)) << (bits / 2 + 11)`, or 4 GiB - 1 at 40. */
@ArchiveKodecSpi public fun lzma2DictionarySize(bits: Int): Long =
    if (bits == 40) 0xFFFFFFFFL else (2L or (bits and 1).toLong()) shl (bits / 2 + 11)

internal fun lzma2DictionaryBits(size: Int): Int {
    var bits = 0
    while (lzma2DictionarySize(bits) < size.toLong()) bits++
    return bits
}

/**
 * The `.lzma` ("LZMA alone") format: a properties byte, a 32-bit dictionary size and a
 * 64-bit uncompressed size (all ones when unknown, which requires an end marker), then
 * one LZMA stream.
 */
internal object LzmaAlone {
    fun decompress(input: ByteArray, limits: ArchiveLimits): ByteArray {
        if (input.size < 13) throw ArchiveFormatException("LZMA: truncated header", 0)
        val properties = LzmaProperties.of(input[0].toInt() and 0xFF, 0)
        val dictionary = maxOf(4096L, readI32Le(input, 1).toLong() and 0xFFFFFFFFL)
        val size = readI32Le(input, 5).toLong() and 0xFFFFFFFFL or (readI32Le(input, 9).toLong() shl 32)
        if (size < -1) throw ArchiveFormatException("LZMA: uncompressed size exceeds Long", 5)
        if (size >= 0) {
            limits.checkOutputSize(size)
            limits.checkRatio(input.size.toLong(), size)
        }
        val out = LzOutput(limits, input.size)
        val rc = RangeDecoder(input, 13, input.size)
        decodeLzma(rc, LzmaModel.checked(properties, limits), out, size, dictionary, markerAllowed = true)
        if (rc.position != input.size) throw ArchiveFormatException("LZMA: trailing bytes after stream", rc.position.toLong())
        return out.take()
    }

    /**
     * Decode the stream read from [source] to [sink] and return the byte count. Output leaves
     * through a window of the dictionary, or of the declared size when that is smaller, which
     * [ArchiveLimits.maxDecoderMemory] bounds.
     */
    fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long {
        val input = io.github.yuroyami.archivekodec.codec.SourceBuffer(source)
        return runSteps { all(input, sink, limits) }
    }

    /** The output of [decompress] as a source, decoded a few thousand symbols at a time. */
    fun source(source: io.github.yuroyami.archivekodec.codec.ByteSource, limits: ArchiveLimits): io.github.yuroyami.archivekodec.codec.ByteSource =
        SteppedSource(source) { all(io.github.yuroyami.archivekodec.codec.SourceBuffer(source), it, limits) }

    private suspend fun Steps.all(input: io.github.yuroyami.archivekodec.codec.SourceBuffer, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long {
        val produced = decodeStream(input, sink, limits)
        if (!input.atEnd()) throw ArchiveFormatException("LZMA: trailing bytes after stream", input.streamPosition)
        return produced
    }

    /** Decode the one stream at the start of [source] to [sink]; return the bytes of [source] it took. */
    fun decodeMember(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long {
        val input = io.github.yuroyami.archivekodec.codec.SourceBuffer(source)
        runSteps { decodeStream(input, sink, limits) }
        return input.streamPosition
    }

    private suspend fun Steps.decodeStream(input: io.github.yuroyami.archivekodec.codec.SourceBuffer, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long {
        val header = ByteArray(13)
        input.readFully(header, 0, 13, "LZMA header")
        val properties = LzmaProperties.of(header[0].toInt() and 0xFF, 0)
        val dictionary = maxOf(4096L, readI32Le(header, 1).toLong() and 0xFFFFFFFFL)
        val size = readI32Le(header, 5).toLong() and 0xFFFFFFFFL or (readI32Le(header, 9).toLong() shl 32)
        if (size < -1) throw ArchiveFormatException("LZMA: uncompressed size exceeds Long", 5)
        if (size >= 0) limits.checkOutputSize(size)
        val window = if (size >= 0) minOf(dictionary, maxOf(size, 4096L)) else dictionary
        if (window > limits.maxDecoderMemory) {
            throw io.github.yuroyami.archivekodec.security.DecompressionBombException(
                "LZMA: a $window B dictionary exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
        }
        checkStreamWindow(window)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = window.toInt())
        val rc = RangeDecoder(input)
        out.compressedProgress = { rc.offset }
        decodeLzmaSteps(rc, LzmaModel.checked(properties, limits), out, size, dictionary)
        rc.release()
        out.flush()
        return out.produced
    }

    fun compress(data: ByteArray, preset: LzmaPreset = LzmaPreset.DEFAULT): ByteArray {
        val dictionary = writerDictionarySize(data.size, preset)
        val out = ByteArrayBuilder(maxOf(64, data.size / 3))
        out.append(DEFAULT_PROPERTIES.byte.toByte())
        for (i in 0 until 4) out.append((dictionary ushr (8 * i)).toByte())
        for (i in 0 until 8) out.append((data.size.toLong() ushr (8 * i)).toByte())
        val rc = RangeEncoder(out)
        LzmaEncoder(data, DEFAULT_PROPERTIES, dictionary, preset = preset).encode(rc, 0, data.size)
        rc.flush()
        return out.takeByteArray()
    }

    /**
     * Streaming `.lzma`: the header declares an unknown size, and an end marker closes the stream.
     * The encoder keeps a dictionary-sized window twice over plus up to [STEP] bytes of input
     * not yet encoded, and the finder of that window: by default ([LzmaPreset.STREAMING]) a
     * 4 MiB window and its hash chains, so memory stays near 30 MiB whatever the input's size.
     */
    class EncoderSession(
        private val sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        preset: LzmaPreset = LzmaPreset.STREAMING,
        /** Write ZIP's LZMA header (method 14) in place of the `.lzma` one. */
        zip: Boolean = false,
        /** Write no header at all: 7z's LZMA coder, whose properties go in the 7z header. */
        raw: Boolean = false,
    ) : io.github.yuroyami.archivekodec.codec.EncoderSession {
        private val dictionary = preset.dictionarySize
        private val capacity = ringSize(dictionary) + dictionary + 2 * STEP + 1024
        private val encoder = LzmaEncoder(ByteArray(capacity), DEFAULT_PROPERTIES, dictionary, valid = 0, reach = dictionary, preset = preset)
        private val out = ByteArrayBuilder(STEP)
        private val rc = RangeEncoder(out)
        /** The next position to encode. */
        private var p = 0
        private var finished = false

        init {
            val header = if (zip) ZipLzma.header(dictionary) else ByteArray(13) { -1 }.also { header ->
                header[0] = DEFAULT_PROPERTIES.byte.toByte()
                for (i in 0 until 4) header[1 + i] = (dictionary ushr (8 * i)).toByte()
            }
            if (!raw) sink.write(header, 0, header.size)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            while (at < end) {
                val n = minOf(end - at, STEP)
                // Room for n more: what is dropped is a ring behind p, out of every match's reach.
                if (encoder.size + n > capacity) {
                    encoder.slide()
                    p -= encoder.ring
                }
                encoder.append(bytes, at, n)
                at += n
                // Encode once a step is waiting, leaving a longest match of input to look ahead into.
                if (encoder.size - p >= STEP) p = encoder.encode(rc, p, encoder.size - MATCH_MAX_LENGTH)
                if (out.size >= STEP) drain()
            }
        }

        /** Writes the bytes the range coder has settled; `.lzma` cannot end a piece early. */
        override fun flush() {
            check(!finished) { "the session is finished" }
            drain()
        }

        override fun finish() {
            if (finished) return
            finished = true
            p = encoder.encode(rc, p, encoder.size)
            encoder.encodeEndMarker(rc, p)
            rc.flush()
            drain()
        }

        private fun drain() {
            if (out.size == 0) return
            val bytes = out.takeByteArray()
            sink.write(bytes, 0, bytes.size)
        }

        private companion object {
            const val STEP = 256 shl 10
        }
    }
}

/**
 * LZMA2: LZMA in chunks of at most 2 MiB uncompressed and 64 KiB compressed, plus
 * uncompressed chunks. Each chunk says whether the dictionary, the state and the
 * properties reset; the first chunk must reset the dictionary.
 */
internal object Lzma2 {
    private const val MAX_UNPACKED = 1 shl 21
    private const val MAX_PACKED = 1 shl 16

    /**
     * Decode one LZMA2 stream read from [input] into [out], ending at its 0x00 control byte, and
     * return the compressed bytes it took. Each chunk, at most 64 KiB, is decoded where it lies in the
     * input's buffer.
     */
    suspend fun Steps.decode(input: io.github.yuroyami.archivekodec.codec.SourceBuffer, out: LzOutput, dictionarySize: Long): Long {
        val start = input.streamPosition
        var model: LzmaModel? = null
        var needDictionaryReset = true
        var needProperties = true
        fun fail(message: String, at: Long = input.streamPosition): Nothing = throw ArchiveFormatException("LZMA2: $message", at)
        while (true) {
            val chunkStart = input.streamPosition
            val control = input.read()
            if (control < 0) fail("truncated stream: no end marker")
            if (control == 0) return input.streamPosition - start
            if (control >= 0xE0 || control == 1) {
                needProperties = true
                needDictionaryReset = false
                out.dictionaryStart = out.size
            } else if (needDictionaryReset) {
                fail("first chunk does not reset the dictionary", chunkStart)
            }
            if (control < 0x80) {
                if (control > 2) fail("invalid control byte $control", chunkStart)
                if (!input.ensure(2)) fail("truncated chunk header", chunkStart)
                val size = be16(input, 0) + 1
                input.position += 2
                if (!input.ensure(size)) fail("truncated uncompressed chunk", chunkStart)
                out.put(input.buffer, input.position, size)
                input.position += size
                out.flush()
                yield(Unit)
                continue
            }
            val headerSize = if (control >= 0xC0) 5 else 4
            if (!input.ensure(headerSize)) fail("truncated chunk header", chunkStart)
            val unpacked = ((control and 0x1F) shl 16) + be16(input, 0) + 1
            val packed = be16(input, 2) + 1
            if (control >= 0xC0) {
                val properties = LzmaProperties.of(input.buffer[input.position + 4].toInt() and 0xFF, chunkStart + 5)
                if (properties.lc + properties.lp > 4) fail("lc + lp exceeds 4")
                needProperties = false
                model = model?.also { it.reset(properties) } ?: LzmaModel(properties)
            } else if (needProperties) {
                fail("LZMA chunk before any properties", chunkStart)
            } else if (control >= 0xA0) {
                model!!.reset()
            }
            input.position += headerSize
            if (!input.ensure(packed)) fail("truncated LZMA chunk", chunkStart)
            val end = input.position + packed
            val rc = RangeDecoder(input.buffer, input.position, end)
            decodeLzma(rc, model!!, out, unpacked.toLong(), dictionarySize, markerAllowed = false)
            if (rc.position != end || !rc.isFinishedOk) fail("chunk does not end at its declared size", chunkStart)
            input.position = end
            out.flush()
            yield(Unit)
        }
    }

    fun decompress(input: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = LzOutput(limits, input.size)
        val end = decode(input, out, 0xFFFFFFFFL)
        if (end != input.size) throw ArchiveFormatException("LZMA2: trailing bytes after stream", end.toLong())
        return out.take()
    }

    /** Decode the stream at the start of [input] into [out], and return the position after it. */
    fun decode(input: ByteArray, out: LzOutput, dictionarySize: Long): Int {
        val source = io.github.yuroyami.archivekodec.codec.SourceBuffer(input)
        runSteps { decode(source, out, dictionarySize) }
        return source.position
    }

    private fun be16(input: io.github.yuroyami.archivekodec.codec.SourceBuffer, at: Int): Int {
        val i = input.position + at
        return (input.buffer[i].toInt() and 0xFF shl 8) or (input.buffer[i + 1].toInt() and 0xFF)
    }

    /**
     * Encode [data] as LZMA2 chunks, keeping the dictionary and the state across chunks, as
     * liblzma does.
     */
    fun encode(data: ByteArray, dictionarySize: Int, out: ByteArrayBuilder, terminate: Boolean = true, preset: LzmaPreset = LzmaPreset.DEFAULT) {
        val chunks = Chunks(LzmaEncoder(data, DEFAULT_PROPERTIES, dictionarySize, preset = preset), out)
        chunks.encode(data.size)
        chunks.close()
        if (terminate) out.append(0)
    }

    /**
     * Cuts what [encoder] writes into chunks for [out]. A chunk that does not shrink is stored
     * uncompressed instead, and the next LZMA chunk then resets the state.
     */
    private class Chunks(private val encoder: LzmaEncoder, private val out: ByteArrayBuilder) {
        /** The next position to encode, and where the open chunk starts. */
        var position = 0
            private set
        private var start = 0
        private var packed = ByteArrayBuilder(1024)
        private var rc: RangeEncoder? = null
        private var propertiesSent = false
        private var first = true
        private var stateReset = true

        /** Encode up to [end]. The last chunk stays open while it is short. */
        fun encode(end: Int) {
            while (position < end) {
                val coder = rc ?: open()
                position = encoder.encode(coder, position, minOf(end, start + MAX_UNPACKED), MAX_PACKED - 256L)
                if (position - start == MAX_UNPACKED || coder.pendingSize >= MAX_PACKED - 256L) close()
            }
        }

        private fun open(): RangeEncoder {
            if (stateReset) {
                encoder.model.reset()
                encoder.discardPath()
            }
            start = position
            packed = ByteArrayBuilder(MAX_PACKED)
            return RangeEncoder(packed).also { rc = it }
        }

        /** Write the open chunk, if there is one. */
        fun close() {
            val coder = rc ?: return
            coder.flush()
            rc = null
            val unpacked = position - start
            if (packed.size < unpacked && packed.size <= MAX_PACKED) {
                val reset = if (first) 3 else if (!propertiesSent) 2 else if (stateReset) 1 else 0
                out.append((0x80 or (reset shl 5) or ((unpacked - 1) ushr 16)).toByte())
                out.append(((unpacked - 1) ushr 8).toByte()); out.append((unpacked - 1).toByte())
                out.append(((packed.size - 1) ushr 8).toByte()); out.append((packed.size - 1).toByte())
                if (reset >= 2) out.append(DEFAULT_PROPERTIES.byte.toByte())
                out.append(packed.takeByteArray())
                propertiesSent = true
                stateReset = false
            } else {
                stateReset = true
                var at = start
                while (at < position) {
                    val size = minOf(MAX_PACKED, position - at)
                    out.append((if (first) 1 else 2).toByte())
                    out.append(((size - 1) ushr 8).toByte()); out.append((size - 1).toByte())
                    out.append(encoder.input, at, size)
                    at += size
                    first = false
                }
            }
            first = false
        }

        /** Follow [LzmaEncoder.slide], which dropped [by] bytes. */
        fun slide(by: Int) {
            position -= by
            start -= by
        }
    }

    /**
     * LZMA2 chunks of input that arrives in pieces, without the end marker. The encoder keeps the
     * dictionary and the open chunk's input, so matches reach back over the whole dictionary.
     */
    class Stream(private val sink: io.github.yuroyami.archivekodec.codec.ByteSink, preset: LzmaPreset) : io.github.yuroyami.archivekodec.codec.EncoderUnit {
        private val capacity = ringSize(preset.dictionarySize) + preset.dictionarySize + MAX_UNPACKED + 2 * STEP + 1024
        private val encoder = LzmaEncoder(ByteArray(capacity), DEFAULT_PROPERTIES, preset.dictionarySize, valid = 0, reach = preset.dictionarySize, preset = preset)
        private val out = ByteArrayBuilder(MAX_PACKED)
        private val chunks = Chunks(encoder, out)

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var at = offset
            val end = offset + length
            while (at < end) {
                val n = minOf(end - at, STEP)
                // Room for n more: what is dropped is out of every match's reach and before the open chunk.
                if (encoder.size + n > capacity) {
                    encoder.slide()
                    chunks.slide(encoder.ring)
                }
                encoder.append(bytes, at, n)
                at += n
                // Encode once a step is waiting, leaving a longest match of input to look ahead into.
                if (encoder.size - chunks.position >= STEP) chunks.encode(encoder.size - MATCH_MAX_LENGTH)
                drain()
            }
        }

        override fun flush() {
            chunks.encode(encoder.size)
            chunks.close()
            drain()
        }

        override fun finish(): Unit = flush()

        private fun drain() {
            if (out.size == 0) return
            val bytes = out.takeByteArray()
            sink.write(bytes, 0, bytes.size)
        }

        private companion object {
            const val STEP = 256 shl 10
        }
    }

    fun compress(data: ByteArray, preset: LzmaPreset = LzmaPreset.DEFAULT): ByteArray {
        val out = ByteArrayBuilder(maxOf(64, data.size / 3))
        encode(data, writerDictionarySize(data.size, preset), out, preset = preset)
        return out.takeByteArray()
    }

    /**
     * Decode a raw stream read from [source] to [sink]. Raw LZMA2 declares no dictionary, so
     * output leaves through a window of [ArchiveLimits.maxDecoderMemory] (at most 1 GiB), and a
     * match that reaches further back fails; the 256 MiB default covers every dictionary that
     * `xz -9` and 7-Zip's presets use.
     */
    fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long =
        runSteps { raw(source, sink, limits) }

    /** The output of [decompress] as a source, decoded a chunk at a time. */
    fun source(source: io.github.yuroyami.archivekodec.codec.ByteSource, limits: ArchiveLimits): io.github.yuroyami.archivekodec.codec.ByteSource =
        SteppedSource(source) { raw(source, it, limits) }

    private suspend fun Steps.raw(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits): Long {
        val input = io.github.yuroyami.archivekodec.codec.SourceBuffer(source)
        val window = minOf(limits.maxDecoderMemory, MAX_STREAM_WINDOW.toLong()).toInt().coerceAtLeast(4096)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = window)
        out.compressedProgress = { input.streamPosition }
        decode(input, out, window.toLong())
        out.flush()
        if (!input.atEnd()) throw ArchiveFormatException("LZMA2: trailing bytes after stream", input.streamPosition)
        return out.produced
    }

    private const val MAX_STREAM_WINDOW = 1 shl 30

    /**
     * Decode a 7z LZMA2 coder's stream of [size] bytes with a [dictionary] its properties
     * declare: output leaves through a window of the dictionary, or of the size when that is
     * smaller, which [ArchiveLimits.maxDecoderMemory] bounds.
     */
    fun decompress(
        source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        limits: ArchiveLimits, dictionary: Long, size: Long,
    ): Long {
        val window = (if (size >= 0) minOf(dictionary, maxOf(size, 4096L)) else dictionary).coerceAtLeast(4096L)
        if (window > limits.maxDecoderMemory) {
            throw io.github.yuroyami.archivekodec.security.DecompressionBombException(
                "LZMA2: a $window B dictionary exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
        }
        val input = io.github.yuroyami.archivekodec.codec.SourceBuffer(source)
        checkStreamWindow(window)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = window.toInt())
        out.compressedProgress = { input.streamPosition }
        runSteps { decode(input, out, dictionary) }
        out.flush()
        return out.produced
    }

    /**
     * Streaming raw LZMA2: one run of chunks over the preset's dictionary ([Stream]), and the end
     * marker at [finish]. Input of up to [hold] bytes is encoded whole, with a dictionary of its size.
     */
    class EncoderSession(
        private val sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        private val preset: LzmaPreset = LzmaPreset.STREAMING,
        hold: Int = BLOCK,
    ) : io.github.yuroyami.archivekodec.codec.UnitEncoderSession(hold, unitForEmpty = false) {
        /** The largest dictionary the output needs. */
        var dictionary: Int = writerDictionarySize(0, preset)
            private set

        override fun whole(data: ByteArray) {
            val size = writerDictionarySize(data.size, preset)
            dictionary = maxOf(dictionary, size)
            val out = ByteArrayBuilder(maxOf(64, data.size / 3))
            encode(data, size, out, terminate = false, preset = preset)
            val bytes = out.takeByteArray()
            sink.write(bytes, 0, bytes.size)
        }

        override fun begin(): io.github.yuroyami.archivekodec.codec.EncoderUnit {
            dictionary = maxOf(dictionary, writerDictionarySize(Int.MAX_VALUE, preset))
            return Stream(sink, preset)
        }

        override fun end(): Unit = sink.write(byteArrayOf(0), 0, 1)
    }

    private const val BLOCK = 2 shl 20
}

/**
 * ZIP method 14 (APPNOTE 5.8.8): a two-byte LZMA SDK version, a two-byte properties
 * length (5), the properties byte and a 32-bit dictionary size, then the LZMA stream.
 * An end marker is optional, so the entry's declared size bounds the stream.
 */
internal object ZipLzma {
    /**
     * ZIP's LZMA header (APPNOTE 5.8.8): the LZMA SDK version that wrote the stream (9.20, as a
     * constant so output never depends on the build), the properties size 5, the properties byte
     * and the dictionary size.
     */
    fun header(dictionary: Int): ByteArray = ByteArray(9).also { header ->
        header[0] = 9; header[1] = 20; header[2] = 5; header[3] = 0
        header[4] = DEFAULT_PROPERTIES.byte.toByte()
        for (i in 0 until 4) header[5 + i] = (dictionary ushr (8 * i)).toByte()
    }

    /**
     * ZIP method 14 for [data]: [header], then one LZMA stream closed by an end marker, which the
     * writer announces with general purpose bit 1. The dictionary is the input's size rounded up
     * (at least 4 KiB), within [preset]'s.
     */
    fun compress(data: ByteArray, preset: LzmaPreset = LzmaPreset.DEFAULT): ByteArray {
        val dictionary = writerDictionarySize(data.size, preset)
        val out = ByteArrayBuilder(maxOf(64, data.size / 3))
        out.append(header(dictionary))
        val rc = RangeEncoder(out)
        val encoder = LzmaEncoder(data, DEFAULT_PROPERTIES, dictionary, preset = preset)
        val end = encoder.encode(rc, 0, data.size)
        encoder.encodeEndMarker(rc, end)
        rc.flush()
        return out.takeByteArray()
    }

    fun decompress(input: ByteArray, limits: ArchiveLimits, size: Long): ByteArray {
        if (input.size < 9) throw ArchiveFormatException("ZIP LZMA: truncated header", 0)
        val propertiesLength = (input[2].toInt() and 0xFF) or (input[3].toInt() and 0xFF shl 8)
        if (propertiesLength != 5) throw ArchiveFormatException("ZIP LZMA: properties length $propertiesLength is not 5", 2)
        val properties = LzmaProperties.of(input[4].toInt() and 0xFF, 4)
        val dictionary = maxOf(4096L, readI32Le(input, 5).toLong() and 0xFFFFFFFFL)
        val out = LzOutput(limits, input.size)
        val rc = RangeDecoder(input, 9, input.size)
        decodeLzma(rc, LzmaModel.checked(properties, limits), out, size, dictionary, markerAllowed = true)
        if (rc.position != input.size) throw ArchiveFormatException("ZIP LZMA: trailing bytes after stream", rc.position.toLong())
        return out.take()
    }

    /**
     * Decode a 7z LZMA coder's raw stream of [size] bytes (or to its end marker when -1) with
     * five property bytes, through a window of the dictionary or the size when smaller.
     */
    fun decompressRaw(
        source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink,
        limits: ArchiveLimits, properties: ByteArray, size: Long,
    ): Long {
        if (properties.size < 5) throw ArchiveFormatException("7z: LZMA properties are too short")
        val lc = LzmaProperties.of(properties[0].toInt() and 0xFF, 0)
        val dictionary = maxOf(4096L, readI32Le(properties, 1).toLong() and 0xFFFFFFFFL)
        if (size >= 0) limits.checkOutputSize(size)
        val window = if (size >= 0) minOf(dictionary, maxOf(size, 4096L)) else dictionary
        if (window > limits.maxDecoderMemory) {
            throw io.github.yuroyami.archivekodec.security.DecompressionBombException(
                "LZMA: a $window B dictionary exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
        }
        val input = io.github.yuroyami.archivekodec.codec.SourceBuffer(source)
        checkStreamWindow(window)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = window.toInt())
        val rc = RangeDecoder(input)
        out.compressedProgress = { rc.offset }
        decodeLzma(rc, LzmaModel.checked(lc, limits), out, size, dictionary, markerAllowed = true)
        rc.release()
        out.flush()
        return out.produced
    }

    /**
     * Decode one ZIP LZMA member read from [source] to [sink]: [size] bytes, or up to the end
     * marker when [size] is -1. Output leaves through a window of the dictionary, or of the
     * size when that is smaller, which [ArchiveLimits.maxDecoderMemory] bounds.
     */
    fun decompress(source: io.github.yuroyami.archivekodec.codec.ByteSource, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits, size: Long): Long {
        val input = io.github.yuroyami.archivekodec.codec.SourceBuffer(source)
        val header = ByteArray(9)
        input.readFully(header, 0, 9, "ZIP LZMA header")
        val propertiesLength = (header[2].toInt() and 0xFF) or (header[3].toInt() and 0xFF shl 8)
        if (propertiesLength != 5) throw ArchiveFormatException("ZIP LZMA: properties length $propertiesLength is not 5", 2)
        val properties = LzmaProperties.of(header[4].toInt() and 0xFF, 4)
        val dictionary = maxOf(4096L, readI32Le(header, 5).toLong() and 0xFFFFFFFFL)
        if (size >= 0) limits.checkOutputSize(size)
        val window = if (size >= 0) minOf(dictionary, maxOf(size, 4096L)) else dictionary
        if (window > limits.maxDecoderMemory) {
            throw io.github.yuroyami.archivekodec.security.DecompressionBombException(
                "ZIP LZMA: a $window B dictionary exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
        }
        checkStreamWindow(window)
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink, window = window.toInt())
        val rc = RangeDecoder(input)
        out.compressedProgress = { rc.offset }
        decodeLzma(rc, LzmaModel.checked(properties, limits), out, size, dictionary, markerAllowed = true)
        rc.release()
        out.flush()
        if (!input.atEnd()) throw ArchiveFormatException("ZIP LZMA: trailing bytes after stream", input.streamPosition)
        return out.produced
    }
}

/** The largest window a streamed decoder can keep in one array next to its 1 MiB output chunk. */
internal const val MAX_STREAM_WINDOW: Long = Int.MAX_VALUE - 8L - (1L shl 20)

/** Refuse a window no array can hold, before it is narrowed to an Int. */
internal fun checkStreamWindow(window: Long) {
    if (window > MAX_STREAM_WINDOW) {
        throw io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException("LZMA: a $window B dictionary is larger than a streamed decoder can hold")
    }
}
