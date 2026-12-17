package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException

internal actual fun openPlatformFile(path: String): PlatformFile =
    throw ArchiveUnsupportedException("FileRandomAccessSource is not available on WASI; read the file into a ByteArray instead")

internal actual fun openWritableFile(path: String, truncate: Boolean): WritableFile =
    throw ArchiveUnsupportedException("FileRandomAccessSink is not available on WASI; write to a ByteArrayRandomAccessSink instead")
