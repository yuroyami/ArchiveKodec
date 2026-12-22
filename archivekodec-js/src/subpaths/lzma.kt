@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/lzma`: LZMA-alone (.lzma) streams, importing only `archivekodec-lzma`. */
package io.github.yuroyami.archivekodec.js.subpath.lzma

import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.encodeWith
import org.khronos.webgl.Uint8Array

/** Compress [data] at [level], 0 (the fastest) to 9 (the smallest), or at the default. */
public fun compress(data: Uint8Array, level: Int? = null): Uint8Array = encodeWith(LzmaCodecs.LZMA, data, level)

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decodeWith(LzmaCodecs.LZMA, data, maxBytes)
