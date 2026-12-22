@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/**
 * The library as JavaScript and TypeScript see it: the declarations in this package are the
 * exports of the npm module. Kotlin callers use [io.github.yuroyami.archivekodec.ArchiveKodec]
 * instead; this package exists because JavaScript cannot use Kotlin collections, `Long` or
 * default arguments on interfaces, which the Kotlin API is built from.
 *
 * Bytes are `Uint8Array`, which a Node `Buffer` is as well. Sizes are numbers. Failures throw an `Error` whose message says what was wrong and where. An archive
 * or codec failure also has a `kind`: `"format"`, `"unsupported"`, `"limit"`, `"size"`,
 * `"password"`, `"authentication"`, `"path"`, `"io"`, `"closed"` or `"other"`, the same
 * kinds as `ArchiveException.kind` in Kotlin, Java and Swift (docs/facades.md). A bad
 * argument, such as a negative `maxBytes` or a member name the archive lacks, has none.
 *
 * Every decoding call is bounded by
 * [io.github.yuroyami.archivekodec.security.ArchiveLimits.DEFAULT], with its output
 * cap replaced by `maxBytes` where a call takes one.
 */
package io.github.yuroyami.archivekodec.js

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import org.khronos.webgl.Uint8Array

/** The version of the library, such as `0.2.0`. */
public fun version(): String = ArchiveKodec.VERSION

/** The ids of the available codecs, for [compress] and [decompress]: `"gzip"`, `"zstd"` and so on. */
public fun codecs(): Array<String> = Codecs.implemented.map { it.name }.toTypedArray()

/**
 * The format [data] starts with, as an id such as `"zip"`, `"gzip"` or `"7z"`, or
 * `"unknown"`. Only the first bytes are looked at; 64 KiB is always enough.
 */
public fun sniff(data: Uint8Array): String = kinded { ArchiveKodec.sniff(data.bytes()).name }

/**
 * Compress [data] with the codec named [codec], one of [codecs], at its default level or at
 * [level]. Each codec has its own levels, such as -7 to 22 for zstd and 0 to 12 for gzip.
 *
 * @throws Error if [level] is not a level of the codec, or the codec has no levels.
 */
public fun compress(codec: String, data: Uint8Array, level: Int? = null): Uint8Array =
    kinded { encodeWith(codecNamed(codec), data, level) }

/** Decompress [data] with the codec named [codec], producing at most [maxBytes] bytes. */
public fun decompress(codec: String, data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array =
    kinded { decodeWith(codecNamed(codec), data, maxBytes) }

/**
 * Decompress [data], detecting gzip, zlib, bzip2, xz, zstd, LZ4 or framed Snappy. Raw
 * DEFLATE, raw Snappy, LZMA and Brotli cannot be reliably detected: use [decompress] with
 * their codec id.
 */
public fun decompressAny(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array =
    kinded { ArchiveKodec.decompress(data.bytes(), limits(maxBytes)).toUint8() }

/** Compress [data] as a gzip member. [level] is 0 (stored) to 12 (smallest), 6 by default. */
public fun gzip(data: Uint8Array, level: Int? = null): Uint8Array = compress("gzip", data, level)

/** Decompress every member of a gzip stream. */
public fun gunzip(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decompress("gzip", data, maxBytes)

/** Compress [data] as a raw DEFLATE stream, with no header or checksum. [level] is as in [gzip]. */
public fun deflate(data: Uint8Array, level: Int? = null): Uint8Array = compress("deflate", data, level)

/** Decompress a raw DEFLATE stream. */
public fun inflate(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decompress("deflate", data, maxBytes)

/** Compress [data] as a zlib stream (RFC 1950). [level] is as in [gzip]. */
public fun zlib(data: Uint8Array, level: Int? = null): Uint8Array = compress("zlib", data, level)

/** Decompress a zlib stream (RFC 1950). */
public fun unzlib(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decompress("zlib", data, maxBytes)

/** Compress [data] as an LZ4 frame, at the default level or at [level]. */
public fun lz4(data: Uint8Array, level: Int? = null): Uint8Array = compress("lz4", data, level)

/** Decompress an LZ4 frame. */
public fun unlz4(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Uint8Array = decompress("lz4", data, maxBytes)

/**
 * Open an archive held in [data]: ZIP, TAR (also gzip-wrapped), 7z, RAR, CAB, ISO 9660,
 * WIM, SquashFS, ar or cpio. The format is detected unless [format] names it, as an id from
 * [sniff]. [password] opens encrypted members: ZipCrypto, WinZip AES and 7z AES, also 7z
 * archives with encrypted headers. Each member read produces at most [maxBytes] bytes.
 *
 * Decryption runs on the calling thread. In a browser, open large encrypted archives in a
 * worker so the page stays responsive.
 *
 * The archive keeps [data]; do not change it until [Archive.close].
 */
public fun open(
    data: Uint8Array,
    format: String? = null,
    password: String? = null,
    maxBytes: Double = DEFAULT_MAX_BYTES,
): Archive = kinded {
    val options = ArchiveOpenOptions {
        limits = limits(maxBytes)
        if (format != null) this.format = ArchiveFormat(format)
        if (password != null) this.password = ArchivePasswordProvider.of(password.toCharArray())
    }
    Archive(ArchiveKodec.open(data.bytes(), options))
}

/**
 * Write a ZIP archive holding [members], each DEFLATE-compressed, in the order given. With a
 * [password], each file is encrypted with WinZip AES (AE-2) under a [keyBits]-bit key: 128,
 * 192 or 256. 7-Zip, WinZip and [open] read such archives. Directories are not encrypted.
 *
 * @throws Error if [password] is empty or [keyBits] is not 128, 192 or 256.
 */
public fun zip(members: Array<ZipMember>, password: String? = null, keyBits: Int = 256): Uint8Array = kinded {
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

private fun codecNamed(name: String): Codec =
    Codecs.byName(name) ?: throw ArchiveUnsupportedException("no codec named '$name'")
