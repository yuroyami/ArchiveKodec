package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.mkdirat

// mode_t is 16 bits here; the shared Android native source set cannot call mkdirat, whose mode differs in width.
@OptIn(ExperimentalForeignApi::class)
internal actual fun atMkdir(folder: Int, name: String, mode: Int): Int = mkdirat(folder, name, mode.toUShort())
