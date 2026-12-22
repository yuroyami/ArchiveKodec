package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamWriter
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.CodecRegistry

/** Settings of a test entry, with times in whole seconds and modes that may carry the file type bits. */
internal class EntryFields {
    var method: ZipMethod = ZipMethod.DEFLATED
    var modificationTime: Long? = null
    var mode: Int? = null
    var uid: Long? = null
    var gid: Long? = null
    var comment: String? = null
    var options: CodecOptions? = null
    var isDirectory: Boolean = false
}

private fun entry(name: String, size: Long, source: ByteSource?, bytes: ByteArray?, fields: EntryFields, zip: Boolean): EntrySpec =
    EntrySpec(name) {
        val kind = (fields.mode ?: 0) and 0xF000
        when {
            fields.isDirectory || name.endsWith('/') || kind == 0x4000 -> type = EntryType.DIRECTORY
            kind == 0xA000 -> { type = EntryType.SYMBOLIC_LINK; linkTarget = bytes!!.decodeToString() }
            bytes != null -> data(bytes)
            size == EntrySpec.UNKNOWN_SIZE -> data(source!!)
            else -> data(source!!, size)
        }
        lastModified = fields.modificationTime?.let { ArchiveTime(it) }
        mode = fields.mode?.and(0xFFF)
        uid = fields.uid
        gid = fields.gid
        comment = fields.comment
        if (zip && type == EntryType.FILE) {
            method = fields.method.id
            options = fields.options
        }
    }

/** The codec id that names this method in an [EntrySpec]. */
internal val ZipMethod.id: CodecId get() = when (this) {
    ZipMethod.STORED -> CodecId.STORE
    ZipMethod.DEFLATED -> CodecId.DEFLATE
    ZipMethod.DEFLATE64 -> CodecId.DEFLATE64
    ZipMethod.BZIP2 -> CodecId.BZIP2
    ZipMethod.LZMA -> CodecId.LZMA
    ZipMethod.ZSTD -> CodecId.ZSTD
    ZipMethod.XZ -> CodecId.XZ
    ZipMethod.PPMD -> CodecId.PPMD
}

/** A ZIP entry: a directory when [name] ends in a slash, else a file of [data] in [method]. */
internal fun zipFile(name: String, data: ByteArray, method: ZipMethod = ZipMethod.DEFLATED, configure: EntryFields.() -> Unit = {}): EntrySpec =
    entry(name, data.size.toLong(), null, data, EntryFields().apply { this.method = method }.apply(configure), zip = true)

/** An entry for a format without methods; the type bits of its mode pick the type. */
internal fun plainFile(name: String, data: ByteArray, configure: EntryFields.() -> Unit = {}): EntrySpec =
    entry(name, data.size.toLong(), null, data, EntryFields().apply(configure), zip = false)

internal fun ZipWriter.write(files: List<EntrySpec>, comment: String): ByteArray = write(files, ZipWriteOptions { this.comment = comment })
internal fun ZipWriter.write(files: List<EntrySpec>, encryption: ZipEncryption): ByteArray = write(files, ZipWriteOptions { this.encryption = encryption })
internal fun ZipWriter.write(files: List<EntrySpec>, codecs: CodecRegistry): ByteArray = write(files, ZipWriteOptions { this.codecs = codecs })
internal fun ZipWriter.write(files: List<EntrySpec>, comment: String, encryption: ZipEncryption): ByteArray =
    write(files, ZipWriteOptions { this.comment = comment; this.encryption = encryption })

internal fun ArchiveWriter.putFile(
    name: String, size: Long, data: ByteSource, mode: Int? = null, modificationTime: Long? = null, uid: Long? = null, gid: Long? = null,
): Unit = put(entry(name, size, data, null, EntryFields().also {
    it.mode = mode; it.modificationTime = modificationTime; it.uid = uid; it.gid = gid
}, zip = false))

/** Put a file of a size not known before. */
internal fun ZipStreamWriter.putFile(
    name: String, data: ByteSource, method: ZipMethod = ZipMethod.DEFLATED, lastModifiedEpochSeconds: Long? = null,
    unixMode: Int? = null, comment: String? = null, deflateOptions: CodecOptions? = null,
): Unit = put(entry(name, EntrySpec.UNKNOWN_SIZE, data, null, EntryFields().also {
    it.method = method; it.modificationTime = lastModifiedEpochSeconds; it.mode = unixMode; it.comment = comment; it.options = deflateOptions
}, zip = true))

private fun directory(name: String, mode: Int?, time: Long?, comment: String?): EntrySpec = entry(name, 0, null, ByteArray(0), EntryFields().also {
    it.isDirectory = true; it.mode = mode; it.modificationTime = time; it.comment = comment
}, zip = false)

internal fun ZipStreamWriter.putDirectory(name: String, lastModifiedEpochSeconds: Long? = null, unixMode: Int? = null, comment: String? = null): Unit =
    put(directory(name, unixMode, lastModifiedEpochSeconds, comment))

internal fun TarStreamWriter.putDirectory(name: String, mode: Int? = null, modificationTime: Long? = null): Unit = put(directory(name, mode, modificationTime, null))
internal fun CpioStreamWriter.putDirectory(name: String, mode: Int? = null, modificationTime: Long? = null): Unit = put(directory(name, mode, modificationTime, null))
internal fun CpioStreamWriter.putSymbolicLink(name: String, target: String): Unit = put(plainFile(name, target.encodeToByteArray()) { mode = 0xA1FF })
