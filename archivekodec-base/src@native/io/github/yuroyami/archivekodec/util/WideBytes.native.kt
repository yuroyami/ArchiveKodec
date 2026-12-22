@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package io.github.yuroyami.archivekodec.util

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import kotlin.native.getIntAt
import kotlin.native.getLongAt
import kotlin.native.setIntAt
import kotlin.native.setLongAt

// Every Kotlin/Native target is little-endian.

internal actual val wideSteps: Boolean get() = true
internal actual val callLength: Int get() = 0

@ArchiveKodecSpi public actual fun readI32Le(bytes: ByteArray, offset: Int): Int = bytes.getIntAt(offset)

@ArchiveKodecSpi public actual fun readI64Le(bytes: ByteArray, offset: Int): Long = bytes.getLongAt(offset)

@ArchiveKodecSpi public actual fun writeI32Le(bytes: ByteArray, offset: Int, value: Int): Unit = bytes.setIntAt(offset, value)

@ArchiveKodecSpi public actual fun writeI64Le(bytes: ByteArray, offset: Int, value: Long): Unit = bytes.setLongAt(offset, value)

@ArchiveKodecSpi public actual fun copy8(from: ByteArray, fromAt: Int, to: ByteArray, at: Int): Unit = to.setLongAt(at, from.getLongAt(fromAt))

@ArchiveKodecSpi public actual fun hash64(bytes: ByteArray, offset: Int, shift: Int, primeHigh: Int, primeLow: Int, bits: Int): Int =
    longHash64(bytes, offset, shift, primeHigh, primeLow, bits)
