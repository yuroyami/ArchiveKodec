@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/** `archivekodec/zstd`: Zstandard frames (RFC 8878), importing only `archivekodec-zstd`. */
package io.github.yuroyami.archivekodec.js.subpath.zstd

import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.decodeWith
import io.github.yuroyami.archivekodec.js.kinded

/** Compress [data]. */
public fun compress(data: ByteArray): ByteArray = kinded { ZstdCodecs.ZSTD.compress(data) }

/** Decompress [data], producing at most [maxBytes] bytes. */
public fun decompress(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decodeWith(ZstdCodecs.ZSTD, data, maxBytes)
