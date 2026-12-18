@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/snappy`: framed Snappy streams, importing only `archivekodec-fast`. */
package io.github.yuroyami.archivekodec.js.subpath.snappy

import io.github.yuroyami.archivekodec.codec.fast.FastCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.kinded

/** Compress [data]. */
public fun compress(data: ByteArray): ByteArray = kinded { FastCodecs.SNAPPY_FRAMED.compress(data) }

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decodeWith(FastCodecs.SNAPPY_FRAMED, data, maxBytes)
