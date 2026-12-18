@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/deflate`: raw DEFLATE streams (RFC 1951), importing only `archivekodec-flate`. */
package io.github.yuroyami.archivekodec.js.subpath.deflate

import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.kinded

/** Compress [data] at [level], 0 (stored) to 9 (smallest). */
public fun compress(data: ByteArray, level: Int = 6): ByteArray =
    kinded { FlateCodecs.DEFLATE.compress(data, DeflateOptions { this.level = level }) }

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decodeWith(FlateCodecs.DEFLATE, data, maxBytes)
