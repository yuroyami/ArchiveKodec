package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.checksum.Adler32
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.wrapper.GzipHeader
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * Streaming DEFLATE: input is encoded in chunks of [CHUNK] bytes (levels 10 to 12: libdeflate's
 * 300,000-byte block length; Zopfli: its 1,000,000-byte master blocks), each with the last
 * 32 KiB before it as history, so matches still reach back across chunks, and each but the
 * last ending with a sync flush. Memory stays near one chunk whatever the input size. The
 * output is one valid DEFLATE stream; it is slightly larger than a whole-array encode because
 * each chunk starts its own blocks.
 */
@ArchiveKodecSpi public open class DeflateEncoderSession(
    private val options: DeflateOptions,
    private val sink: ByteSink,
) : EncoderSession {
    /** Deflate64 instead: a 64 KiB window and its own length codes. */
    internal open val deflate64: Boolean get() = false
    private val window = if (deflate64) 1 shl 16 else 1 shl options.windowBits

    /** The encoder of levels 0 to 9, which keeps its history and hash tables from chunk to chunk. */
    private val deflater = if (!deflate64 && (options.iterations > 0 || options.level > 9)) null else
        Deflater(ByteArray(Deflater.streamCapacity(window)), options, deflate64, streaming = true)

    // The other encoders take each chunk alone, with the history as its dictionary.
    private val chunk = ByteArray(if (deflater != null) 0 else if (options.iterations > 0) ZOPFLI_CHUNK else NEAR_OPTIMAL_CHUNK)
    private var size = 0
    private var history: ByteArray? = options.dictionaryBytes
    private var finished = false

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        check(!finished) { "the session is finished" }
        require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
        consumed(bytes, offset, length)
        var at = offset
        val end = offset + length
        while (at < end) {
            if (deflater != null) {
                val n = minOf(end - at, CHUNK - deflater.pending)
                deflater.append(bytes, at, n)
                at += n
                if (deflater.pending == CHUNK) encode(final = false)
                continue
            }
            val n = minOf(end - at, chunk.size - size)
            bytes.copyInto(chunk, size, at, at + n)
            size += n
            at += n
            if (size == chunk.size) encode(final = false)
        }
    }

    override fun flush() {
        check(!finished) { "the session is finished" }
        if (size > 0 || (deflater != null && deflater.pending > 0)) encode(final = false)
    }

    /** A sync flush, after which matches no longer reach back before it: a DEFLATE full flush. */
    override fun fullFlush() {
        flush()
        history = null
        deflater?.reset()
    }

    override fun finish() {
        if (finished) return
        encode(final = true)
        finished = true
        trailer()
    }

    /** Hear about input before it is encoded, for a wrapper's checksum. */
    protected open fun consumed(bytes: ByteArray, offset: Int, length: Int) {}

    /** Write what follows the DEFLATE stream. */
    protected open fun trailer() {}

    private fun encode(final: Boolean) {
        if (deflater != null) {
            val out = deflater.encodeChunk(final)
            sink.write(out, 0, out.size)
            return
        }
        val input = chunk.copyOf(size)
        val chunkOptions = history?.let { previous -> options.copy { dictionary = previous } } ?: options
        val out = deflateChunk(input, chunkOptions, final, deflate64)
        sink.write(out, 0, out.size)
        // The next chunk may match into the last window of this one, and of the history before it.
        val joined = (history ?: ByteArray(0)) + input
        history = if (joined.isEmpty()) null else joined.copyOfRange(maxOf(0, joined.size - window), joined.size)
        size = 0
    }

    public companion object {
        public const val CHUNK: Int = Deflater.CHUNK
        private const val NEAR_OPTIMAL_CHUNK = 300_000
        private const val ZOPFLI_CHUNK = 1_000_000
    }
}

/** Streaming Deflate64, a chunk at a time with the last 64 KiB as the next chunk's history. */
internal class Deflate64EncoderSession(sink: ByteSink) : DeflateEncoderSession(DeflateOptions.DEFAULT, sink) {
    override val deflate64: Boolean get() = true
}

/** Streaming zlib: the two-byte header, DEFLATE chunks and the Adler-32 trailer. */
internal class ZlibEncoderSession(options: DeflateOptions, private val sink: ByteSink) : DeflateEncoderSession(options, sink) {
    private val adler = Adler32()

    init {
        require(options.dictionaryBytes == null) { "a streamed zlib stream takes no preset dictionary" }
        val cmf = ((options.windowBits - 8) shl 4) or 8
        val level = when {
            options.iterations > 0 -> 3
            options.level < 2 -> 0
            options.level < 6 -> 1
            options.level == 6 -> 2
            else -> 3
        }
        var flg = level shl 6
        flg += 31 - (cmf * 256 + flg) % 31
        sink.write(byteArrayOf(cmf.toByte(), flg.toByte()), 0, 2)
    }

    override fun consumed(bytes: ByteArray, offset: Int, length: Int) = adler.update(bytes, offset, length)

    override fun trailer() {
        val v = adler.value()
        sink.write(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()), 0, 4)
    }
}

/** Streaming gzip: one member with [header], DEFLATE chunks, then the CRC-32 and ISIZE trailer. */
internal class GzipEncoderSession(options: DeflateOptions, header: GzipHeader, private val sink: ByteSink) : DeflateEncoderSession(options, sink) {
    private val crc = Crc32()
    private var total = 0L

    init {
        require(options.dictionaryBytes == null) { "gzip takes no preset dictionary" }
        val bytes = io.github.yuroyami.archivekodec.wrapper.Gzip.headerBytes(header, options)
        sink.write(bytes, 0, bytes.size)
    }

    override fun consumed(bytes: ByteArray, offset: Int, length: Int) {
        crc.update(bytes, offset, length)
        total += length
    }

    override fun trailer() {
        val c = crc.value()
        val out = ByteArray(8)
        for (i in 0 until 4) out[i] = (c ushr (8 * i)).toByte()
        for (i in 0 until 4) out[4 + i] = (total ushr (8 * i)).toByte()
        sink.write(out, 0, 8)
    }
}
