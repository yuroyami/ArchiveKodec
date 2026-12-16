package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/** True when this header starts with [bytes], each given as an unsigned value. */
@InternalArchiveKodecApi public fun ByteArray.hasPrefix(vararg bytes: Int): Boolean =
    size >= bytes.size && bytes.indices.all { (this[it].toInt() and 0xFF) == bytes[it] }

/** Byte [i] of this header as an unsigned value, or -1 past its end. */
@InternalArchiveKodecApi public fun ByteArray.u8(i: Int): Int = if (i < size) this[i].toInt() and 0xFF else -1
