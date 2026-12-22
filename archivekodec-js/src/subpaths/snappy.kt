@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/snappy`: framed Snappy streams, importing only `archivekodec-fast`. */
package io.github.yuroyami.archivekodec.js.subpath.snappy

import io.github.yuroyami.archivekodec.codec.fast.FastCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.encodeWith
import org.khronos.webgl.Uint8Array

/** Compress [data]. Snappy has no levels. */
public fun compress(data: Uint8Array): Uint8Array = encodeWith(FastCodecs.SNAPPY_FRAMED, data)

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decodeWith(FastCodecs.SNAPPY_FRAMED, data, maxBytes)
