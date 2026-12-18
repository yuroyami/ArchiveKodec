package io.github.yuroyami.archivekodec.checksum

import io.github.yuroyami.archivekodec.util.readI32Le

// No platform checksum is used here; the pure code runs.

internal actual fun platformCrc32(): Checksum? = null

internal actual fun platformAdler32(): Checksum? = null

internal actual fun platformCrc32c(): Checksum? = null

internal actual fun checksumWord(data: ByteArray, index: Int): Int = readI32Le(data, index)
