@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package io.github.yuroyami.archivekodec.checksum

import kotlin.native.getIntAt

// No platform checksum is used here; the pure code runs.

internal actual fun platformCrc32(): Checksum? = null

internal actual fun platformAdler32(): Checksum? = null

internal actual fun platformCrc32c(): Checksum? = null

// Every Kotlin/Native target is little-endian.
internal actual fun checksumWord(data: ByteArray, index: Int): Int = data.getIntAt(index)
