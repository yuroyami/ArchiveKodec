package io.github.yuroyami.archivekodec.archive.ar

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
 * Buffered ar writer for ordinary `.a` and `.deb` member containers. Writes 60-byte ASCII
 * headers and even-byte padding, with long names in a GNU `//` table or, with
 * [NameStyle.BSD], inline as BSD and macOS `ar` write them.
 * Names are UTF-8 basenames: no empty/dot names, slashes, backslashes, colons,
 * ASCII controls or reserved symbol-index names. Accepted spelling is preserved.
 * The complete archive must fit in one ByteArray.
 *
 * Metadata defaults are reproducible: Unix time zero, uid/gid zero and mode 0100644.
 *
 * A symbol index is written when any member lists [FileSpec.symbols] (the caller names them,
 * since reading object files is out of scope): a GNU `/` member, big-endian 32-bit offsets of
 * the members' headers and the names, before the `//` table, as GNU `ar` writes it; or, with
 * [NameStyle.BSD], a `__.SYMDEF SORTED` member (`#1/20`) with little-endian 32-bit ranlib
 * entries sorted by name, as macOS `ranlib` writes it. [writeThin] writes a GNU thin archive.
 * Debian member ordering and the contents of control/data archives are the caller's
 * responsibility.
 * This object has no mutable state. File descriptions own their payload snapshots.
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

    /** Immutable member settings and an owned payload snapshot. */
    public class FileSpec private constructor(builder: Builder) {
        /** Exact UTF-8 basename, validated by [write]. */
        public val name: String = builder.name
        /** Independent payload copy; changing it cannot modify this description. */
        public val data: ByteArray get() = content.copyOf()
        /** Seconds since the Unix epoch, represented by a 12-character decimal field. */
        public val modificationTime: Long = builder.modificationTime
        /** Numeric owner ID, represented by a six-character decimal field. */
        public val uid: Int = builder.uid
        /** Numeric group ID, represented by a six-character decimal field. */
        public val gid: Int = builder.gid
        /** Unix mode bits, represented by an eight-character octal field. */
        public val mode: Int = builder.mode

        /**
         * The symbols this member defines, for the archive's symbol index, in order; empty for
         * none. An archive gets an index when any member lists symbols.
         */
        public val symbols: List<String> = builder.symbols.toList()

        init {
            require(modificationTime in 0..999_999_999_999L) { "ar: modificationTime must fit 12 decimal digits" }
            require(uid in 0..999_999 && gid in 0..999_999) { "ar: uid and gid must fit six decimal digits" }
            require(mode in 0..0xFFFFFF) { "ar: mode must fit eight octal digits" }
            require(symbols.all { it.isNotEmpty() && '\u0000' !in it }) { "ar: a symbol is empty or contains NUL" }
        }

        private val content: ByteArray = builder.data.copyOf()

        @get:JvmSynthetic
        public val payload: ByteArray get() = content

        /** Snapshot [data] with reproducible default metadata. */
        @Throws(IllegalArgumentException::class)
        public constructor(name: String, data: ByteArray) : this(Builder(name, data))

        /** Mutable single-thread settings; [build] takes an independent snapshot. */
        public class Builder public constructor(
            /** Exact member basename; [write] validates its spelling. */
            public var name: String,
            /** Mutable bytes copied by [build]. */
            public var data: ByteArray,
        ) {
            /** Unix timestamp in seconds, from zero through 999999999999; default zero. */
            public var modificationTime: Long = 0
            /** Owner ID, from zero through 999999; default zero. */
            public var uid: Int = 0
            /** Group ID, from zero through 999999; default zero. */
            public var gid: Int = 0
            /** Mode bits, from zero through octal 77777777; default octal 0100644. */
            public var mode: Int = 0x81A4
            /** Symbols for the index; default none. Each must be nonempty and without NUL. */
            public var symbols: List<String> = emptyList()

            internal constructor(source: FileSpec) : this(source.name, source.content.copyOf()) {
                modificationTime = source.modificationTime
                uid = source.uid
                gid = source.gid
                mode = source.mode
                symbols = source.symbols
            }

            /**
             * Snapshot settings and payload.
             * @throws IllegalArgumentException if numeric metadata cannot fit its header field.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): FileSpec = FileSpec(this)
        }

        /**
         * Configure an independent copy, including independently mutable payload bytes.
         * @throws IllegalArgumentException if numeric metadata cannot fit its header field.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): FileSpec = Builder(this).apply(configure).build()

        /** Compare names, numeric metadata and payload contents. */
        override fun equals(other: Any?): Boolean = this === other || other is FileSpec &&
            name == other.name && modificationTime == other.modificationTime && uid == other.uid &&
            gid == other.gid && mode == other.mode && content.contentEquals(other.content) && symbols == other.symbols

        /** Hash names, numeric metadata and payload contents. */
        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + modificationTime.hashCode()
            result = 31 * result + uid
            result = 31 * result + gid
            result = 31 * result + mode
            result = 31 * result + symbols.hashCode()
            return 31 * result + content.contentHashCode()
        }

        /** Bounded description of sizes and metadata, without dumping names or payloads. */
        override fun toString(): String = "FileSpec(nameLength=${name.length}, bytes=${content.size}, " +
            "modificationTime=$modificationTime, uid=$uid, gid=$gid, mode=${mode.toString(8)}" +
            (if (symbols.isEmpty()) ")" else ", symbols=${symbols.size})")

        /** Construct member settings with a builder action. */
        public companion object {
            /**
             * Configure metadata before taking a snapshot, for example `FileSpec("x", bytes) { uid = 1000 }`.
             * @throws IllegalArgumentException if numeric metadata cannot fit its header field.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(name: String, data: ByteArray, configure: Builder.() -> Unit): FileSpec =
                Builder(name, data).apply(configure).build()
        }
    }

    private class Prepared(val spec: FileSpec, val field: ByteArray)

    /**
     * Assemble members in the supplied order, preserving duplicate names.
     * Validates every name and the complete size before allocating archive storage.
     * Empty input produces the eight-byte ar magic alone. No compression is applied.
     *
     * @throws ArchiveFormatException for an invalid or reserved basename or malformed Unicode.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>): ByteArray = write(files, NameStyle.GNU)

    /**
     * Assemble members as [write] does, storing names in [style].
     *
     * @throws ArchiveFormatException for an invalid or reserved basename or malformed Unicode.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>, style: NameStyle): ByteArray =
        if (style == NameStyle.BSD) writeBsd(files) else writeGnu(files, thin = false)

    /**
     * Write a GNU thin archive (`!<thin>`): member headers that name files outside the archive,
     * every name in the `//` table, and no member data; each header's size is its [FileSpec.data]
     * size, the file's size. Names are relative paths, `/`-separated, without `.` or `..`
     * components; a symbol index is written as [write] writes it.
     *
     * @throws ArchiveFormatException for an invalid path or malformed Unicode.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun writeThin(files: List<FileSpec>): ByteArray = writeGnu(files, thin = true)

    /**
     * Write [entries] as members, storing names in [style]. ar holds regular files only, by
     * basename, with their modification time in seconds, uid, gid and mode; data given as a
     * source is read whole. Other types are refused. It drops the owner and group names, the
     * access, change and creation times, extended attributes, Windows attributes, the comment and
     * the method, which a strict writer refuses instead; a sparse file's holes are stored as zeros.
     *
     * @throws ArchiveFormatException for an invalid name, a type other than FILE, data that ends
     *   before or runs past its size, or, when strict, metadata ar drops.
     * @throws IllegalArgumentException for a time, uid, gid or mode that does not fit its field.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, style: NameStyle = NameStyle.GNU, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray =
        write(entries.map { fileSpec(it, options.strict) }, style)

    private fun fileSpec(entry: EntrySpec, strict: Boolean): FileSpec {
        if (entry.type != EntryType.FILE) throw ArchiveFormatException("ar holds regular files only, not a ${entry.type}", entryName = entry.name)
        if (strict) {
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
        val data = entry.data ?: run {
            val size = checkedArraySize(entry.size)
            val bytes = ByteArray(size)
            val source = entry.openData()
            var at = 0
            while (at < size) {
                val n = source.read(bytes, at, size - at)
                if (n < 0) throw ArchiveFormatException("ar: '${entry.name}' ended after $at of $size bytes", entryName = entry.name)
                FailStop.checkRead(n, size - at, "ar", entry.name)
                at += n
            }
            if (source.read(ByteArray(1), 0, 1) >= 0) throw ArchiveFormatException("ar: '${entry.name}' has more data than its size $size", entryName = entry.name)
            bytes
        }
        return FileSpec(entry.name, data) {
            modificationTime = entry.lastModified?.epochSeconds ?: 0
            uid = (entry.uid ?: 0).let { require(it <= 999_999) { "ar: uid and gid must fit six decimal digits" }; it.toInt() }
            gid = (entry.gid ?: 0).let { require(it <= 999_999) { "ar: uid and gid must fit six decimal digits" }; it.toInt() }
            mode = 0x8000 or (entry.mode ?: 0x1A4)
        }
    }

    private fun writeGnu(files: List<FileSpec>, thin: Boolean): ByteArray {
        var total = 8L + 60L * files.size
        checkedArraySize(total) // Reject impossible synthetic lists before reading their elements.
        val prepared = ArrayList<Prepared>()
        val tableNames = LinkedHashMap<String, Pair<Int, ByteArray>>()
        var tableSize = 0
        for (spec in files) {
            val name = if (thin) encodeThinName(spec.name) else encodeName(spec.name)
            val field = if (!thin && name.size <= 15 && ' ' !in spec.name && spec.name != "#1") {
                name + byteArrayOf(47)
            } else {
                val entry = tableNames[spec.name] ?: (tableSize to name).also {
                    tableSize = checkedArraySize(tableSize.toLong() + name.size + 2)
                    tableNames[spec.name] = it
                }
                "/${entry.first}".encodeToByteArray()
            }
            if (!thin) total += spec.payload.size.toLong() + (spec.payload.size and 1)
            checkedArraySize(total + if (tableSize > 0) 60L + tableSize + (tableSize and 1) else 0)
            prepared.add(Prepared(spec, field))
        }
        if (tableSize > 0) total += 60L + tableSize + (tableSize and 1)
        // The index: a count, each symbol's member offset, then the names, all before the members.
        val symbolCount = files.sumOf { it.symbols.size }
        val names = ByteArrayBuilder(64)
        for (spec in files) for (symbol in spec.symbols) { names.append(encodeSymbol(symbol)); names.append(0) }
        val indexSize = if (symbolCount == 0) 0L else 4L + 4L * symbolCount + names.size
        if (symbolCount > 0) total += 60 + indexSize + (indexSize and 1)
        checkedArraySize(total)
        val out = ByteArrayBuilder(checkedArraySize(total))
        out.append((if (thin) "!<thin>\n" else "!<arch>\n").encodeToByteArray())
        if (symbolCount > 0) {
            var offset = 8L + 60 + indexSize + (indexSize and 1) + if (tableSize > 0) 60L + tableSize + (tableSize and 1) else 0L
            out.append(header("/".encodeToByteArray(), indexSize, 0, 0, 0, 0))
            out.be32(symbolCount.toLong())
            for (file in prepared) {
                if (offset > 0xFFFFFFFFL) throw ArchiveFormatException("ar: a member starts past 4 GiB, beyond the 32-bit symbol index", entryName = file.spec.name)
                repeat(file.spec.symbols.size) { out.be32(offset) }
                offset += 60 + if (thin) 0 else file.spec.payload.size + (file.spec.payload.size and 1)
            }
            out.append(names.takeByteArray())
            if (indexSize and 1 != 0L) out.append(10)
        }
        if (tableSize > 0) {
            out.append(header("//".encodeToByteArray(), tableSize.toLong(), 0, 0, 0, 0))
            for ((_, entry) in tableNames) {
                out.append(entry.second)
                out.append(47)
                out.append(10)
            }
            if (tableSize and 1 != 0) out.append(10)
        }
        for (file in prepared) {
            val spec = file.spec
            val field = file.field
            out.append(header(field, spec.payload.size.toLong(), spec.modificationTime, spec.uid, spec.gid, spec.mode))
            if (thin) continue
            out.append(spec.payload)
            if (spec.payload.size and 1 != 0) out.append(10)
        }
        return out.takeByteArray()
    }

    private fun writeBsd(files: List<FileSpec>): ByteArray {
        var total = 8L + 60L * files.size
        checkedArraySize(total)
        val prepared = ArrayList<Pair<FileSpec, ByteArray>>()
        for (spec in files) {
            val name = encodeName(spec.name)
            val inline = name.size > 16 || ' ' in spec.name || spec.name.startsWith("#1/")
            val stored = (if (inline) name.size.toLong() else 0L) + spec.payload.size
            total += stored + (stored and 1)
            checkedArraySize(total)
            prepared.add(spec to name)
        }
        // __.SYMDEF SORTED: its name inline, then the ranlib array's size, the entries (string
        // offset, member header offset), the string table's size and the strings, little-endian.
        val symbols = ArrayList<Pair<ByteArray, Int>>()
        for ((index, spec) in files.withIndex()) for (symbol in spec.symbols) symbols += encodeSymbol(symbol) to index
        val sorted = symbols.sortedWith { a, b -> compareBytes(a.first, b.first) }
        val strings = ByteArrayBuilder(64)
        val stringOffsets = IntArray(sorted.size)
        for ((i, symbol) in sorted.withIndex()) {
            stringOffsets[i] = strings.size
            strings.append(symbol.first)
            strings.append(0)
        }
        while (strings.size % 4 != 0) strings.append(0)
        val indexSize = if (sorted.isEmpty()) 0L else SYMDEF_NAME.size + 4L + 8L * sorted.size + 4 + strings.size
        if (indexSize > 0) total += 60 + indexSize
        checkedArraySize(total)
        val out = ByteArrayBuilder(checkedArraySize(total))
        out.append("!<arch>\n".encodeToByteArray())
        if (indexSize > 0) {
            val memberOffsets = LongArray(files.size)
            var offset = 8L + 60 + indexSize
            for ((index, pair) in prepared.withIndex()) {
                val (spec, name) = pair
                memberOffsets[index] = offset
                val inline = name.size > 16 || ' ' in spec.name || spec.name.startsWith("#1/")
                val stored = (if (inline) name.size.toLong() else 0L) + spec.payload.size
                offset += 60 + stored + (stored and 1)
            }
            out.append(header("#1/${SYMDEF_NAME.size}".encodeToByteArray(), indexSize, 0, 0, 0, 0x81A4))
            out.append(SYMDEF_NAME)
            out.le32(8L * sorted.size)
            for ((i, symbol) in sorted.withIndex()) {
                val member = memberOffsets[symbol.second]
                if (member > 0xFFFFFFFFL) throw ArchiveFormatException("ar: a member starts past 4 GiB, beyond the 32-bit symbol index", entryName = files[symbol.second].name)
                out.le32(stringOffsets[i].toLong())
                out.le32(member)
            }
            out.le32(strings.size.toLong())
            out.append(strings.takeByteArray())
        }
        for ((spec, name) in prepared) {
            val inline = name.size > 16 || ' ' in spec.name || spec.name.startsWith("#1/")
            val field = if (inline) "#1/${name.size}".encodeToByteArray() else name
            val size = (if (inline) name.size else 0) + spec.payload.size
            out.append(header(field, size.toLong(), spec.modificationTime, spec.uid, spec.gid, spec.mode))
            if (inline) out.append(name)
            out.append(spec.payload)
            if (size and 1 != 0) out.append(10)
        }
        return out.takeByteArray()
    }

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

    private fun ByteArrayBuilder.le32(value: Long) {
        append(value.toByte()); append((value ushr 8).toByte()); append((value ushr 16).toByte()); append((value ushr 24).toByte())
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
