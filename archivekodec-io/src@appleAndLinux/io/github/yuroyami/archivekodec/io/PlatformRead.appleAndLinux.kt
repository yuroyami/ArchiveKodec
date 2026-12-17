package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.convert
import platform.posix.ftruncate
import platform.posix.pread
import platform.posix.pwrite

// off_t is 64-bit on every target of this group. UnsafeNumber: size_t is 32-bit on watchosArm64 only (arm64_32).
@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
internal actual fun preadAt(fd: Int, buffer: CPointer<ByteVar>, length: Int, offset: Long): Long =
    pread(fd, buffer, length.convert(), offset.convert()).convert()

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
internal actual fun pwriteAt(fd: Int, buffer: CPointer<ByteVar>, length: Int, offset: Long): Long =
    pwrite(fd, buffer, length.convert(), offset.convert()).convert()

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
internal actual fun truncateAt(fd: Int, size: Long): Int = ftruncate(fd, size.convert())
