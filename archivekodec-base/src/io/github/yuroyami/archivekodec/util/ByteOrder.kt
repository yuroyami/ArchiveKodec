package io.github.yuroyami.archivekodec.util

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

// Callers validate input ranges so each format retains its own error and offset.
@ArchiveKodecSpi public fun readU16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

@ArchiveKodecSpi public fun readU16Be(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

@ArchiveKodecSpi public fun readU32Le(bytes: ByteArray, offset: Int): Long =
    readI32Le(bytes, offset).toLong() and 0xffffffffL

@ArchiveKodecSpi public fun readU32Be(bytes: ByteArray, offset: Int): Long =
    (((bytes[offset].toInt() and 0xff) shl 24) or ((bytes[offset + 1].toInt() and 0xff) shl 16) or
        ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)).toLong() and 0xffffffffL

/** Snappy uses unsigned little-endian fields of one through four bytes. */
@ArchiveKodecSpi public fun readUIntLe(bytes: ByteArray, offset: Int, byteCount: Int): Long = when (byteCount) {
    1 -> (bytes[offset].toInt() and 0xff).toLong()
    2 -> readU16Le(bytes, offset).toLong()
    3 -> readU16Le(bytes, offset).toLong() or ((bytes[offset + 2].toLong() and 0xff) shl 16)
    4 -> readU32Le(bytes, offset)
    else -> throw IllegalArgumentException("unsigned field width must be 1..4")
}

@ArchiveKodecSpi public fun ByteArrayBuilder.le16(value: Int): Unit = append16(value)

@ArchiveKodecSpi public fun ByteArrayBuilder.le32(value: Long): Unit = append32(value.toInt())

@ArchiveKodecSpi public fun ByteArrayBuilder.le64(value: Long): Unit = leBytes(value, 8)

@ArchiveKodecSpi public fun ByteArrayBuilder.leBytes(value: Long, byteCount: Int) {
    require(byteCount in 1..8)
    repeat(byteCount) { append((value ushr (8 * it)).toByte()) }
}

@ArchiveKodecSpi public fun ByteArrayBuilder.be32(value: Long) {
    append((value ushr 24).toByte())
    append((value ushr 16).toByte())
    append((value ushr 8).toByte())
    append(value.toByte())
}
