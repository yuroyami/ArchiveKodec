@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/bzip2`: bzip2 streams, importing only `archivekodec-bzip2`. */
package io.github.yuroyami.archivekodec.js.subpath.bzip2

import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.kinded

/** Compress [data]. */
public fun compress(data: ByteArray): ByteArray = kinded { Bzip2Codecs.BZIP2.compress(data) }

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decodeWith(Bzip2Codecs.BZIP2, data, maxBytes)
