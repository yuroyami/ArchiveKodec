@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/brotli`: Brotli streams (RFC 7932), importing only `archivekodec-brotli`. */
package io.github.yuroyami.archivekodec.js.subpath.brotli

import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.kinded

/** Compress [data]. */
public fun compress(data: ByteArray): ByteArray = kinded { BrotliCodecs.BROTLI.compress(data) }

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decodeWith(BrotliCodecs.BROTLI, data, maxBytes)
