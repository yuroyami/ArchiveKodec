package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.checkedArraySize
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import kotlin.jvm.JvmSynthetic
import kotlin.text.CharacterCodingException

/**
 * Buffered ustar writer for regular files and directories, with GNU `L` records
 * when a UTF-8 name cannot fit the ustar name/prefix fields. Emits unsigned header
 * checksums, 512-byte data padding and two zero EOF blocks. The complete archive
 * must fit in one ByteArray. Compress the result separately to produce `.tar.gz`.
 *
 * Names are preserved, not sanitized for filesystem extraction. Empty names,
 * embedded NUL and malformed Unicode are rejected. A name ending in slash must
 * describe a directory. Metadata defaults are reproducible: time/IDs zero and
 * permission mode 0644. No filesystem is inspected or modified.
 * [FileSpec]s give regular files and directories only, with GNU long names, as before.
 * File descriptions own their payload snapshots.
 *
 * [EntrySpec]s ([writeEntries] and [TarStreamWriter.put]) give
 * the whole of pax (POSIX.1-2001), as GNU tar and bsdtar write `--format=pax`: files,
 * directories, symbolic and hard links, character and block devices and FIFOs; a pax `x` record
 * before a header that ustar cannot hold, with `path` and `linkpath` past the ustar fields,
 * `size` from 8 GiB, `uid` and `gid` past seven octal digits, `uname` and `gname` past 31
 * bytes, `mtime` with nanoseconds or outside 1970 to 2514, `atime` and `ctime` when set,
 * `LIBARCHIVE.creationtime` for the creation time, `comment`, and each extended attribute as
 * `SCHILY.xattr.<name>`; device numbers past seven octal digits in GNU's base-256 form; and a
 * sparse file ([EntrySpec.holes]) as GNU sparse 1.0, its map at the start of its data and its
 * name and size in `GNU.sparse.name` and `GNU.sparse.realsize`. Holes must hold zeros. A
 * missing time is written as 0 and a missing mode as 0644 (0755 for a directory, 0777 for a
 * link). TAR has no sockets, which are refused; it drops [EntrySpec.windowsAttributes] and
 * [EntrySpec.method], which a strict writer refuses instead.
 */
public object TarWriter {
    /** Immutable regular-file or directory settings and an owned body snapshot. */
    public class FileSpec private constructor(builder: Builder) {
        /** Exact archive name, validated by [write]; not a sanitized filesystem path. */
        public val name: String = builder.name
        /** Independent copy of the stored body; directories have no body. */
        public val data: ByteArray get() = content.copyOf()
        /** Whether to emit a directory header (type 5) instead of a regular file (type 0). */
        public val isDirectory: Boolean = builder.isDirectory
        /** Unix permission bits, without file-type bits; default octal 0644. */
        public val mode: Int = builder.mode
        /** Nonnegative owner ID fitting seven octal digits; default zero. */
        public val uid: Int = builder.uid
        /** Nonnegative group ID fitting seven octal digits; default zero. */
        public val gid: Int = builder.gid
        /** Nonnegative Unix seconds fitting eleven octal digits; default zero. */
        public val modificationTime: Long = builder.modificationTime

        init {
            require(mode in 0..0xfff) { "TAR: mode must contain only Unix permission bits" }
            require(uid in 0..0x1fffff && gid in 0..0x1fffff) { "TAR: uid and gid must fit seven octal digits" }
            require(modificationTime in 0..0x1ffffffffL) { "TAR: modificationTime must fit eleven octal digits" }
            require(!isDirectory || builder.data.isEmpty()) { "TAR: directories cannot have a data body" }
        }

        private val content: ByteArray = builder.data.copyOf()

        @get:JvmSynthetic
        public val payload: ByteArray get() = content

        /** Snapshot [data] with reproducible regular-file metadata. */
        @Throws(IllegalArgumentException::class)
        public constructor(name: String, data: ByteArray) : this(Builder(name, data))

        /** Mutable single-thread settings; [build] takes an independent snapshot. */
        public class Builder public constructor(
            /** Exact member name, validated by [write]. */
            public var name: String,
            /** Body bytes copied by [build]. */
            public var data: ByteArray,
        ) {
            /** See [FileSpec.isDirectory]. A directory requires an empty body. */
            public var isDirectory: Boolean = false
            /** Permission bits from octal 0000 through 7777; default octal 0644. */
            public var mode: Int = 0x1a4
            /** Owner ID from zero through octal 7777777; default zero. */
            public var uid: Int = 0
            /** Group ID from zero through octal 7777777; default zero. */
            public var gid: Int = 0
            /** Unix seconds from zero through octal 77777777777; default zero. */
            public var modificationTime: Long = 0

            internal constructor(source: FileSpec) : this(source.name, source.content.copyOf()) {
                isDirectory = source.isDirectory
                mode = source.mode
                uid = source.uid
                gid = source.gid
                modificationTime = source.modificationTime
            }

            /**
             * Snapshot settings and body.
             * @throws IllegalArgumentException for out-of-range metadata or a directory with data.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): FileSpec = FileSpec(this)
        }

        /**
         * Configure an independent copy, including independently mutable body bytes.
         * @throws IllegalArgumentException if the resulting settings fail [Builder.build] validation.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): FileSpec = Builder(this).apply(configure).build()

        /** Compare names, numeric metadata, directory flags and body contents. */
        override fun equals(other: Any?): Boolean = this === other || other is FileSpec &&
            name == other.name && isDirectory == other.isDirectory && mode == other.mode &&
            uid == other.uid && gid == other.gid && modificationTime == other.modificationTime &&
            content.contentEquals(other.content)

        /** Hash metadata and body contents. */
        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + isDirectory.hashCode()
            result = 31 * result + mode
            result = 31 * result + uid
            result = 31 * result + gid
            result = 31 * result + modificationTime.hashCode()
            return 31 * result + content.contentHashCode()
        }

        /** Bounded description without dumping names or bodies. */
        override fun toString(): String = "FileSpec(nameLength=${name.length}, bytes=${content.size}, " +
            "isDirectory=$isDirectory, mode=${mode.toString(8)}, uid=$uid, gid=$gid, modificationTime=$modificationTime)"

        /** Construct member settings with a builder action. */
        public companion object {
            /**
             * Configure metadata before taking a snapshot.
             * @throws IllegalArgumentException if the settings fail [Builder.build] validation.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(name: String, data: ByteArray, configure: Builder.() -> Unit): FileSpec =
                Builder(name, data).apply(configure).build()
        }
    }

    private class Prepared(val spec: FileSpec, val name: ByteArray, val prefix: ByteArray, val longName: ByteArray?)

    /**
     * Assemble members in the supplied order, preserving duplicate names.
     * Uses ustar prefix splitting where possible and a GNU long-name record otherwise.
     * Validates names and the complete size before allocating archive storage.
     * Empty input produces exactly two zero blocks. No compression is applied.
     *
     * @throws ArchiveFormatException for invalid names, malformed Unicode, or a regular-file name ending in slash.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if output cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>): ByteArray {
        var total = 1024L + 512L * files.size
        checkedArraySize(total)
        val prepared = ArrayList<Prepared>()
        for (spec in files) {
            val encoded = encodeName(spec)
            var name = encoded
            var prefix = byteArrayOf()
            var longName: ByteArray? = null
            if (encoded.size > 100) {
                val split = if (encoded.size <= 256) (encoded.lastIndex downTo 1).firstOrNull {
                    encoded[it].toInt() == 47 && it <= 155 && encoded.size - it - 1 in 1..100
                } else null
                if (split != null) {
                    prefix = encoded.copyOfRange(0, split)
                    name = encoded.copyOfRange(split + 1, encoded.size)
                } else {
                    longName = encoded
                    name = "LongName".encodeToByteArray()
                    total += 512 + align512(encoded.size + 1L)
                }
            }
            total += align512(spec.payload.size.toLong())
            checkedArraySize(total)
            prepared.add(Prepared(spec, name, prefix, longName))
        }
        val out = ByteArrayBuilder(checkedArraySize(total))
        for (file in prepared) {
            val spec = file.spec
            val longName = file.longName
            if (longName != null) {
                out.append(header("././@LongLink".encodeToByteArray(), byteArrayOf(), longName.size + 1L, 'L', 0x1a4, 0, 0, 0))
                out.append(longName)
                out.append(0)
                pad(out)
            }
            out.append(header(file.name, file.prefix, spec.payload.size.toLong(),
                if (spec.isDirectory) '5' else '0', spec.mode, spec.uid, spec.gid, spec.modificationTime))
            out.append(spec.payload)
            pad(out)
        }
        out.append(ByteArray(1024))
        return out.takeByteArray()
    }

    private fun encodeName(spec: FileSpec): ByteArray = encodeName(spec.name, spec.isDirectory)

    internal fun encodeName(name: String, isDirectory: Boolean): ByteArray {
        if (name.isEmpty() || '\u0000' in name || !isDirectory && name.endsWith('/')) {
            throw ArchiveFormatException("TAR: invalid member name or directory spelling on a regular file", entryName = name)
        }
        return try {
            name.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw ArchiveFormatException("TAR: filename is not valid Unicode", entryName = name, cause = error)
        }
    }

    /**
     * The records before one member's data: a GNU long-name record when the name fits no ustar
     * split, a pax record when the size passes the 11 octal digits of ustar, then the header.
     */
    @ArchiveKodecSpi
    @Throws(ArchiveFormatException::class)
    public fun headerRecords(name: String, isDirectory: Boolean, size: Long, mode: Int, uid: Int, gid: Int, time: Long): ByteArray {
        val encoded = encodeName(name, isDirectory)
        val out = ByteArrayBuilder(1536)
        var base = encoded
        var prefix = byteArrayOf()
        if (encoded.size > 100) {
            val split = if (encoded.size <= 256) (encoded.lastIndex downTo 1).firstOrNull {
                encoded[it].toInt() == 47 && it <= 155 && encoded.size - it - 1 in 1..100
            } else null
            if (split != null) {
                prefix = encoded.copyOfRange(0, split)
                base = encoded.copyOfRange(split + 1, encoded.size)
            } else {
                out.append(header("././@LongLink".encodeToByteArray(), byteArrayOf(), encoded.size + 1L, 'L', 0x1a4, 0, 0, 0))
                out.append(encoded)
                out.append(0)
                pad(out)
                base = "LongName".encodeToByteArray()
            }
        }
        // pax records for what the 11 octal digits of ustar cannot hold: a size of 8 GiB or more,
        // and a time before 1970 or after 2514. The ustar fields then hold 0 and the clamped time.
        val pax = buildList {
            if (size > MAX_USTAR_SIZE) add("size=$size")
            if (time !in 0..MAX_USTAR_SIZE) add("mtime=$time")
        }
        if (pax.isNotEmpty()) {
            val records = ByteArrayBuilder(64)
            for (field in pax) {
                // "NN key=value\n", where NN counts the whole record including itself.
                val body = " $field\n"
                var length = body.length + 2
                while ((length.toString() + body).length != length) length = (length.toString() + body).length
                records.append((length.toString() + body).encodeToByteArray())
            }
            val bytes = records.takeByteArray()
            out.append(header("././@PaxHeader".encodeToByteArray(), byteArrayOf(), bytes.size.toLong(), 'x', 0x1a4, 0, 0, 0))
            out.append(bytes)
            pad(out)
        }
        val ustarSize = if (size > MAX_USTAR_SIZE) 0L else size
        val ustarTime = time.coerceIn(0, MAX_USTAR_SIZE)
        out.append(header(base, prefix, ustarSize, if (isDirectory) '5' else '0', mode, uid, gid, ustarTime))
        return out.takeByteArray()
    }

    /**
     * Assemble [entries] in order as pax (see the class description), reading data given as a
     * source whole, since the archive is built in memory; [TarStreamWriter.put] streams it.
     *
     * @throws ArchiveFormatException for an invalid name or link target, a socket, data that ends
     *   before or runs past its size, a nonzero byte in a hole, or, when strict, metadata TAR drops.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if output cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray {
        val plans = entries.map { TarEntryWriter.plan(it, options.strict) }
        var total = 1024L
        for (plan in plans) {
            total += plan.header.size + align512(plan.storedSize)
            checkedArraySize(total)
        }
        val out = ByteArrayBuilder(checkedArraySize(total))
        val buffer = ByteArray(64 * 1024)
        for ((index, plan) in plans.withIndex()) {
            out.append(plan.header)
            TarEntryWriter.copyData(entries[index].name, plan, entries[index].openData(), buffer) { b, o, l -> out.append(b, o, l) }
        }
        out.append(ByteArray(1024))
        return out.takeByteArray()
    }

    /** The largest size the 12-byte octal field holds: 11 digits. */
    internal const val MAX_USTAR_SIZE = 0x1FFFFFFFFL

    private fun header(name: ByteArray, prefix: ByteArray, size: Long, type: Char, mode: Int, uid: Int, gid: Int, time: Long): ByteArray {
        val bytes = ByteArray(512)
        name.copyInto(bytes)
        octal(bytes, 100, 8, mode.toLong())
        octal(bytes, 108, 8, uid.toLong())
        octal(bytes, 116, 8, gid.toLong())
        octal(bytes, 124, 12, size)
        octal(bytes, 136, 12, time)
        bytes.fill(32, 148, 156)
        bytes[156] = type.code.toByte()
        "ustar\u0000".encodeToByteArray().copyInto(bytes, 257)
        bytes[263] = 48
        bytes[264] = 48
        octal(bytes, 329, 8, 0)
        octal(bytes, 337, 8, 0)
        prefix.copyInto(bytes, 345)
        var checksum = 0L
        for (byte in bytes) checksum += byte.toLong() and 255L
        octal(bytes, 148, 7, checksum) // Six octal digits, NUL, then the existing space.
        return bytes
    }

    private fun octal(bytes: ByteArray, start: Int, width: Int, value: Long) {
        var rest = value
        for (index in start + width - 2 downTo start) {
            bytes[index] = (48 + (rest and 7).toInt()).toByte()
            rest = rest ushr 3
        }
        bytes[start + width - 1] = 0
    }

    private fun pad(out: ByteArrayBuilder) {
        repeat((512 - (out.size and 511)) and 511) { out.append(0) }
    }

    private fun align512(size: Long): Long = (size + 511) and -512L
}
