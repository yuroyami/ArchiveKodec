package io.github.yuroyami.archivekodec.archive.cpio

import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.checkedArraySize
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import kotlin.jvm.JvmSynthetic
import kotlin.text.CharacterCodingException

/**
 * Buffered cpio writer for the `newc` and `crc` ASCII dialects used by initramfs, and for
 * POSIX `odc`. newc and crc write 110-byte headers, NUL-terminated UTF-8 names, four-byte
 * alignment and a final `TRAILER!!!` record; odc writes 76-byte octal headers without
 * padding. The complete archive must fit in one ByteArray.
 * The crc dialect stores an unsigned byte sum, not a cyclic redundancy check.
 *
 * Names are preserved, not sanitized for filesystem extraction. Empty names,
 * embedded NUL, malformed Unicode and the exact trailer name are rejected.
 * Metadata defaults are reproducible: inode/time/IDs/devices zero, one link and
 * regular-file mode 0100644. Hard links require caller-supplied matching inode and
 * device numbers with [FileSpec.linkCount] greater than one. Payload placement and
 * member ordering are preserved; no filesystem is inspected or modified.
 * No old binary or compressed output is emitted. File descriptions own their
 * payload snapshots; this object has no mutable state.
 */
public object CpioWriter {
    /** ASCII cpio header and checksum convention. */
    public enum class Dialect {
        /** Magic 070701, with a zero check field. */
        NEWC,
        /** Magic 070702, with the body's unsigned byte sum modulo 2^32. */
        CRC,
        /**
         * Magic 070707, POSIX.1 `cpio -H odc`: octal fields, one device number of
         * `major * 256 + minor`, no padding. Sizes stop at 8 GiB, and the inode, mode, ids,
         * link count and device numbers at 262143; larger values fail the write.
         */
        ODC,
    }

    /** Immutable member metadata and an owned payload snapshot. */
    public class FileSpec private constructor(builder: Builder) {
        /** Exact archive name, validated by [write]; not a sanitized filesystem path. */
        public val name: String = builder.name
        /** Independent copy of the member's stored body. */
        public val data: ByteArray get() = content.copyOf()
        /** Unsigned 32-bit inode number; default zero. */
        public val inode: Long = builder.inode
        /** Unix file type and permissions in the low 16 bits; default octal 0100644. */
        public val mode: Int = builder.mode
        /** Unsigned 32-bit owner ID; default zero. */
        public val uid: Long = builder.uid
        /** Unsigned 32-bit group ID; default zero. */
        public val gid: Long = builder.gid
        /** Unsigned 32-bit link count; default one. Values above one identify hard-link groups. */
        public val linkCount: Long = builder.linkCount
        /** Unsigned 32-bit seconds since the Unix epoch; default zero. */
        public val modificationTime: Long = builder.modificationTime
        /** Unsigned 32-bit major number of the containing device; default zero. */
        public val deviceMajor: Long = builder.deviceMajor
        /** Unsigned 32-bit minor number of the containing device; default zero. */
        public val deviceMinor: Long = builder.deviceMinor
        /** Unsigned 32-bit major number of a device node; default zero. */
        public val rdevMajor: Long = builder.rdevMajor
        /** Unsigned 32-bit minor number of a device node; default zero. */
        public val rdevMinor: Long = builder.rdevMinor

        init {
            for (value in longArrayOf(inode, uid, gid, linkCount, modificationTime,
                deviceMajor, deviceMinor, rdevMajor, rdevMinor)) {
                require(value in 0..0xffffffffL) { "cpio: metadata must fit an unsigned 32-bit field" }
            }
            require(mode in 0..0xffff) { "cpio: mode must fit the Unix type and permission bits" }
            val type = mode and 0xf000
            require(type in intArrayOf(0x1000, 0x2000, 0x4000, 0x6000, 0x8000, 0xa000, 0xc000)) {
                "cpio: mode must identify a supported Unix file type"
            }
            require(type == 0x8000 || type == 0xa000 || builder.data.isEmpty()) {
                "cpio: only regular files and symlinks may have a data body"
            }
            require(type != 0xa000 || builder.data.isNotEmpty() && 0.toByte() !in builder.data) {
                "cpio: a symlink needs a nonempty target without NUL"
            }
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
            /** Stored body, copied by [build]. Symlinks store their target here. */
            public var data: ByteArray,
        ) {
            /** See [FileSpec.inode]. Must fit an unsigned 32-bit field. */
            public var inode: Long = 0
            /** See [FileSpec.mode]. Directories and special files require an empty body. */
            public var mode: Int = 0x81a4
            /** See [FileSpec.uid]. Must fit an unsigned 32-bit field. */
            public var uid: Long = 0
            /** See [FileSpec.gid]. Must fit an unsigned 32-bit field. */
            public var gid: Long = 0
            /** See [FileSpec.linkCount]. Must fit an unsigned 32-bit field. */
            public var linkCount: Long = 1
            /** See [FileSpec.modificationTime]. Must fit an unsigned 32-bit field. */
            public var modificationTime: Long = 0
            /** See [FileSpec.deviceMajor]. Must fit an unsigned 32-bit field. */
            public var deviceMajor: Long = 0
            /** See [FileSpec.deviceMinor]. Must fit an unsigned 32-bit field. */
            public var deviceMinor: Long = 0
            /** See [FileSpec.rdevMajor]. Must fit an unsigned 32-bit field. */
            public var rdevMajor: Long = 0
            /** See [FileSpec.rdevMinor]. Must fit an unsigned 32-bit field. */
            public var rdevMinor: Long = 0

            internal constructor(source: FileSpec) : this(source.name, source.content.copyOf()) {
                inode = source.inode
                mode = source.mode
                uid = source.uid
                gid = source.gid
                linkCount = source.linkCount
                modificationTime = source.modificationTime
                deviceMajor = source.deviceMajor
                deviceMinor = source.deviceMinor
                rdevMajor = source.rdevMajor
                rdevMinor = source.rdevMinor
            }

            /**
             * Snapshot settings and body.
             * @throws IllegalArgumentException for out-of-range metadata, an unknown file
             * type, a body on a directory/special file, or an empty/NUL-containing symlink target.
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

        /** Compare names, numeric metadata and body contents. */
        override fun equals(other: Any?): Boolean = this === other || other is FileSpec &&
            name == other.name && inode == other.inode && mode == other.mode && uid == other.uid &&
            gid == other.gid && linkCount == other.linkCount && modificationTime == other.modificationTime &&
            deviceMajor == other.deviceMajor && deviceMinor == other.deviceMinor &&
            rdevMajor == other.rdevMajor && rdevMinor == other.rdevMinor && content.contentEquals(other.content)

        /** Hash names, numeric metadata and body contents. */
        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + inode.hashCode()
            result = 31 * result + mode
            result = 31 * result + uid.hashCode()
            result = 31 * result + gid.hashCode()
            result = 31 * result + linkCount.hashCode()
            result = 31 * result + modificationTime.hashCode()
            result = 31 * result + deviceMajor.hashCode()
            result = 31 * result + deviceMinor.hashCode()
            result = 31 * result + rdevMajor.hashCode()
            result = 31 * result + rdevMinor.hashCode()
            return 31 * result + content.contentHashCode()
        }

        /** Bounded description without dumping names or bodies. */
        override fun toString(): String = "FileSpec(nameLength=${name.length}, bytes=${content.size}, " +
            "inode=$inode, mode=${mode.toString(8)}, linkCount=$linkCount)"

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

    /**
     * Write [entries] in [dialect]: every type cpio holds (file, directory without its trailing
     * slash, symbolic link with its target as data, character and block device, FIFO, socket),
     * with the mode, uid, gid and modification time in seconds; data given as a source is read
     * whole. Each entry gets inode number `index + 1`; a hard link shares its target's inode, the
     * group's link count is its size, and only the target carries the data. It drops the owner and
     * group names, the access, change and creation times, extended attributes, Windows attributes,
     * the comment and the method, which a strict writer refuses instead; a sparse file's holes are
     * stored as zeros.
     *
     * @throws ArchiveFormatException for an invalid name, a hard link to no earlier member, data
     *   that ends before or runs past its size, or, when strict, metadata cpio drops.
     * @throws IllegalArgumentException for a time, id or device number that does not fit 32 bits.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if output cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, dialect: Dialect = Dialect.NEWC, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray {
        val inodes = LongArray(entries.size) { it + 1L }
        val byName = HashMap<String, Int>()
        for ((index, entry) in entries.withIndex()) {
            if (options.strict) {
                val dropped = listOfNotNull(
                    "ownerName".takeIf { entry.ownerName != null }, "groupName".takeIf { entry.groupName != null },
                    "lastAccessed".takeIf { entry.lastAccessed != null }, "statusChanged".takeIf { entry.statusChanged != null },
                    "created".takeIf { entry.created != null }, "xattrs".takeIf { entry.xattrs.isNotEmpty() },
                    "windowsAttributes".takeIf { entry.windowsAttributes != null }, "comment".takeIf { entry.comment != null },
                    "method".takeIf { entry.method != null },
                )
                if (dropped.isNotEmpty()) {
                    throw ArchiveFormatException("cpio cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
                }
            }
            if (entry.type == EntryType.HARD_LINK) {
                val target = byName[entry.linkTarget!!.trimEnd('/')]
                    ?: throw ArchiveFormatException("cpio: hard link to '${entry.linkTarget}', which no earlier member names", entryName = entry.name)
                inodes[index] = inodes[target]
            }
            byName[entry.name.trimEnd('/')] = index
        }
        val counts = HashMap<Long, Long>()
        for (inode in inodes) counts[inode] = (counts[inode] ?: 0) + 1
        val specs = entries.mapIndexed { index, entry ->
            val target = if (entry.type == EntryType.HARD_LINK) entries[byName.getValue(entry.linkTarget!!.trimEnd('/')).let { at ->
                // The member the link names, followed through earlier links.
                var i = at
                while (entries[i].type == EntryType.HARD_LINK) i = byName.getValue(entries[i].linkTarget!!.trimEnd('/'))
                i
            }] else entry
            val type = when (target.type) {
                EntryType.FILE -> 0x8000
                EntryType.DIRECTORY -> 0x4000
                EntryType.SYMBOLIC_LINK -> 0xA000
                EntryType.CHARACTER_DEVICE -> 0x2000
                EntryType.BLOCK_DEVICE -> 0x6000
                EntryType.FIFO -> 0x1000
                EntryType.SOCKET -> 0xC000
                EntryType.HARD_LINK -> error("followed above")
            }
            val data = when (entry.type) {
                EntryType.FILE -> readWhole(entry)
                EntryType.SYMBOLIC_LINK -> entry.linkTarget!!.encodeToByteArray()
                else -> ByteArray(0)
            }
            val permissions = entry.mode ?: target.mode ?: when (type) {
                0x4000 -> 0x1ED
                0xA000 -> 0x1FF
                else -> 0x1A4
            }
            FileSpec(if (entry.type == EntryType.DIRECTORY) entry.name.trimEnd('/').ifEmpty { "." } else entry.name, data) {
                inode = inodes[index]
                mode = type or permissions
                uid = entry.uid ?: 0
                gid = entry.gid ?: 0
                linkCount = counts.getValue(inodes[index])
                modificationTime = entry.lastModified?.epochSeconds ?: 0
                rdevMajor = target.deviceMajor ?: 0
                rdevMinor = target.deviceMinor ?: 0
            }
        }
        return write(specs, dialect)
    }

    private fun readWhole(entry: EntrySpec): ByteArray {
        entry.data?.let { return it }
        val size = checkedArraySize(entry.size)
        val bytes = ByteArray(size)
        val source = entry.openData()
        var at = 0
        while (at < size) {
            val n = source.read(bytes, at, size - at)
            if (n < 0) throw ArchiveFormatException("cpio: '${entry.name}' ended after $at of $size bytes", entryName = entry.name)
            FailStop.checkRead(n, size - at, "cpio", entry.name)
            at += n
        }
        if (source.read(ByteArray(1), 0, 1) >= 0) throw ArchiveFormatException("cpio: '${entry.name}' has more data than its size $size", entryName = entry.name)
        return bytes
    }

    private class Prepared(val spec: FileSpec, val name: ByteArray)
    private data class LinkKey(val major: Long, val minor: Long, val inode: Long)

    /**
     * Write [Dialect.NEWC] members in the supplied order, followed by the trailer.
     * @throws ArchiveFormatException for an invalid name or conflicting hard-link file types.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if output cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>): ByteArray = write(files, Dialect.NEWC)

    /**
     * Write the selected dialect, preserving duplicate names, order and body placement.
     * Validates names, hard-link types and total size before allocating archive storage.
     * Empty input produces only the padded trailer. No 512-byte block padding is added.
     *
     * @throws ArchiveFormatException for an empty/reserved name, NUL, malformed Unicode,
     * or conflicting file types in a hard-link group.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if output cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>, dialect: Dialect): ByteArray {
        var total = 124L + 112L * files.size // Trailer and the smallest possible named headers.
        checkedArraySize(total)
        val prepared = ArrayList<Prepared>()
        val links = HashMap<LinkKey, Int>()
        for (spec in files) {
            val name = encodeName(spec.name)
            val type = spec.mode and 0xf000
            if (spec.linkCount > 1 && type != 0x4000) {
                val key = LinkKey(spec.deviceMajor, spec.deviceMinor, spec.inode)
                val previous = links.put(key, type)
                if (previous != null && previous != type) {
                    throw ArchiveFormatException("cpio: conflicting hard-link file types", entryName = spec.name)
                }
            }
            total += if (dialect == Dialect.ODC) 77L + name.size - 112 + spec.payload.size
            else align4(111L + name.size) - 112 + align4(spec.payload.size.toLong())
            checkedArraySize(total)
            prepared.add(Prepared(spec, name))
        }
        val out = ByteArrayBuilder(checkedArraySize(total))
        for (file in prepared) {
            val spec = file.spec
            writeRecord(out, dialect, file.name, spec.payload, longArrayOf(
                spec.inode, spec.mode.toLong(), spec.uid, spec.gid, spec.linkCount,
                spec.modificationTime, spec.payload.size.toLong(), spec.deviceMajor,
                spec.deviceMinor, spec.rdevMajor, spec.rdevMinor, file.name.size + 1L,
                if (dialect == Dialect.CRC) byteSum(spec.payload) else 0,
            ))
        }
        out.append(trailer(dialect))
        return out.takeByteArray()
    }

    internal fun encodeName(name: String): ByteArray {
        if (name.isEmpty() || '\u0000' in name || name == "TRAILER!!!") {
            throw ArchiveFormatException("cpio: invalid or reserved member name", entryName = name)
        }
        return try {
            name.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw ArchiveFormatException("cpio: filename is not valid Unicode", entryName = name, cause = error)
        }
    }

    private fun writeRecord(out: ByteArrayBuilder, dialect: Dialect, name: ByteArray, data: ByteArray, fields: LongArray) {
        out.append(recordHead(dialect, name, fields))
        out.append(data)
        if (dialect != Dialect.ODC) repeat(dataPadding(dialect, data.size.toLong())) { out.append(0) }
    }

    /** The trailer record, which ends every archive. */
    internal fun trailer(dialect: Dialect): ByteArray =
        recordHead(dialect, "TRAILER!!!".encodeToByteArray(), longArrayOf(0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 11, 0))

    /** Zero bytes after a body of [size] bytes, so the next record starts four-byte aligned in newc and crc. */
    internal fun dataPadding(dialect: Dialect, size: Long): Int = if (dialect == Dialect.ODC) 0 else ((4 - (size and 3)) and 3).toInt()

    /**
     * A record's header and NUL-terminated name, with newc's padding after it, for a record that
     * starts four-byte aligned. [fields] are in newc order: inode, mode, uid, gid, nlink, mtime,
     * size, dev major and minor, rdev major and minor, name size and check.
     */
    internal fun recordHead(dialect: Dialect, name: ByteArray, fields: LongArray): ByteArray {
        val out = ByteArrayBuilder(128 + name.size)
        if (dialect == Dialect.ODC) {
            writeOdc(out, name, fields)
            return out.takeByteArray()
        }
        val header = ByteArray(110)
        (if (dialect == Dialect.NEWC) "070701" else "070702").encodeToByteArray().copyInto(header)
        var at = 6
        for (field in fields) for (shift in 28 downTo 0 step 4) {
            header[at++] = "0123456789abcdef"[((field ushr shift) and 15).toInt()].code.toByte()
        }
        out.append(header)
        out.append(name)
        out.append(0)
        repeat((4 - (out.size and 3)) and 3) { out.append(0) }
        return out.takeByteArray()
    }

    /** [fields] in newc order: inode, mode, uid, gid, nlink, mtime, size, dev, rdev, name size. */
    private fun writeOdc(out: ByteArrayBuilder, name: ByteArray, fields: LongArray) {
        val nameText = name.decodeToString()
        fun octal(value: Long, width: Int, what: String) {
            if (value < 0 || value >= 1L shl (3 * width)) {
                throw ArchiveFormatException("cpio: $what $value does not fit an odc field", entryName = nameText)
            }
            val digits = value.toString(8)
            repeat(width - digits.length) { out.append('0'.code.toByte()) }
            out.append(digits.encodeToByteArray())
        }
        fun device(major: Long, minor: Long, what: String): Long {
            if (major > 255 || minor > 255) throw ArchiveFormatException("cpio: $what $major:$minor does not fit an odc field", entryName = nameText)
            return major * 256 + minor
        }
        out.append("070707".encodeToByteArray())
        octal(device(fields[7], fields[8], "device"), 6, "device")
        octal(fields[0], 6, "inode")
        octal(fields[1], 6, "mode")
        octal(fields[2], 6, "uid")
        octal(fields[3], 6, "gid")
        octal(fields[4], 6, "link count")
        octal(device(fields[9], fields[10], "rdev"), 6, "rdev")
        octal(fields[5], 11, "modification time")
        octal(fields[11], 6, "name size")
        octal(fields[6], 11, "size")
        out.append(name)
        out.append(0)
    }

    private fun byteSum(data: ByteArray): Long {
        var sum = 0L
        for (byte in data) sum += byte.toLong() and 255L
        return sum and 0xffffffffL
    }

    private fun align4(size: Long): Long = (size + 3) and -4L
}
