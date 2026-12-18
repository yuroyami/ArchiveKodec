package io.github.yuroyami.archivekodec.codec.bzip2

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.EncodedChunk
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.codec.IndependentChunks

/**
 * Streaming bzip2: each full block of input becomes one complete bzip2 stream, and the streams
 * are concatenated, as pbzip2 writes them; `bzip2 -d` and every other decoder join them into
 * one output. Memory stays near one block. A stream costs about 14 bytes more than a block
 * inside a single stream would. The streams are independent, so the parallel module encodes
 * them at once through [IndependentChunks].
 */
internal class Bzip2EncoderSession(private val level: Int, private val sink: ByteSink) : EncoderSession, IndependentChunks {
    // The encoder's own block limit for this level, so each piece is exactly one block.
    private val block = ByteArray(level * 100_000 - 19)

    override val chunkSize: Int get() = block.size

    /** [finish] writes one empty stream for empty input. */
    override val encodesEmptyInput: Boolean get() = true

    override fun start(): ByteArray = ByteArray(0)

    override fun encodeChunk(data: ByteArray): EncodedChunk = EncodedChunk(Bzip2Encoder.compress(data, level), data.size)

    override fun end(chunks: List<EncodedChunk>): ByteArray = ByteArray(0)
    private var size = 0
    private var wroteAny = false
    private var finished = false

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        check(!finished) { "the session is finished" }
        require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
        var at = offset
        val end = offset + length
        while (at < end) {
            val n = minOf(end - at, block.size - size)
            bytes.copyInto(block, size, at, at + n)
            size += n
            at += n
            if (size == block.size) emit()
        }
    }

    /** Ends the pending block early; bzip2 blocks are independent. */
    override fun flush() {
        check(!finished) { "the session is finished" }
        if (size > 0) emit()
    }

    override fun fullFlush(): Unit = flush()

    override fun finish() {
        if (finished) return
        finished = true
        if (size > 0 || !wroteAny) emit()
    }

    private fun emit() {
        val out = encodeChunk(block.copyOf(size)).bytes
        sink.write(out, 0, out.size)
        size = 0
        wroteAny = true
    }
}
