package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.openat

@OptIn(ExperimentalForeignApi::class)
internal actual fun atOpen(folder: Int, name: String, flags: Int, mode: Int): Int = openat(folder, name, flags, mode)
