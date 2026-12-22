package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** Where each piece of a file stored in pieces starts, given the pieces' lengths in order. */
@ArchiveKodecSpi public class ExtentIndex(lengths: LongArray) {
    private val starts = LongArray(lengths.size)

    /** The length of all pieces together. */
    public val total: Long

    init {
        var at = 0L
        for (i in lengths.indices) {
            starts[i] = at
            at += lengths[i]
        }
        total = at
    }

    /** The position of piece [index]'s first byte. */
    public fun start(index: Int): Long = starts[index]

    /** The piece that holds [position], or -1 when none does. */
    public fun find(position: Long): Int {
        if (position < 0 || position >= total) return -1
        var low = 0
        var high = starts.size - 1
        // The last piece that starts at or before the position: an empty piece before it is passed.
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (starts[middle] <= position) low = middle else high = middle - 1
        }
        return low
    }
}
