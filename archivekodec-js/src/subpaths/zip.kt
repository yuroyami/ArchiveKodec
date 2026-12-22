@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/**
 * `archivekodec/zip`: ZIP archives, importing only `archivekodec-zip` and what it needs
 * (`archivekodec-flate` and the built-in ciphers). Members in STORE, DEFLATE and Deflate64 read;
 * other methods, such as zstd or LZMA, need the root module's `open`.
 */
package io.github.yuroyami.archivekodec.js.subpath.zip

import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.js.Archive
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.ZipMember
import io.github.yuroyami.archivekodec.js.kinded
import io.github.yuroyami.archivekodec.js.openOptions
import org.khronos.webgl.Uint8Array
import io.github.yuroyami.archivekodec.js.bytes
import io.github.yuroyami.archivekodec.js.toUint8

/**
 * Open the ZIP archive in [data]. [password] opens ZipCrypto and WinZip AES members; each
 * member read produces at most [maxBytes] bytes. The archive keeps [data]; do not change it
 * until `close`.
 */
public fun open(data: Uint8Array, password: String? = null, maxBytes: Double = DEFAULT_MAX_BYTES): Archive =
    kinded { Archive(ZipReader(ByteArrayRandomAccessSource(data.bytes()), openOptions(password, maxBytes))) }

/**
 * Write [members] as a ZIP archive, each DEFLATE-compressed, in the order given. With a
 * [password], each file is encrypted with WinZip AES under a [keyBits]-bit key: 128, 192 or 256.
 */
public fun write(members: Array<ZipMember>, password: String? = null, keyBits: Int = 256): Uint8Array = kinded {
    val files = members.map { EntrySpec.file(it.name, it.data.bytes()) }
    if (password == null) return@kinded ZipWriter.write(files).toUint8()
    val secret = password.toCharArray()
    val options = try {
        ZipWriteOptions { encryption = ZipEncryption(secret, keyBits) }
    } finally {
        secret.fill('\u0000')
    }
    ZipWriter.write(files, options).toUint8()
}
