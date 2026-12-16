package io.github.yuroyami.archivekodec.crypto

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/** Password text as the ZIP schemes hash it: UTF-8, as 7-Zip and WinZip write it. */
@InternalArchiveKodecApi public fun CharArray.utf8(): ByteArray = concatToString().encodeToByteArray()

/** Compare without an early exit, so the time taken does not reveal where tags differ. */
@InternalArchiveKodecApi public fun constantTimeEquals(a: ByteArray, aOffset: Int, b: ByteArray, bOffset: Int, length: Int): Boolean {
    var difference = 0
    for (i in 0 until length) difference = difference or (a[aOffset + i].toInt() xor b[bOffset + i].toInt())
    return difference == 0
}
