package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * CAB's MSZIP method: one DEFLATE stream per data block, after a `CK` signature, with the
 * history carried from block to block. The CAB reader checks the signatures, block sizes and
 * offsets; this holds the shared history and the output.
 */
internal class Mszip(limits: ArchiveLimits, packed: Int, sizeHint: Long) {
    private val output = Inflate.Output(limits, packed, sizeHint = sizeHint)

    /** The bytes decoded so far. */
    val size: Int get() = output.size

    /**
     * Inflate the stream in `block[from, block.size)` and return where it ended.
     * @throws InflateException with an offset relative to [block].
     */
    fun block(block: ByteArray, from: Int): Int = Inflate.inflateInto(block, from, block.size, output, keepHistory = true)

    /** The output, which this decoder no longer holds. */
    fun take(): ByteArray = output.takeByteArray()
}
