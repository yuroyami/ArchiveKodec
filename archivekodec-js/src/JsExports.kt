@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/**
 * The library as JavaScript and TypeScript see it: the declarations in this package are the
 * exports of the npm module. Kotlin callers use [io.github.yuroyami.archivekodec.ArchiveKodec]
 * instead; this package exists because JavaScript cannot use Kotlin collections, `Long` or
 * default arguments on interfaces, which the Kotlin API is built from.
 *
 * Bytes are `Int8Array`, Kotlin's `ByteArray`. Wrap a `Uint8Array` without copying as
 * `new Int8Array(u8.buffer, u8.byteOffset, u8.length)`, and back the same way. Sizes are
 * numbers. Failures throw an `Error` whose message says what was wrong and where. An archive
 * or codec failure also has a `kind`: `"format"`, `"unsupported"`, `"limit"`, `"size"`,
 * `"password"`, `"authentication"`, `"path"`, `"io"`, `"closed"` or `"other"`, the same
 * kinds as `ArchiveException.kind` in Kotlin, Java and Swift (docs/facades.md). A bad
 * argument, such as a negative `maxBytes` or a member name the archive lacks, has none.
 *
 * Every decoding call is bounded by
 * [io.github.yuroyami.archivekodec.security.ArchiveLimits.DEFAULT], with its 2 GiB output
 * cap replaced by `maxBytes` where a call takes one.
 */
package io.github.yuroyami.archivekodec.js

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider

/** The version of the library, such as `0.2.0`. */
public fun version(): String = ArchiveKodec.VERSION

/** The ids of the available codecs, for [compress] and [decompress]: `"gzip"`, `"zstd"` and so on. */
public fun codecs(): Array<String> = ArchiveKodec.codecs.map { it.name }.toTypedArray()

/**
 * The format [data] starts with, as an id such as `"zip"`, `"gzip"` or `"seven_zip"`, or
 * `"unknown"`. Only the first bytes are looked at; 64 KiB is always enough.
 */
public fun sniff(data: ByteArray): String = kinded { ArchiveKodec.sniff(data).id }

/**
 * Compress [data] with the codec named [codec], one of [codecs]. [level] (0–9) applies to
 * the DEFLATE family (`deflate`, `zlib`, `gzip`); other codecs use their default.
 */
public fun compress(codec: String, data: ByteArray, level: Int = 6): ByteArray = kinded {
    val chosen = codecNamed(codec)
    // Dispatch on the resolved codec, since the lookup ignores the case of [codec].
    val deflateFamily = chosen.id == CodecId.DEFLATE || chosen.id == CodecId.ZLIB || chosen.id == CodecId.GZIP
    if (deflateFamily) chosen.compress(data, DeflateOptions { this.level = level }) else chosen.compress(data)
}

/** Decompress [data] with the codec named [codec], producing at most [maxBytes] bytes. */
public fun decompress(codec: String, data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray =
    kinded { codecNamed(codec).decompress(data, limits(maxBytes)) }

/**
 * Decompress [data], detecting gzip, zlib, bzip2, xz, zstd, LZ4 or framed Snappy. Raw
 * DEFLATE, raw Snappy, LZMA and Brotli cannot be reliably detected: use [decompress] with
 * their codec id.
 */
public fun decompressAny(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray =
    kinded { ArchiveKodec.decompress(data, limits(maxBytes)) }

/** Compress [data] as a gzip member. */
public fun gzip(data: ByteArray, level: Int = 6): ByteArray = compress("gzip", data, level)

/** Decompress every member of a gzip stream. */
public fun gunzip(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decompress("gzip", data, maxBytes)

/** Compress [data] as a raw DEFLATE stream, with no header or checksum. */
public fun deflate(data: ByteArray, level: Int = 6): ByteArray = compress("deflate", data, level)

/** Decompress a raw DEFLATE stream. */
public fun inflate(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decompress("deflate", data, maxBytes)

/** Compress [data] as a zlib stream (RFC 1950). */
public fun zlib(data: ByteArray, level: Int = 6): ByteArray = compress("zlib", data, level)

/** Decompress a zlib stream (RFC 1950). */
public fun unzlib(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decompress("zlib", data, maxBytes)

/** Compress [data] as an LZ4 frame. */
public fun lz4(data: ByteArray): ByteArray = compress("lz4", data)

/** Decompress an LZ4 frame. */
public fun unlz4(data: ByteArray, maxBytes: Double = DEFAULT_MAX_BYTES): ByteArray = decompress("lz4", data, maxBytes)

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
    data: ByteArray,
    format: String? = null,
    password: String? = null,
    maxBytes: Double = DEFAULT_MAX_BYTES,
): Archive = kinded {
    val options = ArchiveOpenOptions {
        limits = limits(maxBytes)
        if (password != null) this.password = ArchivePasswordProvider.of(password.toCharArray())
    }
    Archive(ArchiveKodec.open(data, format, options))
}

/**
 * Write a ZIP archive holding [members], each DEFLATE-compressed, in the order given. With a
 * [password], each file is encrypted with WinZip AES (AE-2) under a [keyBits]-bit key: 128,
 * 192 or 256. 7-Zip, WinZip and [open] read such archives. Directories are not encrypted.
 *
 * @throws Error if [password] is empty or [keyBits] is not 128, 192 or 256.
 */
public fun zip(members: Array<ZipMember>, password: String? = null, keyBits: Int = 256): ByteArray = kinded {
    val files = members.map { ZipWriter.FileSpec(it.name, it.data) }
    if (password == null) return@kinded ZipWriter.write(files)
    val secret = password.toCharArray()
    try {
        ZipWriter.write(files, ZipEncryption(secret, keyBits))
    } finally {
        secret.fill('\u0000')
    }
}

private fun codecNamed(name: String): Codec =
    ArchiveKodec.codec(name) ?: throw ArchiveUnsupportedException("no codec named '$name'")
