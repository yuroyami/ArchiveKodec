@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/xz`: xz streams, importing only `archivekodec-lzma`. */
package io.github.yuroyami.archivekodec.js.subpath.xz

import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.kinded

/** Compress [data]. */
public fun compress(data: ByteArray): ByteArray = kinded { LzmaCodecs.XZ.compress(data) }

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decodeWith(LzmaCodecs.XZ, data, maxBytes)
