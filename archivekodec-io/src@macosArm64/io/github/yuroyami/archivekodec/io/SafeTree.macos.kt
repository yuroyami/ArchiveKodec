package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import platform.posix.syscall

// Kotlin/Native's macOS bindings declare no openat(2) and no SYS_openat, although macOS has had
// both since 10.10, so this calls it through syscall(2) by its number in XNU's syscalls.master.
private const val SYS_OPENAT = 463

@OptIn(ExperimentalForeignApi::class)
internal actual fun atOpen(folder: Int, name: String, flags: Int, mode: Int): Int = memScoped {
    syscall(SYS_OPENAT, folder, name.cstr.ptr, flags, mode)
}
