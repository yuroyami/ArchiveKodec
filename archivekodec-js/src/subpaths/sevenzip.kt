@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/**
 * `archivekodec/7z`: 7z archives, importing only `archivekodec-sevenzip` and what it needs
 * (`archivekodec-lzma` and the built-in ciphers). Folders in LZMA, LZMA2, the branch filters and
 * Delta read; other coders, such as zstd or PPMd, need the root module's `open`.
 */
package io.github.yuroyami.archivekodec.js.subpath.sevenzip

import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.js.Archive
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.ZipMember
import io.github.yuroyami.archivekodec.js.kinded
import io.github.yuroyami.archivekodec.js.openOptions
import org.khronos.webgl.Uint8Array
import io.github.yuroyami.archivekodec.js.bytes
import io.github.yuroyami.archivekodec.js.toUint8

/**
 * Open the 7z archive in [data]. [password] opens AES-encrypted folders and headers; each
 * member read produces at most [maxBytes] bytes.
 */
public fun open(data: Uint8Array, password: String? = null, maxBytes: Double = DEFAULT_MAX_BYTES): Archive =
    kinded { Archive(SevenZipReader(ByteArrayRandomAccessSource(data.bytes()), openOptions(password, maxBytes))) }

/** Write [members] as a solid LZMA2 7z archive, in the order given. */
public fun write(members: Array<ZipMember>): Uint8Array =
    kinded { SevenZipWriter.write(members.map { EntrySpec.file(it.name, it.data.bytes()) }).toUint8() }
