@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/bzip2`: bzip2 streams, importing only `archivekodec-bzip2`. */
package io.github.yuroyami.archivekodec.js.subpath.bzip2

import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.encodeWith
import org.khronos.webgl.Uint8Array

/** Compress [data] at [level], 1 to 9 (the smallest), or at the default. */
public fun compress(data: Uint8Array, level: Int? = null): Uint8Array = encodeWith(Bzip2Codecs.BZIP2, data, level)

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decodeWith(Bzip2Codecs.BZIP2, data, maxBytes)
