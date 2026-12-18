package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import platform.linux.SYS_mkdirat
import platform.linux.SYS_openat
import platform.linux.SYS_symlinkat
import platform.linux.SYS_unlinkat
import platform.posix.syscall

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
