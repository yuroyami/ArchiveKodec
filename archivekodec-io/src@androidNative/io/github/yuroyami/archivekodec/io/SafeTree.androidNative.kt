package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.openat
import platform.posix.symlinkat
import platform.posix.unlinkat

@OptIn(ExperimentalForeignApi::class)
internal actual fun atOpen(folder: Int, name: String, flags: Int, mode: Int): Int = openat(folder, name, flags, mode)

@OptIn(ExperimentalForeignApi::class)
internal actual fun atSymlink(target: String, folder: Int, name: String): Int = symlinkat(target, folder, name)

@OptIn(ExperimentalForeignApi::class)
internal actual fun atUnlink(folder: Int, name: String): Int = unlinkat(folder, name, 0)
