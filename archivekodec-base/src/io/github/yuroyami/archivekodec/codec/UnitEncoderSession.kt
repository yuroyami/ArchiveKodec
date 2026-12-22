package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** One frame, block or member that is encoded as its input arrives. */
@ArchiveKodecSpi public interface EncoderUnit {
    public fun write(bytes: ByteArray, offset: Int, length: Int)

    /** Write what makes all input so far decodable; the unit goes on. */
    public fun flush()

    /** End the unit. */
    public fun finish()
}

/**
 * A session that writes one unit (a frame, block or member) for all its input, so matches reach
 * back over the codec's whole window. The first [hold] bytes are held: input that ends within them
 * is encoded by [whole], which knows its size, and longer input goes to the unit [begin] opens.
 */
@ArchiveKodecSpi public abstract class UnitEncoderSession(
    private val hold: Int,
    /** Whether empty input still gets a unit. */
    private val unitForEmpty: Boolean,
) : EncoderSession {
    // Grows by doubling up to [hold], so it costs nothing until input fills it.
    private var held = ByteArray(minOf(hold, 1 shl 16))
    private var size = 0
    private var unit: EncoderUnit? = null
    private var units = 0
    private var finished = false

    /** Write one unit of exactly [data]. */
    protected abstract fun whole(data: ByteArray)

    /** Open a unit for input of unknown length, or null when every unit is [hold] bytes, the last one less. */
    protected abstract fun begin(): EncoderUnit?

    /** Write what follows the last unit. */
    protected open fun end() {}

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        check(!finished) { "the session is finished" }
        require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
        var at = offset
        val end = offset + length
        while (at < end) {
            val current = unit
            if (current != null) {
                current.write(bytes, at, end - at)
                return
            }
            if (size == hold) {
                if (!openUnit()) endUnit()
                continue
            }
            if (size == held.size) held = held.copyOf(minOf(hold.toLong(), held.size * 2L).toInt())
            val n = minOf(end - at, held.size - size)
            bytes.copyInto(held, size, at, at + n)
            size += n
            at += n
        }
    }

    /** Move the held input to a new unit; false when there are no such units. */
    private fun openUnit(): Boolean {
        val opened = begin() ?: return false
        unit = opened
        units++
        opened.write(held, 0, size)
        size = 0
        held = ByteArray(0)
        return true
    }

    override fun flush() {
        check(!finished) { "the session is finished" }
        if (unit == null && size > 0 && !openUnit()) return endUnit()
        unit?.flush()
    }

    /** End the unit; what is written later goes to a new one. */
    override fun fullFlush() {
        check(!finished) { "the session is finished" }
        endUnit()
    }

    private fun endUnit() {
        val current = unit
        if (current != null) {
            current.finish()
            unit = null
            held = ByteArray(minOf(hold, 1 shl 16))
        } else if (size > 0) {
            whole(held.copyOf(size))
            size = 0
            units++
        }
    }

    override fun finish() {
        if (finished) return
        finished = true
        endUnit()
        if (units == 0 && unitForEmpty) whole(ByteArray(0))
        end()
    }
}
