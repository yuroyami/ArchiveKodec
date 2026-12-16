package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.codec.ByteSink

/** The most a reader in this module holds of an entry while it streams one to a sink. */
internal const val COPY_PIECE: Int = 1 shl 20

/** Write [length] zero bytes to [sink] from the zeroed [zeros], as a sparse member's holes read. */
internal fun ByteSink.writeZeros(length: Long, zeros: ByteArray) {
    var left = length
    while (left > 0) {
        val n = minOf(left, zeros.size.toLong()).toInt()
        write(zeros, 0, n)
        left -= n
    }
}
