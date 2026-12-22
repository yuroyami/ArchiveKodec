package io.github.yuroyami.archivekodec.archive.cpio

import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.checkedArraySize
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.text.CharacterCodingException

/**
 * Writes cpio archives in the `newc` and `crc` ASCII dialects, which initramfs uses, and in POSIX
 * `odc`. newc and crc write 110-byte headers, NUL-terminated UTF-8 names, four-byte alignment and
 * a final `TRAILER!!!` record; odc writes 76-byte octal headers without padding. No 512-byte block
 * padding is added, and nothing is compressed.
 *
 * It holds every type of entry: a directory without its trailing slash, a symbolic link with its
 * target as data. Entry number `n`, counted from 1, gets inode `n`; a hard link shares the inode of
 * the earlier member it names, the link count of the group is its size, and only the first member
 * carries the data. It keeps the mode, uid, gid and modification time in seconds; missing ones are
 * written as 0 and 0644 (0755 for a directory, 0777 for a symbolic link), so the same entries give
 * the same bytes. It drops the owner and group names, the access, change and creation times,
 * extended attributes, Windows attributes, the comment and the method, which a strict writer
 * refuses instead. A sparse file's holes are stored as zeros.
 *
 * Names are preserved, not sanitized for extraction. An embedded NUL, malformed Unicode and the
 * trailer's own name are refused.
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

    /**
     * Write [entries] in memory and return the archive.
     *
     * @throws ArchiveFormatException for an invalid name, a hard link to no earlier member, a time, id,
     *   device number or size that does not fit its field, data that ends before or runs past its
     *   size, or, when strict, metadata cpio drops.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(entries: List<EntrySpec>, options: CpioWriteOptions = CpioWriteOptions.DEFAULT): ByteArray {
        checkedArraySize(76L * entries.size) // Before a list that cannot fit is walked.
        val plan = Plan(entries, options)
        val out = ByteArrayBuilder(checkedArraySize(plan.size))
        plan.writeTo { bytes, offset, length -> out.append(bytes, offset, length) }
        return out.takeByteArray()
    }

    /**
     * Write [entries] to [sink], reading each entry's data as it goes, and return the archive's
     * size. Every entry is checked before a byte is written. Throws as the in-memory [write] does,
     * and for a failure of the data or the sink, which leaves the archive incomplete.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(entries: List<EntrySpec>, sink: ByteSink, options: CpioWriteOptions = CpioWriteOptions.DEFAULT): Long {
        val plan = Plan(entries, options)
        plan.writeTo(sink)
        return plan.size
    }

    /** A checked record: the header fields, in the order [recordHead] takes them, and a link's target. */
    internal class Member(val entry: EntrySpec, val name: ByteArray, val link: ByteArray?, val size: Long, val fields: LongArray)

    /** Check [entry], a link to [shared] or [shared] itself, as inode number [inode] with [links] names. */
    internal fun member(entry: EntrySpec, shared: EntrySpec, inode: Long, links: Long, options: CpioWriteOptions): Member {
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
        val type = when (shared.type) {
            EntryType.FILE -> 0x8000
            EntryType.DIRECTORY -> 0x4000
            EntryType.SYMBOLIC_LINK -> 0xA000
            EntryType.CHARACTER_DEVICE -> 0x2000
            EntryType.BLOCK_DEVICE -> 0x6000
            EntryType.FIFO -> 0x1000
            EntryType.SOCKET -> 0xC000
            EntryType.HARD_LINK -> error("a hard link resolves to another type")
        }
        // GNU cpio stores the target with every name of a symbolic link.
        val link = if (type == 0xA000) shared.linkTarget!!.encodeToByteArray() else null
        val size = link?.size?.toLong() ?: if (entry.type == EntryType.FILE) entry.knownSize("cpio") else 0L
        val permissions = entry.mode ?: shared.mode ?: when (type) {
            0x4000 -> 0x1ED
            0xA000 -> 0x1FF
            else -> 0x1A4
        }
        val name = encodeName(if (entry.type == EntryType.DIRECTORY) entry.name.trimEnd('/').ifEmpty { "." } else entry.name)
        val time = entry.lastModified?.epochSeconds ?: 0
        val fields = longArrayOf(
            inode, (type or permissions).toLong(), entry.uid ?: 0, entry.gid ?: 0, links, time, size,
            0, 0, shared.deviceMajor ?: 0, shared.deviceMinor ?: 0, name.size + 1L, 0,
        )
        // odc fields are narrower or, for the size and the time, wider; recordHead checks them.
        if (options.dialect != Dialect.ODC) fields.forEachIndexed { index, value ->
            if (value !in 0..0xFFFFFFFFL) {
                throw ArchiveFormatException("cpio: the ${FIELD_NAMES[index]} $value does not fit 32 bits", entryName = entry.name)
            }
        }
        return Member(entry, name, link, size, fields)
    }

    private val FIELD_NAMES = arrayOf(
        "inode", "mode", "uid", "gid", "link count", "modification time", "size",
        "device", "device", "device number", "device number", "name size", "check",
    )

    private class Plan(entries: List<EntrySpec>, options: CpioWriteOptions) {
        private val dialect = options.dialect
        private val members: List<Member>
        private val heads: List<ByteArray>
        private val trailer = trailer(dialect)
        val size: Long

        init {
            // The first member of each link group, followed through earlier links when it was listed:
            // a later member of the same name does not change it, and a link cannot name itself.
            val owners = IntArray(entries.size) { it }
            val links = LongArray(entries.size)
            val byName = HashMap<String, Int>()
            for ((index, entry) in entries.withIndex()) {
                if (entry.type == EntryType.HARD_LINK) {
                    val target = byName[entry.linkTarget!!.trimEnd('/')]
                        ?: throw ArchiveFormatException("cpio: hard link to '${entry.linkTarget}', which no earlier member names", entryName = entry.name)
                    owners[index] = owners[target]
                }
                links[owners[index]]++
                byName[entry.name.trimEnd('/')] = index
            }
            members = entries.mapIndexed { index, entry ->
                val owner = owners[index]
                member(entry, entries[owner], owner + 1L, links[owner], options)
            }
            heads = members.map { recordHead(dialect, it.name, it.fields) }
            size = trailer.size + members.indices.sumOf { heads[it].size + members[it].size + dataPadding(dialect, members[it].size) }
        }

        fun writeTo(sink: ByteSink) {
            val buffer = ByteArray(64 * 1024)
            for ((index, member) in members.withIndex()) {
                if (dialect == Dialect.CRC) {
                    // The header holds the sum of the data, so the data is read first.
                    val data = member.link ?: member.entry.readData("cpio")
                    member.fields[12] = byteSum(data)
                    val head = recordHead(dialect, member.name, member.fields)
                    sink.write(head, 0, head.size)
                    sink.write(data, 0, data.size)
                } else {
                    sink.write(heads[index], 0, heads[index].size)
                    writeData(member, buffer, sink)
                }
                pad(dialect, member.size, sink)
            }
            sink.write(trailer, 0, trailer.size)
        }
    }

    internal fun writeData(member: Member, buffer: ByteArray, sink: ByteSink) {
        if (member.link != null) sink.write(member.link, 0, member.link.size)
        else if (member.entry.type == EntryType.FILE) member.entry.copyData("cpio", buffer, sink)
    }

    internal fun pad(dialect: Dialect, size: Long, sink: ByteSink) {
        val padding = dataPadding(dialect, size)
        if (padding > 0) sink.write(ByteArray(padding), 0, padding)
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
}
