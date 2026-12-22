package io.github.yuroyami.archivekodec.util

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

// JavaScript has no way to read several bytes of an Int8Array at once without a second view of it.

internal actual val wideSteps: Boolean get() = false
internal actual val callLength: Int get() = 65

@ArchiveKodecSpi public actual fun readI32Le(bytes: ByteArray, offset: Int): Int = plainReadI32(bytes, offset)

@ArchiveKodecSpi public actual fun readI64Le(bytes: ByteArray, offset: Int): Long = plainReadI64(bytes, offset)

@ArchiveKodecSpi public actual fun writeI32Le(bytes: ByteArray, offset: Int, value: Int): Unit = plainWriteI32(bytes, offset, value)

@ArchiveKodecSpi public actual fun writeI64Le(bytes: ByteArray, offset: Int, value: Long): Unit = plainWriteI64(bytes, offset, value)

@ArchiveKodecSpi public actual fun copy8(from: ByteArray, fromAt: Int, to: ByteArray, at: Int): Unit = plainCopy8(from, fromAt, to, at)

@ArchiveKodecSpi public actual fun hash64(bytes: ByteArray, offset: Int, shift: Int, primeHigh: Int, primeLow: Int, bits: Int): Int =
    intHash64(bytes, offset, shift, primeHigh, primeLow, bits)
