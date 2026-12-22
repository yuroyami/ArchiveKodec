package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.codec.EncoderUnit
import io.github.yuroyami.archivekodec.codec.UnitEncoderSession
import io.github.yuroyami.archivekodec.codec.IndependentChunks
import io.github.yuroyami.archivekodec.codec.EncodedChunk
import io.github.yuroyami.archivekodec.codec.runSteps
import io.github.yuroyami.archivekodec.codec.SteppedSource
import io.github.yuroyami.archivekodec.codec.Steps
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.LzOutput

/**
 * The lzip format (`.lz`, version 1): members of a 6-byte header (`LZIP`, version 1 and a coded
 * dictionary size), an LZMA stream with lc 3, lp 0 and pb 2 that ends with an end marker, and a
 * 20-byte trailer: the CRC-32 of the data, the data size and the member size. Members may be
 * concatenated; their data is joined.
 */
internal object Lzip {
    private const val HEADER = 6
    private const val TRAILER = 20
    private val PROPERTIES = LzmaProperties(3, 0, 2)

    fun isLzip(bytes: ByteArray): Boolean = bytes.size >= 5 &&
        bytes[0] == 'L'.code.toByte() && bytes[1] == 'Z'.code.toByte() && bytes[2] == 'I'.code.toByte() && bytes[3] == 'P'.code.toByte()

    fun decompress(input: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = LzOutput(limits, input.size)
        runSteps { members(SourceBuffer(input), out, limits) }
        return out.take()
    }

    /**
     * Decode every member read from [source] to [sink] and return the byte count. Output leaves
     * through a window of the member's dictionary, which [ArchiveLimits.maxDecoderMemory]
     * bounds, and the ratio is measured against the compressed bytes read so far.
     */
    fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = runSteps { members(source, sink, limits) }

    /** The output of [decompress] as a source, decoded a few thousand symbols at a time. */
    fun source(source: ByteSource, limits: ArchiveLimits): ByteSource = SteppedSource(source) { members(source, it, limits) }

    private suspend fun Steps.members(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val out = LzOutput(limits, Int.MAX_VALUE, sink = sink)
        members(SourceBuffer(source), out, limits)
        return out.produced
    }

    private suspend fun Steps.members(input: SourceBuffer, out: LzOutput, limits: ArchiveLimits) {
        val crc = Crc32()
        // While a member decodes, its range decoder holds the read position, not the buffer.
        var rc: RangeDecoder? = null
        out.compressedProgress = { (rc?.offset ?: input.streamPosition) }
        out.onWrite = { b, o, n -> crc.update(b, o, n) }
        val header = ByteArray(TRAILER)
        var members = 0
        while (true) {
            // Zero bytes may pad the end of the file, as after gzip and xz streams.
            if (members > 0) {
                if (input.atEnd()) break
                if (input.buffer[input.position].toInt() == 0) {
                    val at = input.streamPosition
                    if (!input.skipZeros()) throw ArchiveFormatException("lzip: data after zero padding", at)
                    break
                }
            }
            val start = input.streamPosition
            if (!input.ensure(HEADER + 5 + TRAILER) || !isLzip(input.buffer.copyOfRange(input.position, input.position + 5))) {
                throw ArchiveFormatException("lzip: missing or truncated member header", start)
            }
            input.readFully(header, 0, HEADER, "lzip header")
            val version = header[4].toInt() and 0xFF
            if (version != 1) throw ArchiveUnsupportedException("lzip: version $version is not supported", start + 4)
            val dictionary = dictionarySize(header[5].toInt() and 0xFF, start + 5)
            if (out.slides && dictionary > limits.maxDecoderMemory) {
                throw DecompressionBombException("lzip: a $dictionary B dictionary exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
            }
            out.dropHistory()
            out.window = dictionary.toInt()
            crc.reset()
            val outStart = out.produced
            val decoder = RangeDecoder(input)
            rc = decoder
            if (!decodeLzmaSteps(decoder, LzmaModel(PROPERTIES), out, -1, dictionary)) {
                throw ArchiveFormatException("lzip: the LZMA stream has no end marker", start)
            }
            decoder.release()
            rc = null
            out.flush()
            val trailer = input.streamPosition
            if (!input.ensure(TRAILER)) throw ArchiveFormatException("lzip: truncated member trailer", trailer)
            input.readFully(header, 0, TRAILER, "lzip trailer")
            val size = out.produced - outStart
            if ((readI32Le(header, 0).toLong() and 0xFFFFFFFFL) != crc.value()) throw ArchiveFormatException("lzip: CRC-32 mismatch", trailer)
            if (readU64(header, 4) != size) throw ArchiveFormatException("lzip: data size $size does not match the trailer's ${readU64(header, 4)}", trailer + 4)
            if (readU64(header, 12) != trailer + TRAILER - start) throw ArchiveFormatException("lzip: member size does not match the trailer", trailer + 12)
            members++
        }
    }

    fun compress(data: ByteArray, preset: LzmaPreset = LzmaPreset.DEFAULT): ByteArray {
        // A power of two that covers the data, from 4 KiB up to the preset's dictionary like the other LZMA writers.
        val bits = dictionaryBits(minOf(preset.dictionarySize, data.size))
        val dictionary = 1 shl bits
        val out = ByteArrayBuilder(maxOf(64, data.size / 3))
        "LZIP".encodeToByteArray().forEach { out.append(it) }
        out.append(1)
        out.append(bits.toByte())
        val rc = RangeEncoder(out)
        val encoder = LzmaEncoder(data, PROPERTIES, dictionary, preset = preset)
        encoder.encode(rc, 0, data.size)
        encoder.encodeEndMarker(rc, data.size)
        rc.flush()
        val crc = Crc32.of(data)
        for (i in 0 until 4) out.append((crc ushr (8 * i)).toByte())
        for (i in 0 until 8) out.append((data.size.toLong() ushr (8 * i)).toByte())
        val memberSize = out.size.toLong() + 8
        for (i in 0 until 8) out.append((memberSize ushr (8 * i)).toByte())
        return out.toByteArray()
    }

    /** One member whose input arrives in pieces. */
    private class StreamedMember(private val sink: ByteSink, preset: LzmaPreset) : EncoderUnit {
        private val crc = Crc32()
        private var read = 0L
        private var written = 0L
        private val counted = ByteSink { bytes, offset, length -> written += length; sink.write(bytes, offset, length) }
        private val lzma: LzmaAlone.EncoderSession

        init {
            val header = "LZIP".encodeToByteArray() + byteArrayOf(1, dictionaryBits(preset.dictionarySize).toByte())
            counted.write(header, 0, header.size)
            lzma = LzmaAlone.EncoderSession(counted, preset, raw = true)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            crc.update(bytes, offset, length)
            read += length
            lzma.write(bytes, offset, length)
        }

        override fun flush(): Unit = lzma.flush()

        override fun finish() {
            lzma.finish()
            val trailer = ByteArray(TRAILER)
            for (i in 0 until 4) trailer[i] = (crc.value() ushr (8 * i)).toByte()
            for (i in 0 until 8) trailer[4 + i] = (read ushr (8 * i)).toByte()
            for (i in 0 until 8) trailer[12 + i] = ((written + TRAILER) ushr (8 * i)).toByte()
            counted.write(trailer, 0, TRAILER)
        }
    }

    /** Streaming lzip: one member for all input, as `lzip` writes, unless [flush] ends it. */
    internal class EncoderSession(private val sink: ByteSink, private val preset: LzmaPreset) :
        UnitEncoderSession(CHUNK, unitForEmpty = true), IndependentChunks {
        override val chunkSize: Int get() = CHUNK
        override val encodesEmptyInput: Boolean get() = true
        override fun start(): ByteArray = ByteArray(0)
        override fun encodeChunk(data: ByteArray): EncodedChunk = EncodedChunk(compress(data, preset), data.size)
        override fun end(chunks: List<EncodedChunk>): ByteArray = ByteArray(0)

        override fun whole(data: ByteArray) {
            val bytes = compress(data, preset)
            sink.write(bytes, 0, bytes.size)
        }

        override fun begin(): EncoderUnit = StreamedMember(sink, preset)

        /** LZMA can only be cut at a member's end. */
        override fun flush(): Unit = fullFlush()
    }

    private const val CHUNK = 2 shl 20

    /** The smallest power of two, from 4 KiB up, that holds [size] bytes, as an exponent. */
    private fun dictionaryBits(size: Int): Int {
        var bits = 12
        while ((1 shl bits) < size) bits++
        return bits
    }

    /** Bits 4 to 0 give a power of two from 2^12 to 2^29; bits 7 to 5 subtract that many sixteenths. */
    private fun dictionarySize(code: Int, offset: Long): Long {
        val bits = code and 0x1F
        if (bits !in 12..29) throw ArchiveFormatException("lzip: invalid dictionary size code $code", offset)
        val base = 1L shl bits
        val size = base - (base / 16) * (code ushr 5)
        if (size < 4096) throw ArchiveFormatException("lzip: dictionary smaller than 4 KiB", offset)
        return size
    }

    private fun readU64(bytes: ByteArray, at: Int): Long =
        (readI32Le(bytes, at).toLong() and 0xFFFFFFFFL) or (readI32Le(bytes, at + 4).toLong() shl 32)
}
