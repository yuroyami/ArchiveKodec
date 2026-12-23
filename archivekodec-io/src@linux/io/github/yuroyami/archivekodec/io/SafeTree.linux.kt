package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.linux.SYS_mkdirat
import platform.linux.SYS_openat
import platform.linux.SYS_renameat
import platform.linux.SYS_symlinkat
import platform.linux.SYS_unlinkat
import platform.posix.fchmod
import platform.posix.fstat
import platform.posix.futimens
import platform.posix.stat
import platform.posix.syscall
import platform.posix.timespec

// The glibc headers Kotlin/Native builds Linux against declare no *at functions, so these go
// through syscall(2), which sets errno the same way.

@OptIn(ExperimentalForeignApi::class)
internal actual fun atOpen(folder: Int, name: String, flags: Int, mode: Int): Int = memScoped {
    syscall(SYS_openat.toLong(), folder, name.cstr.ptr, flags, mode).toInt()
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun atMkdir(folder: Int, name: String, mode: Int): Int = memScoped {
    syscall(SYS_mkdirat.toLong(), folder, name.cstr.ptr, mode).toInt()
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun atSymlink(target: String, folder: Int, name: String): Int = memScoped {
    syscall(SYS_symlinkat.toLong(), target.cstr.ptr, folder, name.cstr.ptr).toInt()
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun atUnlink(folder: Int, name: String): Int = memScoped {
    syscall(SYS_unlinkat.toLong(), folder, name.cstr.ptr, 0).toInt()
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun atRename(folder: Int, from: String, to: String): Int = memScoped {
    syscall(SYS_renameat.toLong(), folder, from.cstr.ptr, folder, to.cstr.ptr).toInt()
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun changeMode(fd: Int, mode: Int): Int = fchmod(fd, mode.toUInt())

@OptIn(ExperimentalForeignApi::class)
internal actual fun modeOf(fd: Int): Int = memScoped {
    val info = alloc<stat>()
    if (fstat(fd, info.ptr) == 0) info.st_mode.toInt() else -1
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun changeTime(fd: Int, seconds: Long, nanoseconds: Int): Int = memScoped {
    val times = allocArray<timespec>(2)
    for (i in 0..1) {
        times[i].tv_sec = seconds.convert()
        times[i].tv_nsec = nanoseconds.convert()
    }
    futimens(fd, times)
}
