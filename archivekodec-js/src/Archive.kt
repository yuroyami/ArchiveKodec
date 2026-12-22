@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

package io.github.yuroyami.archivekodec.js

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import org.khronos.webgl.Uint8Array

/** An open archive, from `open`, here or in a subpath such as `archivekodec/zip`. Read members by name or by position in [entries], then [close] it. */
public class Archive internal constructor(private val reader: ArchiveReader) {
    private val listed: List<ArchiveEntry> = reader.entries()

    /** The archive's format id, such as `"zip"`. */
    public val format: String = reader.format.name

    /** The members, in the order the archive stores them. A fresh array on each access. */
    public val entries: Array<Entry> get() = Array(listed.size) { Entry(listed[it], it) }

    /**
     * The contents of the last member called [name], as in every facade: extracting the
     * archive leaves that one in place. [readAt] reads an earlier one. A symbolic link reads
     * as its target's path in the formats that store the target as data.
     *
     * @throws Error if no member has that name, or the member cannot be read.
     */
    public fun read(name: String): Uint8Array {
        val entry = listed.lastOrNull { it.name == name } ?: throw IllegalArgumentException("no member named '$name'")
        return kinded { reader.read(entry).toUint8() }
    }

    /** The contents of the member at [index] in [entries], for archives that repeat a name. */
    public fun readAt(index: Int): Uint8Array {
        require(index in listed.indices) { "no member at index $index; the archive has ${listed.size}" }
        return kinded { reader.read(listed[index]).toUint8() }
    }

    /** Release the archive. Reads after closing throw. */
    public fun close() {
        kinded { reader.close() }
    }
}

/** One member of an [Archive]. */
public class Entry internal constructor(entry: ArchiveEntry, index: Int) {
    /** The position of this member in [Archive.entries], for [Archive.readAt]. */
    public val index: Int = index

    /** The stored name, `/`-separated; directories may end with `/`. Not a safe path as it is. */
    public val name: String = entry.name

    /** The uncompressed size in bytes. */
    public val size: Double = entry.size.toDouble()

    /** The stored (compressed) size in bytes. */
    public val compressedSize: Double = entry.compressedSize.toDouble()

    /** True for a directory. */
    public val isDirectory: Boolean = entry.isDirectory

    /** True when reading needs a password. */
    public val isEncrypted: Boolean = entry.isEncrypted

    /** True for a symbolic link; see [linkTarget]. */
    public val isSymbolicLink: Boolean = entry.isSymbolicLink

    /** True for a hard link, which reads as the data of the member it names. */
    public val isHardLink: Boolean = entry.isHardLink

    /** The path a link points to, where the format stores it as metadata, or null. */
    public val linkTarget: String? = entry.linkTarget

    /** The modification time in milliseconds since 1970, as `new Date(...)` takes, or null. */
    public val lastModified: Double? = entry.lastModifiedEpochSeconds?.let { it.toDouble() * 1000 }

    /** The CRC-32 the archive records for the contents, or null. */
    public val crc32: Double? = entry.crc32?.toDouble()

    /** The Unix permission and type bits, or null. */
    public val unixMode: Int? = entry.unixMode

    /** The codec the member is stored with, such as `"deflate"` or `"store"`. */
    public val codec: String = entry.codec.name

    /** The member's comment, or null. */
    public val comment: String? = entry.comment
}

/** A file for `zip`: its [name] in the archive and its [data]. */
public class ZipMember(
    /** The name in the archive, `/`-separated. */
    public val name: String,
    /** The contents. */
    public val data: Uint8Array,
)
