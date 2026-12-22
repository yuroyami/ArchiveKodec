package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * A [ByteSource] over a decoder that works in steps: [step] decodes a little more, and [take]
 * hands out what it produced. After a failure every read throws the same exception, and after
 * the end every read gives -1. Closing it closes [input].
 */
@ArchiveKodecSpi public abstract class PullSource(private val input: ByteSource) : ByteSource {
    private var ended = false
    private var failure: Throwable? = null

    /**
     * Decode more output, called only when [take] has none left. Return false once the stream
     * has ended and passed its checks; a step may also produce nothing and return true.
     */
    protected abstract fun step(): Boolean

    /** Copy up to [length] decoded bytes that were not taken yet; 0 when there are none. */
    protected abstract fun take(into: ByteArray, offset: Int, length: Int): Int

    final override fun read(into: ByteArray, offset: Int, length: Int): Int {
        failure?.let { throw it }
        if (length == 0) return if (ended) -1 else 0
        try {
            while (true) {
                if (!ended) {
                    val n = take(into, offset, length)
                    if (n > 0) return n
                }
                if (ended) return -1
                if (!step()) {
                    val rest = take(into, offset, length)
                    if (rest > 0) return rest
                    ended = true
                }
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        }
    }

    final override fun close() {
        ended = true
        input.close()
    }
}
