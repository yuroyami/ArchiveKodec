@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/lz4`: LZ4 frames, importing only `archivekodec-fast`. */
package io.github.yuroyami.archivekodec.js.subpath.lz4

import io.github.yuroyami.archivekodec.codec.fast.FastCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.kinded

/** Compress [data]. */
public fun compress(data: ByteArray): ByteArray = kinded { FastCodecs.LZ4.compress(data) }

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decodeWith(FastCodecs.LZ4, data, maxBytes)
