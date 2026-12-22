@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/lz4`: LZ4 frames, importing only `archivekodec-fast`. */
package io.github.yuroyami.archivekodec.js.subpath.lz4

import io.github.yuroyami.archivekodec.codec.fast.FastCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.encodeWith
import org.khronos.webgl.Uint8Array

/** Compress [data] at [level], 1 (the fastest) to 12 (the smallest), or at the default. */
public fun compress(data: Uint8Array, level: Int? = null): Uint8Array = encodeWith(FastCodecs.LZ4, data, level)

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decodeWith(FastCodecs.LZ4, data, maxBytes)
