@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/zstd`: Zstandard frames (RFC 8878), importing only `archivekodec-zstd`. */
package io.github.yuroyami.archivekodec.js.subpath.zstd

import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.encodeWith
import org.khronos.webgl.Uint8Array

/** Compress [data] at [level], -7 (the fastest) to 22 (the smallest), or at the default. */
public fun compress(data: Uint8Array, level: Int? = null): Uint8Array = encodeWith(ZstdCodecs.ZSTD, data, level)

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decodeWith(ZstdCodecs.ZSTD, data, maxBytes)
