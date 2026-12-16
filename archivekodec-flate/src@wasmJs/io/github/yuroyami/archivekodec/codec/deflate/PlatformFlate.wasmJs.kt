package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

// No platform zlib is used here; the pure decoder and encoder run.

@InternalArchiveKodecApi public actual fun platformInflate(
    input: ByteArray, offset: Int, length: Int, zlib: Boolean, sizeHint: Int, maxOutput: Long,
): PlatformInflated? = null

internal actual fun platformDeflate(data: ByteArray, level: Int, strategy: Int): ByteArray? = null
