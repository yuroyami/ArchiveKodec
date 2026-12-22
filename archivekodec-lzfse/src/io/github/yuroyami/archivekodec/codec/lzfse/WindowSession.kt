package io.github.yuroyami.archivekodec.codec.lzfse

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.EncoderSession

/** An encoder that works through a window of the input, which [WindowSession] fills and moves. */
internal interface WindowEncoder {
    /** The first index of the window that later input can still refer to. */
    val keepFrom: Int

    /** Encode the positions before [until] of a window that holds [end] bytes. */
    fun encode(end: Int, until: Int)

    /** The window has dropped its first [by] bytes. */
    fun slide(by: Int)

    /** Encode the rest of a window that holds [end] bytes, and end the stream. */
    fun finish(end: Int)
}

/**
 * A streaming encoder over a window of [capacity] bytes. Input that fits the window goes to
 * [compress] whole. Longer input is encoded once [lookahead] bytes past a position are known, so
 * the output is that of [compress], but for matches longer than [lookahead].
 */
internal class WindowSession(
    private val sink: ByteSink,
    private val capacity: Int,
    private val lookahead: Int,
    private val compress: (ByteArray) -> ByteArray,
    private val open: (window: ByteArray, out: LzfseOut) -> WindowEncoder,
) : EncoderSession {
    private var window = ByteArray(minOf(capacity, 1 shl 12))
    private var size = 0
    private val out = LzfseOut(1 shl 12)
    private var encoder: WindowEncoder? = null
    private var finished = false

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        check(!finished) { "the session is finished" }
        require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
        var at = offset
        val end = offset + length
        while (at < end) {
            if (size == window.size) {
                if (size < capacity) window = window.copyOf(minOf(capacity, maxOf(size * 2, minOf(capacity, size + end - at)))) else advance()
            }
            val n = minOf(end - at, window.size - size)
            bytes.copyInto(window, size, at, at + n)
            size += n
            at += n
        }
    }

    private fun advance() {
        val encoder = encoder ?: open(window, out).also { encoder = it }
        encoder.encode(size, size - lookahead)
        drain()
        val by = encoder.keepFrom
        window.copyInto(window, 0, by, size)
        size -= by
        encoder.slide(by)
    }

    private fun drain() {
        out.drainTo(sink)
    }

    /** The blocks end where the encoder ends them, so nothing is written early. */
    override fun flush() {
        check(!finished) { "the session is finished" }
    }

    override fun finish() {
        if (finished) return
        finished = true
        val encoder = encoder
        if (encoder == null) {
            val whole = compress(window.copyOf(size))
            sink.write(whole, 0, whole.size)
        } else {
            encoder.finish(size)
            drain()
        }
        window = ByteArray(0)
        this.encoder = null
    }

    override fun close() {
        finished = true
        window = ByteArray(0)
        encoder = null
    }
}
