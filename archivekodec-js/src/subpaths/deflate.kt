@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/deflate`: raw DEFLATE streams (RFC 1951), importing only `archivekodec-flate`. */
package io.github.yuroyami.archivekodec.js.subpath.deflate

import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.encodeWith
import org.khronos.webgl.Uint8Array

/** Compress [data] at [level], 0 (stored) to 12 (the smallest), or at the default. */
public fun compress(data: Uint8Array, level: Int? = null): Uint8Array = encodeWith(FlateCodecs.DEFLATE, data, level)

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decodeWith(FlateCodecs.DEFLATE, data, maxBytes)
