package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.fchmod
import platform.posix.fstat
import platform.posix.futimens
import platform.posix.mkdirat
import platform.posix.renameat
import platform.posix.stat
import platform.posix.symlinkat
import platform.posix.timespec
import platform.posix.unlinkat

@OptIn(ExperimentalForeignApi::class)
internal actual fun atMkdir(folder: Int, name: String, mode: Int): Int = mkdirat(folder, name, mode.convert())

@OptIn(ExperimentalForeignApi::class)
internal actual fun atSymlink(target: String, folder: Int, name: String): Int = symlinkat(target, folder, name)

@OptIn(ExperimentalForeignApi::class)
internal actual fun atUnlink(folder: Int, name: String): Int = unlinkat(folder, name, 0)

@OptIn(ExperimentalForeignApi::class)
internal actual fun atRename(folder: Int, from: String, to: String): Int = renameat(folder, from, folder, to)

@OptIn(ExperimentalForeignApi::class)
internal actual fun changeMode(fd: Int, mode: Int): Int = fchmod(fd, mode.convert())

@OptIn(ExperimentalForeignApi::class)
internal actual fun modeOf(fd: Int): Int = memScoped {
    val info = alloc<stat>()
    if (fstat(fd, info.ptr) == 0) info.st_mode.toInt() else -1
}

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
internal actual fun changeTime(fd: Int, seconds: Long, nanoseconds: Int): Int = memScoped {
    val times = allocArray<timespec>(2)
    for (i in 0..1) {
        times[i].tv_sec = seconds.convert()
        times[i].tv_nsec = nanoseconds.convert()
    }
    futimens(fd, times)
}
