package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException

internal actual fun openSafeTree(directory: String): SafeTree =
    throw ArchiveUnsupportedException("extractTo needs a file system, which Kotlin/Wasm does not reach; extract into sinks with extract instead")
