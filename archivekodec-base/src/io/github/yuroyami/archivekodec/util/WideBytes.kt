package io.github.yuroyami.archivekodec.util

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

// Several bytes in one step. The JVM and native have an instruction for it; elsewhere the plain
// functions below put the bytes together. Callers validate the ranges.

/** Whether the functions for several bytes take one step here. Where they do not, a loop that stops at the last byte needed is faster. */
internal expect val wideSteps: Boolean

/** Without [wideSteps], the length from which a call that copies a range is faster than a loop. */
internal expect val callLength: Int

/** The four bytes at [offset] as a little-endian number. */
@ArchiveKodecSpi public expect fun readI32Le(bytes: ByteArray, offset: Int): Int

/** The eight bytes at [offset] as a little-endian number; unsigned consumers can convert it to ULong. */
@ArchiveKodecSpi public expect fun readI64Le(bytes: ByteArray, offset: Int): Long

/** Write [value] to the four bytes at [offset], lowest byte first. */
@ArchiveKodecSpi public expect fun writeI32Le(bytes: ByteArray, offset: Int, value: Int)

/** Write [value] to the eight bytes at [offset], lowest byte first. */
@ArchiveKodecSpi public expect fun writeI64Le(bytes: ByteArray, offset: Int, value: Long)

/** Copy eight bytes, which must not overlap the place they go to. */
@ArchiveKodecSpi public expect fun copy8(from: ByteArray, fromAt: Int, to: ByteArray, at: Int)

/**
 * A multiplicative hash of the eight bytes at [offset], in [bits] bits, at most 32: the top of the
 * 64-bit product of the little-endian number, shifted left by [shift], and the prime whose halves
 * are [primeHigh] and [primeLow]. JavaScript computes it from 32-bit halves.
 */
@ArchiveKodecSpi public expect fun hash64(bytes: ByteArray, offset: Int, shift: Int, primeHigh: Int, primeLow: Int, bits: Int): Int

/** [hash64] with one 64-bit multiplication. */
internal fun longHash64(bytes: ByteArray, offset: Int, shift: Int, primeHigh: Int, primeLow: Int, bits: Int): Int =
    ((readI64Le(bytes, offset) shl shift) * ((primeHigh.toLong() shl 32) or (primeLow.toLong() and 0xffffffffL)) ushr (64 - bits)).toInt()

/** [hash64] with 32-bit multiplications; [shift] is below 32. */
internal fun intHash64(bytes: ByteArray, offset: Int, shift: Int, primeHigh: Int, primeLow: Int, bits: Int): Int {
    val first = readI32Le(bytes, offset)
    val second = readI32Le(bytes, offset + 4)
    val low = first shl shift
    val high = if (shift == 0) second else (second shl shift) or (first ushr (32 - shift))
    // The upper half of low * primeLow, from products of 16-bit halves.
    val a0 = low and 0xffff
    val a1 = low ushr 16
    val b0 = primeLow and 0xffff
    val b1 = primeLow ushr 16
    val p1 = a1 * b0
    val p2 = a0 * b1
    val middle = ((a0 * b0) ushr 16) + (p1 and 0xffff) + (p2 and 0xffff)
    val carried = a1 * b1 + (p1 ushr 16) + (p2 ushr 16) + (middle ushr 16)
    return (carried + low * primeHigh + high * primeLow) ushr (32 - bits)
}

/**
 * Copy [length] bytes from [distance] before [to] to [to], overlapping forward as LZ77 requires,
 * and return the end of the copy. A copy of fewer than 16 bytes may write the 16
 * bytes from [to] on, when [bytes] has room for them.
 */
@ArchiveKodecSpi public fun copyMatch(bytes: ByteArray, to: Int, distance: Int, length: Int): Int {
    val end = to + length
    var from = to - distance
    var at = to
    when {
        !wideSteps && length < callLength -> while (at < end) bytes[at++] = bytes[from++]
        // Most matches are short. Two steps cost less than a loop that runs once or twice, or a call.
        wideSteps && distance >= 8 && length <= 16 && to <= bytes.size - 16 -> {
            copy8(bytes, from, bytes, to)
            copy8(bytes, from + 8, bytes, to + 8)
        }
        distance >= length -> bytes.copyInto(bytes, to, from, from + length)
        distance == 1 -> bytes.fill(bytes[from], to, end)
        length < 32 -> while (at < end) bytes[at++] = bytes[from++]
        else -> {
            // Seed one period, then double the bytes already written: every copy is disjoint.
            bytes.copyInto(bytes, to, from, to)
            var copied = distance
            while (copied < length) {
                val count = minOf(copied, length - copied)
                bytes.copyInto(bytes, to + copied, to, to + count)
                copied += count
            }
        }
    }
    return end
}

internal fun plainReadI32(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8) or
        ((bytes[offset + 2].toInt() and 0xff) shl 16) or ((bytes[offset + 3].toInt() and 0xff) shl 24)

internal fun plainReadI64(bytes: ByteArray, offset: Int): Long =
    (plainReadI32(bytes, offset).toLong() and 0xffffffffL) or (plainReadI32(bytes, offset + 4).toLong() shl 32)

internal fun plainWriteI32(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = value.toByte()
    bytes[offset + 1] = (value ushr 8).toByte()
    bytes[offset + 2] = (value ushr 16).toByte()
    bytes[offset + 3] = (value ushr 24).toByte()
}

internal fun plainWriteI64(bytes: ByteArray, offset: Int, value: Long) {
    plainWriteI32(bytes, offset, value.toInt())
    plainWriteI32(bytes, offset + 4, (value ushr 32).toInt())
}

internal fun plainCopy8(from: ByteArray, fromAt: Int, to: ByteArray, at: Int) {
    to[at] = from[fromAt]
    to[at + 1] = from[fromAt + 1]
    to[at + 2] = from[fromAt + 2]
    to[at + 3] = from[fromAt + 3]
    to[at + 4] = from[fromAt + 4]
    to[at + 5] = from[fromAt + 5]
    to[at + 6] = from[fromAt + 6]
    to[at + 7] = from[fromAt + 7]
}

/** Copy [length] bytes, 1 to 16, for which both arrays have 16 bytes of room. All 16 may be written. */
internal fun copyShort(from: ByteArray, fromAt: Int, to: ByteArray, at: Int, length: Int) {
    if (wideSteps) {
        copy8(from, fromAt, to, at)
        copy8(from, fromAt + 8, to, at + 8)
    } else {
        for (i in 0 until length) to[at + i] = from[fromAt + i]
    }
}

/** How many bytes from [a] on equal those from [b] on, at most [limit]; both runs must end inside [bytes]. */
@ArchiveKodecSpi public fun commonLength(bytes: ByteArray, a: Int, b: Int, limit: Int): Int {
    var n = 0
    if (!wideSteps) {
        // Most candidates differ early, and a word costs four reads here.
        val early = minOf(limit, 8)
        while (n < early) {
            if (bytes[a + n] != bytes[b + n]) return n
            n++
        }
    }
    while (n + 4 <= limit) {
        // Little-endian words put the first byte that differs in the low bits.
        val different = readI32Le(bytes, a + n) xor readI32Le(bytes, b + n)
        if (different != 0) return n + (different.countTrailingZeroBits() ushr 3)
        n += 4
    }
    while (n < limit && bytes[a + n] == bytes[b + n]) n++
    return n
}
