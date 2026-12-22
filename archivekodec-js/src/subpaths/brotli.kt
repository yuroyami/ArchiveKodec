@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/brotli`: Brotli streams (RFC 7932), importing only `archivekodec-brotli`. */
package io.github.yuroyami.archivekodec.js.subpath.brotli

import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.encodeWith
import org.khronos.webgl.Uint8Array

/** Compress [data] at [level], 0 or 1 (0 is the fastest), or at the default. */
public fun compress(data: Uint8Array, level: Int? = null): Uint8Array = encodeWith(BrotliCodecs.BROTLI, data, level)

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decodeWith(BrotliCodecs.BROTLI, data, maxBytes)
