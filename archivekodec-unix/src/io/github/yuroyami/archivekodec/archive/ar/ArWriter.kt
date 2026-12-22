package io.github.yuroyami.archivekodec.archive.ar

import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.checkedArraySize
import io.github.yuroyami.archivekodec.util.le32
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.text.CharacterCodingException

/**
 * Writes ar archives, the container of `.a` libraries and `.deb` packages: 60-byte ASCII headers
 * and even-byte padding, with long names in a GNU `//` table or, with [NameStyle.BSD], inline as
 * BSD and macOS `ar` write them.
 *
 * ar holds regular files only, by basename: other types are refused, and so are empty and dot
 * names, slashes, backslashes, colons, ASCII controls and the reserved symbol-index names. The
 * spelling of an accepted name is preserved. It keeps the modification time in seconds (0 when
 * missing), the uid and gid (0) and the mode (0644). It drops the owner and group names, the
 * access, change and creation times, extended attributes, Windows attributes, the comment and the
 * method, which a strict writer refuses instead. A sparse file's holes are stored as zeros.
 *
 * With [ArWriteOptions.symbols] the archive starts with a symbol index: a GNU `/` member,
 * big-endian 32-bit offsets of the members' headers and the names, before the `//` table, as GNU
 * `ar` writes it; or, with [NameStyle.BSD], a `__.SYMDEF SORTED` member (`#1/20`) with
 * little-endian 32-bit ranlib entries sorted by name, as macOS `ranlib` writes it.
 *
 * Debian's member order and the contents of its control and data archives are the caller's
 * responsibility.
 */
public object ArWriter {
    /** How names that do not fit the 16-byte header field are stored. */
    public enum class NameStyle {
        /** GNU and System V: names end with `/`, and long names go to a `//` table. */
        GNU,
        /**
         * BSD and macOS: names up to 16 bytes without spaces fill the field, and longer ones
         * are written as `#1/length` with the name at the start of the member's data.
         */
        BSD,
    }

    /**
     * Write [entries] in memory and return the archive.
     *
     * @throws ArchiveFormatException for an invalid or reserved name, a type other than FILE, a time, id
     *   or size that does not fit its field, symbols of a member that is not there, data that ends
     *   before or runs past its size, or, when strict, metadata ar drops.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(entries: List<EntrySpec>, options: ArWriteOptions = ArWriteOptions.DEFAULT): ByteArray {
        checkedArraySize(8 + 60L * entries.size) // Before a list that cannot fit is walked.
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
    public fun write(entries: List<EntrySpec>, sink: ByteSink, options: ArWriteOptions = ArWriteOptions.DEFAULT): Long {
        val plan = Plan(entries, options)
        plan.writeTo(sink)
        return plan.size
    }

    /** A checked member: its [encoded] name and the numbers of its header. */
    internal class Member(val entry: EntrySpec, val encoded: ByteArray, val size: Long, val time: Long, val uid: Int, val gid: Int, val mode: Int) {
        /** Whether BSD `ar` stores the name at the start of the data. */
        val inlineName: Boolean = encoded.size > 16 || ' ' in entry.name || entry.name.startsWith("#1/")

        /** The stored bytes with an inline name in them, before padding. */
        val bsdSize: Long get() = size + if (inlineName) encoded.size else 0

        /** The BSD header and, when it is inline, the name. */
        fun bsdHead(): ByteArray =
            if (inlineName) header("#1/${encoded.size}".encodeToByteArray(), bsdSize) + encoded else header(encoded, size)

        fun header(field: ByteArray, stored: Long): ByteArray = header(field, stored, time, uid, gid, mode)
    }

    internal fun member(entry: EntrySpec, options: ArWriteOptions): Member {
        if (entry.type != EntryType.FILE) throw ArchiveFormatException("ar holds regular files only, not a ${entry.type}", entryName = entry.name)
        if (options.strict) {
            val dropped = listOfNotNull(
                "ownerName".takeIf { entry.ownerName != null }, "groupName".takeIf { entry.groupName != null },
                "lastAccessed".takeIf { entry.lastAccessed != null }, "statusChanged".takeIf { entry.statusChanged != null },
                "created".takeIf { entry.created != null }, "xattrs".takeIf { entry.xattrs.isNotEmpty() },
                "windowsAttributes".takeIf { entry.windowsAttributes != null }, "comment".takeIf { entry.comment != null },
                "method".takeIf { entry.method != null },
            )
            if (dropped.isNotEmpty()) {
                throw ArchiveFormatException("ar cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
            }
        }
        val size = entry.knownSize("ar")
        val time = entry.lastModified?.epochSeconds ?: 0
        val uid = entry.uid ?: 0
        val gid = entry.gid ?: 0
        fun fits(value: Long, max: Long, what: String) {
            if (value !in 0..max) throw ArchiveFormatException("ar: the $what $value does not fit its field, which ends at $max", entryName = entry.name)
        }
        fits(time, 999_999_999_999L, "modification time")
        fits(uid, 999_999, "uid")
        fits(gid, 999_999, "gid")
        val name = if (options.thin) encodeThinName(entry.name) else encodeName(entry.name)
        val member = Member(entry, name, size, time, uid.toInt(), gid.toInt(), 0x8000 or (entry.mode ?: 0x1A4))
        fits(member.bsdSize, 9_999_999_999L, "size")
        return member
    }

    /** The archive's parts: [start], the magic with any index and name table, then a head and the data of each member. */
    private class Plan(entries: List<EntrySpec>, private val options: ArWriteOptions) {
        private val members = entries.map { member(it, options) }
        private val heads: List<ByteArray>
        private val start: ByteArray
        val size: Long

        init {
            val symbols = memberSymbols()
            if (options.nameStyle == NameStyle.BSD) {
                heads = members.map { it.bsdHead() }
                start = bsdStart(symbols)
            } else {
                val table = ByteArrayBuilder(64)
                val offsets = HashMap<String, Int>()
                heads = members.map { member ->
                    val name = member.entry.name
                    val field = if (!options.thin && member.encoded.size <= 15 && ' ' !in name && name != "#1") {
                        member.encoded + byteArrayOf(47)
                    } else {
                        val at = offsets.getOrPut(name) {
                            table.size.also {
                                checkedArraySize(table.size.toLong() + member.encoded.size + 2)
                                table.append(member.encoded); table.append(47); table.append(10)
                            }
                        }
                        "/$at".encodeToByteArray()
                    }
                    member.header(field, member.size)
                }
                start = gnuStart(symbols, table.takeByteArray())
            }
            size = start.size + members.indices.sumOf { length(it) }
        }

        /** Each member's symbols; a name in several members gives them to the first. */
        private fun memberSymbols(): List<List<ByteArray>> {
            val left = HashMap(options.symbols)
            val found = members.map { member -> left.remove(member.entry.name).orEmpty().map { encodeSymbol(it) } }
            left.keys.firstOrNull()?.let { throw ArchiveFormatException("ar: symbols are given for '$it', which is no member", entryName = it) }
            return found
        }

        /** The bytes of member [index]: head, data and padding. */
        private fun length(index: Int): Long {
            if (options.thin) return heads[index].size.toLong()
            val bytes = heads[index].size + members[index].size
            return bytes + (bytes and 1)
        }

        /** The header offset of each member after [from] bytes, checked to fit the index's 32 bits. */
        private fun offsets(from: Long): LongArray {
            var at = from
            return LongArray(members.size) { index ->
                if (at > 0xFFFFFFFFL) throw ArchiveFormatException("ar: a member starts past 4 GiB, beyond the 32-bit symbol index", entryName = members[index].entry.name)
                at.also { at += length(index) }
            }
        }

        private fun gnuStart(symbols: List<List<ByteArray>>, table: ByteArray): ByteArray {
            val out = ByteArrayBuilder(128 + table.size)
            out.append((if (options.thin) "!<thin>\n" else "!<arch>\n").encodeToByteArray())
            val tableSize = if (table.isEmpty()) 0L else 60L + table.size + (table.size and 1)
            if (symbols.any { it.isNotEmpty() }) {
                // A count, the member offset of each symbol, then the names.
                val count = symbols.sumOf { it.size }
                val size = 4 + 4L * count + symbols.sumOf { list -> list.sumOf { it.size + 1L } }
                val offsets = offsets(8 + 60 + size + (size and 1) + tableSize)
                out.append(header("/".encodeToByteArray(), size, 0, 0, 0, 0))
                out.be32(count.toLong())
                for ((index, list) in symbols.withIndex()) repeat(list.size) { out.be32(offsets[index]) }
                for (list in symbols) for (symbol in list) { out.append(symbol); out.append(0) }
                if (size and 1 != 0L) out.append(10)
            }
            if (table.isNotEmpty()) {
                out.append(header("//".encodeToByteArray(), table.size.toLong(), 0, 0, 0, 0))
                out.append(table)
                if (table.size and 1 != 0) out.append(10)
            }
            return out.takeByteArray()
        }

        private fun bsdStart(symbols: List<List<ByteArray>>): ByteArray {
            val out = ByteArrayBuilder(128)
            out.append("!<arch>\n".encodeToByteArray())
            // __.SYMDEF SORTED: its name inline, then the ranlib array's size, the entries (string
            // offset, member header offset), the string table's size and the strings, little-endian.
            val sorted = symbols.flatMapIndexed { index, list -> list.map { it to index } }.sortedWith { a, b -> compareBytes(a.first, b.first) }
            if (sorted.isEmpty()) return out.takeByteArray()
            val strings = ByteArrayBuilder(64)
            val stringOffsets = sorted.map { (symbol, _) -> strings.size.also { strings.append(symbol); strings.append(0) } }
            while (strings.size % 4 != 0) strings.append(0)
            val size = SYMDEF_NAME.size + 4L + 8L * sorted.size + 4 + strings.size
            val offsets = offsets(8 + 60 + size)
            out.append(header("#1/${SYMDEF_NAME.size}".encodeToByteArray(), size, 0, 0, 0, 0x81A4))
            out.append(SYMDEF_NAME)
            out.le32(8L * sorted.size)
            for ((i, symbol) in sorted.withIndex()) {
                out.le32(stringOffsets[i].toLong())
                out.le32(offsets[symbol.second])
            }
            out.le32(strings.size.toLong())
            out.append(strings.takeByteArray())
            return out.takeByteArray()
        }

        fun writeTo(sink: ByteSink) {
            sink.write(start, 0, start.size)
            val buffer = ByteArray(64 * 1024)
            for ((index, member) in members.withIndex()) {
                val head = heads[index]
                sink.write(head, 0, head.size)
                if (options.thin) continue
                member.entry.copyData("ar", buffer, sink)
                if ((head.size + member.size) and 1 != 0L) sink.write(PADDING, 0, 1)
            }
        }
    }

    /** The newline after a member of odd size. */
    internal val PADDING = byteArrayOf(10)

    /** `__.SYMDEF SORTED` padded with NULs to 20 bytes, as macOS `ranlib` names its index. */
    private val SYMDEF_NAME = "__.SYMDEF SORTED".encodeToByteArray().copyOf(20)

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    private fun encodeSymbol(symbol: String): ByteArray = try {
        symbol.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (error: CharacterCodingException) {
        throw ArchiveFormatException("ar: a symbol is not valid Unicode", cause = error)
    }

    private fun ByteArrayBuilder.be32(value: Long) {
        append((value ushr 24).toByte()); append((value ushr 16).toByte()); append((value ushr 8).toByte()); append(value.toByte())
    }

    /** A thin archive's member path: relative, `/`-separated, without empty, `.` or `..` components. */
    private fun encodeThinName(name: String): ByteArray {
        if (name.isEmpty() || name.startsWith('/') || name.endsWith('/') || name.any { it == '\\' || it.code < 32 || it.code == 127 } ||
            name.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
            throw ArchiveFormatException("ar: a thin member must be a relative path without empty, . or .. components", entryName = name)
        }
        return try {
            name.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw ArchiveFormatException("ar: filename is not valid Unicode", entryName = name, cause = error)
        }
    }

    internal fun encodeName(name: String): ByteArray {
        if (name.isEmpty() || name == "." || name == ".." || name.any { it == '/' || it == '\\' || it == ':' || it.code < 32 || it.code == 127 }) {
            throw ArchiveFormatException("ar: expected a nonempty basename without paths or ASCII controls", entryName = name)
        }
        if (name in setOf("__.SYMDEF", "__.SYMDEF SORTED", "__.SYMDEF_64", "__.SYMDEF_64 SORTED")) {
            throw ArchiveFormatException("ar: reserved symbol-index name", entryName = name)
        }
        return try {
            name.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw ArchiveFormatException("ar: filename is not valid Unicode", entryName = name, cause = error)
        }
    }

    internal fun header(name: ByteArray, size: Long, time: Long, uid: Int, gid: Int, mode: Int): ByteArray {
        val bytes = ByteArray(60) { 32 }
        name.copyInto(bytes)
        time.toString().encodeToByteArray().copyInto(bytes, 16)
        uid.toString().encodeToByteArray().copyInto(bytes, 28)
        gid.toString().encodeToByteArray().copyInto(bytes, 34)
        mode.toString(8).encodeToByteArray().copyInto(bytes, 40)
        size.toString().encodeToByteArray().copyInto(bytes, 48)
        bytes[58] = 96
        bytes[59] = 10
        return bytes
    }
}
