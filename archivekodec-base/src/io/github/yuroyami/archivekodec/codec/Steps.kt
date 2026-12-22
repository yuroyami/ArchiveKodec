package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * What a decode loop that can pause runs in: it calls `yield(Unit)` after each block it has
 * written. One loop then serves both directions, through [runSteps] and [SteppedSource].
 */
@ArchiveKodecSpi public typealias Steps = SequenceScope<Unit>

/** Run [steps] from start to end without pausing, for a decoder that writes to a sink. */
@ArchiveKodecSpi public fun <T> runSteps(steps: suspend Steps.() -> T): T {
    var result: T? = null
    for (step in iterator<Unit> { result = steps() }) Unit
    @Suppress("UNCHECKED_CAST")
    return result as T
}

/**
 * A source over [steps], a decode loop that reads [input] and writes to the sink it is given.
 * The loop runs one step at a time, when the reader has taken everything it wrote before, so
 * memory is the decoder's own and the output of one step.
 */
@ArchiveKodecSpi public class SteppedSource(input: ByteSource, steps: suspend Steps.(ByteSink) -> Unit) : PullSource(input) {
    private var held = ByteArray(0)
    private var from = 0
    private var to = 0
    private val loop = iterator<Unit> {
        steps { bytes, offset, length ->
            if (from == to) { from = 0; to = 0 }
            if (length > held.size - to) {
                val size = to - from
                val grown = if (size + length <= held.size) held else ByteArray(maxOf(size + length, minOf(held.size.toLong() * 2, MAX_GROWTH).toInt()))
                held.copyInto(grown, 0, from, to)
                held = grown
                from = 0
                to = size
            }
            bytes.copyInto(held, to, offset, offset + length)
            to += length
        }
    }

    override fun step(): Boolean {
        if (!loop.hasNext()) return false
        loop.next()
        return true
    }

    override fun take(into: ByteArray, offset: Int, length: Int): Int {
        val n = minOf(length, to - from)
        if (n > 0) held.copyInto(into, offset, from, from + n)
        from += n
        return n
    }

    private companion object {
        /** Past this the buffer grows only by what a step needs. */
        const val MAX_GROWTH = 16L shl 20
    }
}
