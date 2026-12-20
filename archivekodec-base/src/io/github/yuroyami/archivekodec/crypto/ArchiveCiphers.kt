package io.github.yuroyami.archivekodec.crypto

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** Password text as the ZIP schemes hash it: UTF-8, as 7-Zip and WinZip write it. */
@ArchiveKodecSpi public fun CharArray.utf8(): ByteArray {
    // Encoded straight from the array: a String copy of a password could not be wiped. An
    // unpaired surrogate becomes U+FFFD, as String.encodeToByteArray writes it.
    var length = 0
    var i = 0
    while (i < size) {
        val c = this[i].code
        length += when {
            c < 0x80 -> 1
            c < 0x800 -> 2
            c in 0xD800..0xDBFF && i + 1 < size && this[i + 1].code in 0xDC00..0xDFFF -> { i++; 4 }
            else -> 3
        }
        i++
    }
    val out = ByteArray(length)
    var o = 0
    i = 0
    while (i < size) {
        var c = this[i].code
        if (c in 0xD800..0xDBFF && i + 1 < size && this[i + 1].code in 0xDC00..0xDFFF) {
            c = 0x10000 + ((c - 0xD800) shl 10) + (this[i + 1].code - 0xDC00)
            i++
        } else if (c in 0xD800..0xDFFF) {
            c = 0xFFFD
        }
        when {
            c < 0x80 -> out[o++] = c.toByte()
            c < 0x800 -> { out[o++] = (0xC0 or (c ushr 6)).toByte(); out[o++] = (0x80 or (c and 0x3F)).toByte() }
            c < 0x10000 -> {
                out[o++] = (0xE0 or (c ushr 12)).toByte(); out[o++] = (0x80 or ((c ushr 6) and 0x3F)).toByte()
                out[o++] = (0x80 or (c and 0x3F)).toByte()
            }
            else -> {
                out[o++] = (0xF0 or (c ushr 18)).toByte(); out[o++] = (0x80 or ((c ushr 12) and 0x3F)).toByte()
                out[o++] = (0x80 or ((c ushr 6) and 0x3F)).toByte(); out[o++] = (0x80 or (c and 0x3F)).toByte()
            }
        }
        i++
    }
    return out
}

/** Compare without an early exit, so the time taken does not reveal where tags differ. */
@ArchiveKodecSpi public fun constantTimeEquals(a: ByteArray, aOffset: Int, b: ByteArray, bOffset: Int, length: Int): Boolean {
    var difference = 0
    for (i in 0 until length) difference = difference or (a[aOffset + i].toInt() xor b[bOffset + i].toInt())
    return difference == 0
}
