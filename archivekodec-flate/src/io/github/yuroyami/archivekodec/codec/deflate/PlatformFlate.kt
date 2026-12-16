package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/** What a platform inflate decoded, and the input bytes its stream took. */
@InternalArchiveKodecApi public class PlatformInflated(public val output: ByteArray, public val consumed: Int)

/**
 * Inflate the raw DEFLATE stream, or the zlib stream when [zlib] is true, that starts at [offset]
 * with the platform's zlib. Null where the platform has none, and on damage, a preset dictionary,
 * a stream cut short or output over [maxOutput]: the pure decoder then decides.
 */
@InternalArchiveKodecApi public expect fun platformInflate(input: ByteArray, offset: Int, length: Int, zlib: Boolean, sizeHint: Int, maxOutput: Long): PlatformInflated?

/** Raw DEFLATE of [data] by the platform's zlib at [level] with zlib's [strategy] number, or null where there is none. */
internal expect fun platformDeflate(data: ByteArray, level: Int, strategy: Int): ByteArray?
