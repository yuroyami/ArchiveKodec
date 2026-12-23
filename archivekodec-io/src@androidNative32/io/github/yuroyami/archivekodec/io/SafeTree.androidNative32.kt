package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.fchmod
import platform.posix.fstat
import platform.posix.mkdirat
import platform.posix.stat

// mode_t is 16 bits here; the shared Android native source set cannot call mkdirat, whose mode differs in width.
@OptIn(ExperimentalForeignApi::class)
internal actual fun atMkdir(folder: Int, name: String, mode: Int): Int = mkdirat(folder, name, mode.toUShort())

@OptIn(ExperimentalForeignApi::class)
internal actual fun changeMode(fd: Int, mode: Int): Int = fchmod(fd, mode.toUShort())

@OptIn(ExperimentalForeignApi::class)
internal actual fun modeOf(fd: Int): Int = memScoped {
    val info = alloc<stat>()
    if (fstat(fd, info.ptr) == 0) info.st_mode.toInt() else -1
}
