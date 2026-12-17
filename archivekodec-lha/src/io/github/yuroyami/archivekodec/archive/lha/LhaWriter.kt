package io.github.yuroyami.archivekodec.archive.lha

import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.DosTime
import io.github.yuroyami.archivekodec.util.describeName
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * LHA writer, for `.lzh` archives as LHa for UNIX writes them: one header per member, its data,
 * and a zero byte at the end. [LhaReader], Lhasa's `lha` and bsdtar read them.
 *
 * Headers are level 2 by default, or level 0 or 1 ([Options.headerLevel]), with OS type `U` and
 * the Unix extensions: the mode, uid and gid, owner and group names (levels 1 and 2) and the
 * modification time. Member data is coded with [Options.method] or the entry's own
 * [EntrySpec.method]: `-lh5-` ([LH5], an 8 KiB window; the default, as `lha` uses), `-lh6-`
 * ([LH6], 32 KiB), `-lh7-` ([LH7], 64 KiB) or `-lh0-` ([CodecId.STORE]); as `lha` does, a member
 * the method does not shrink is stored. Each member carries the CRC-16 of its data, and a level 2
 * header its own.
 *
 * Kept: files, directories (`-lhd-`) and symbolic links (`-lhd-` named `name|target`, as `lha`
 * writes them); the mode (0644, 0755 and 0777 when none is given), the uid and gid up to 65535,
 * the owner and group names, and the modification time to the second within 1970 to 2106 (and
 * the DOS time of a level 0 or 1 header, in UTC). Dropped, and refused when
 * [ArchiveWriteOptions.strict]: the access, change and creation times, a uid or gid above 65535
 * or a time outside that range, Windows attributes, extended attributes, comments, the archive
 * comment, and at level 0 the owner and group names. LHA has no hard links, devices, FIFOs or
 * sockets, so those are refused, as are names `lha` would read back differently.
 *
 * A member's header gives its compressed size, so each member is read and coded in memory before
 * it is written: memory is the member's size, its coded size and the encoder's tables
 * (under 1 MiB), not the archive's.
 */
public object LhaWriter {
    /** `-lh5-`: an 8 KiB window, the method `lha` uses by default. */
    @JvmField public val LH5: CodecId = CodecId("lh5")

    /** `-lh6-`: a 32 KiB window. */
    @JvmField public val LH6: CodecId = CodecId("lh6")

    /** `-lh7-`: a 64 KiB window. */
    @JvmField public val LH7: CodecId = CodecId("lh7")

    /** The writer's settings: the method and the header level. */
    public class Options private constructor(builder: Builder) {
        /** The method of members that name none: [LH5] (the default), [LH6], [LH7] or [CodecId.STORE]. */
        public val method: CodecId = builder.method

        /** The header level: 2 (the default), 1 or 0. */
        public val headerLevel: Int = builder.headerLevel

        init {
            require(method in METHODS) { "LHA writes ${METHODS.keys.joinToString { it.name }}, not ${method.name}" }
            require(headerLevel in 0..2) { "LHA header levels are 0, 1 and 2, not $headerLevel" }
        }

        /** Mutable settings for [Options]. */
        public class Builder public constructor() {
            /** See [Options.method]. */
            public var method: CodecId = LH5

            /** See [Options.headerLevel]. */
            public var headerLevel: Int = 2

            internal constructor(options: Options) : this() {
                method = options.method
                headerLevel = options.headerLevel
            }

            /**
             * The settings as [Options].
             * @throws IllegalArgumentException for a method or header level LHA does not write.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Options = Options(this)
        }

        /**
         * A copy with [configure] applied.
         * @throws IllegalArgumentException for a method or header level LHA does not write.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): Options = Builder(this).apply(configure).build()

        override fun toString(): String = "LhaWriter.Options(method=$method, headerLevel=$headerLevel)"

        /** The defaults, and a factory with a builder action. */
        public companion object {
            /** `-lh5-` and level 2 headers, as `lha a` writes. */
            @JvmField public val DEFAULT: Options = Builder().build()

            /**
             * Configure settings, for example `LhaWriter.Options { method = LhaWriter.LH7 }`.
             * @throws IllegalArgumentException for a method or header level LHA does not write.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(configure: Builder.() -> Unit): Options = Builder().apply(configure).build()
        }
    }

    /**
     * Write [entries] as an LHA archive and return its bytes.
     *
     * @throws ArchiveFormatException for an invalid or repeated name, a name too long for the
     *   header level, a type LHA cannot hold, data that ends before or runs past its size, or,
     *   when strict, metadata LHA drops.
     * @throws ArchiveUnsupportedException for an entry method LHA has no encoder for.
     * @throws ArchiveSizeException for an archive above 2 GiB, which a ByteArray cannot hold.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, lhaOptions: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray {
        val out = ByteArrayBuilder(4096)
        writeEntries(entries, { b, o, n ->
            if (out.size.toLong() + n > Int.MAX_VALUE - 8) throw ArchiveSizeException("LHA: the archive is larger than 2 GiB")
            out.append(b, o, n)
        }, lhaOptions, options)
        return out.takeByteArray()
    }

    /**
     * Write [entries] as an LHA archive to [sink] and return its size.
     * @throws ArchiveFormatException as [writeEntries] throws it.
     * @throws ArchiveUnsupportedException as [writeEntries] throws it.
     * @throws ArchiveSizeException for a member above 2 GiB.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        entries: List<EntrySpec>, sink: ByteSink, lhaOptions: Options = Options.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): Long {
        if (options.strict && options.comment != null) throw ArchiveFormatException("LHA has no archive comment; strict writing refuses to drop it")
        val names = HashSet<String>()
        for (spec in entries) {
            check(spec, lhaOptions.headerLevel, options.strict)
            if (!names.add(spec.name.trimEnd('/'))) fail("\"${describeName(spec.name)}\" is written twice", spec.name)
        }
        val encoders = HashMap<CodecId, LhaEncoder>()
        var written = 0L
        for (spec in entries) {
            val member = Member(spec, lhaOptions, encoders)
            val header = member.header()
            sink.write(header, 0, header.size)
            sink.write(member.data, 0, member.data.size)
            written += header.size + member.data.size
        }
        sink.write(ByteArray(1), 0, 1)
        return written + 1
    }

    private fun check(spec: EntrySpec, level: Int, strict: Boolean) {
        when (spec.type) {
            EntryType.FILE, EntryType.DIRECTORY, EntryType.SYMBOLIC_LINK -> Unit
            else -> fail("LHA cannot hold a ${spec.type.name.lowercase().replace('_', ' ')}", spec.name)
        }
        spec.method?.let { if (it !in METHODS) throw ArchiveUnsupportedException("LHA: no encoder for ${it.name}; it writes ${METHODS.keys.joinToString { m -> m.name }}", entryName = spec.name) }
        val name = if (spec.type == EntryType.DIRECTORY) spec.name.removeSuffix("/") else spec.name
        val parts = name.split('/')
        if (name.startsWith('/') || parts.any { it.isEmpty() || it == "." || it == ".." } || name.any { it.code == 0 || it == '|' }) {
            fail("expected a relative path without empty, . or .. components, NUL or |", spec.name)
        }
        if (level < 2 && ('\\' in name || spec.linkTarget?.contains('\\') == true)) fail("a level $level header reads \\ as a separator", spec.name)
        if (spec.type == EntryType.SYMBOLIC_LINK && spec.linkTarget!!.any { it.code == 0 }) fail("the link target holds NUL", spec.name)
        if (!strict) return
        val time = spec.lastModified?.epochSeconds
        val dropped = listOfNotNull(
            "lastAccessed".takeIf { spec.lastAccessed != null }, "statusChanged".takeIf { spec.statusChanged != null },
            "created".takeIf { spec.created != null }, "windowsAttributes".takeIf { spec.windowsAttributes != null },
            "xattrs".takeIf { spec.xattrs.isNotEmpty() }, "comment".takeIf { spec.comment != null },
            "uid".takeIf { (spec.uid ?: 0) > 0xFFFF }, "gid".takeIf { (spec.gid ?: 0) > 0xFFFF },
            "lastModified".takeIf { time != null && time !in 0..0xFFFFFFFFL },
            "ownerName".takeIf { level == 0 && spec.ownerName != null }, "groupName".takeIf { level == 0 && spec.groupName != null },
        )
        if (dropped.isNotEmpty()) {
            throw ArchiveFormatException("LHA cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = spec.name)
        }
    }

    private class Member(val spec: EntrySpec, options: Options, encoders: HashMap<CodecId, LhaEncoder>) {
        val level = options.headerLevel
        var method = "-lhd-"
        var data = ByteArray(0)
        var size = 0L
        var crc = 0

        init {
            if (spec.type == EntryType.FILE) {
                val raw = read(spec)
                size = raw.size.toLong()
                crc = LhaCrc16.update(0, raw, 0, raw.size)
                val id = spec.method ?: options.method
                val bits = METHODS.getValue(id)
                data = raw
                method = "-lh0-"
                if (bits > 0 && raw.isNotEmpty()) {
                    val coded = encoders.getOrPut(id) { LhaEncoder(bits) }.encode(raw)
                    if (coded.size < raw.size) {
                        data = coded
                        method = "-lh${id.name.last()}-"
                    }
                }
            }
        }

        private fun read(spec: EntrySpec): ByteArray {
            if (spec.size > Int.MAX_VALUE - 8) throw ArchiveSizeException("LHA: '${spec.name}' is larger than 2 GiB, which the writer codes in memory", entryName = spec.name)
            val bytes = ByteArray(spec.size.toInt())
            val source = spec.openData()
            var filled = 0
            while (filled < bytes.size) {
                val n = source.read(bytes, filled, bytes.size - filled)
                if (n < 0) fail("'${spec.name}' ended after $filled of ${spec.size} bytes", spec.name)
                FailStop.checkRead(n, bytes.size - filled, "LHA", spec.name)
                filled += n
            }
            if (source.read(ByteArray(1), 0, 1) >= 0) fail("'${spec.name}' has more data than its size ${spec.size}", spec.name)
            return bytes
        }

        /** The directory part (with a trailing separator, or empty) and the file name, split at the last `/` as `lha` splits them. */
        private fun split(): Pair<ByteArray, ByteArray> {
            val full = when (spec.type) {
                EntryType.DIRECTORY -> spec.name.removeSuffix("/") + "/"
                EntryType.SYMBOLIC_LINK -> spec.name + "|" + spec.linkTarget
                else -> spec.name
            }.encodeToByteArray()
            val slash = full.lastIndexOf('/'.code.toByte())
            return full.copyOfRange(0, slash + 1) to full.copyOfRange(slash + 1, full.size)
        }

        private val mode: Int get() = (spec.mode ?: if (spec.type == EntryType.FILE) 0x1A4 else if (spec.type == EntryType.DIRECTORY) 0x1ED else 0x1FF) or when (spec.type) {
            EntryType.DIRECTORY -> 0x4000
            EntryType.SYMBOLIC_LINK -> 0xA000
            else -> 0x8000
        }

        private val time: Long get() = spec.lastModified?.epochSeconds?.takeIf { it in 0..0xFFFFFFFFL } ?: 0L
        private val uid: Int? get() = spec.uid?.takeIf { it <= 0xFFFF }?.toInt()
        private val gid: Int? get() = spec.gid?.takeIf { it <= 0xFFFF }?.toInt()

        fun header(): ByteArray = when (level) {
            0 -> level0()
            1 -> level1()
            else -> level2()
        }

        private fun ByteArrayBuilder.u16(v: Int) { append(v.toByte()); append((v ushr 8).toByte()) }
        private fun ByteArrayBuilder.u32(v: Long) { u16((v and 0xFFFF).toInt()); u16((v ushr 16 and 0xFFFF).toInt()) }

        /** Method, sizes and time: bytes 2 to 18 of every level. */
        private fun ByteArrayBuilder.common(compressed: Long, stamp: Long) {
            append(method.encodeToByteArray())
            u32(compressed)
            u32(this@Member.size)
            u32(stamp)
        }

        private fun dosTime(): Long = DosTime.fromEpochSeconds(time).toLong() and 0xFFFFFFFFL

        private fun level0(): ByteArray {
            val (dir, file) = split()
            val name = dir + file
            if (22 + name.size + 12 > 255) fail("the name is ${name.size} bytes, more than a level 0 header's 221", spec.name)
            val h = ByteArrayBuilder(64)
            h.u16(0)
            h.common(data.size.toLong(), dosTime())
            h.append(0x20)
            h.append(0)
            h.append(name.size.toByte())
            h.append(name)
            h.u16(crc)
            // The Unix extension: OS 'U', a zero, the time, the mode, uid and gid.
            h.append('U'.code.toByte())
            h.append(0)
            h.u32(time)
            h.u16(mode)
            h.u16(uid ?: 0)
            h.u16(gid ?: 0)
            return checksummed(h.takeByteArray())
        }

        private fun level1(): ByteArray {
            val (dir, file) = split()
            if (25 + file.size > 255) fail("the name is ${file.size} bytes, more than a level 1 header's 230", spec.name)
            val ext = extended(dir, null, timestamp = true)
            val h = ByteArrayBuilder(64)
            h.u16(0)
            h.common(data.size.toLong() + ext.size - 2, dosTime())
            h.append(0x20)
            h.append(1)
            h.append(file.size.toByte())
            h.append(file)
            h.u16(crc)
            h.append('U'.code.toByte())
            // The base header ends with the first extended header's size; the rest follow it.
            h.append(ext, 0, 2)
            return checksummed(h.takeByteArray()) + ext.copyOfRange(2, ext.size)
        }

        private fun level2(): ByteArray {
            val (dir, file) = split()
            val ext = extended(dir, file, timestamp = false)
            val h = ByteArrayBuilder(64)
            h.u16(0)
            h.common(data.size.toLong(), time)
            h.append(0x20)
            h.append(2)
            h.u16(0)
            h.append('U'.code.toByte())
            h.append(ext)
            // A header length with a zero low byte would read as the end of the archive: pad it, as lha does.
            if (h.size and 0xFF == 0) h.append(0)
            val header = h.takeByteArray()
            if (header.size > 0xFFFF) fail("the level 2 header is ${header.size} bytes, more than 65535", spec.name)
            header[0] = header.size.toByte()
            header[1] = (header.size ushr 8).toByte()
            header[21] = crc.toByte()
            header[22] = (crc ushr 8).toByte()
            val sum = LhaCrc16.update(0, header, 0, header.size)
            // The common header, first, holds the header's CRC-16, computed with it zero.
            header[27] = sum.toByte()
            header[28] = (sum ushr 8).toByte()
            return header
        }

        /** Level 0 and 1: the length and the checksum of the bytes after the first two. */
        private fun checksummed(header: ByteArray): ByteArray {
            header[0] = (header.size - 2).toByte()
            var sum = 0
            for (i in 2 until header.size) sum += header[i].toInt() and 0xFF
            header[1] = sum.toByte()
            return header
        }

        /**
         * The extended headers, each `[size][type][data]` with the size counting its own two bytes,
         * then a zero size: for level 2 the common header first, then the name and directory,
         * the Unix mode, ids and names, and for level 1 the time.
         */
        private fun extended(dir: ByteArray, file: ByteArray?, timestamp: Boolean): ByteArray {
            val e = ByteArrayBuilder(64)
            fun record(type: Int, body: ByteArray) {
                if (body.size + 3 > 0xFFFF) fail("an extended header is more than 65535 bytes", spec.name)
                e.u16(body.size + 3)
                e.append(type.toByte())
                e.append(body)
            }
            if (file != null) record(0x00, ByteArray(2))
            if (file != null && file.isNotEmpty()) record(0x01, file)
            if (dir.isNotEmpty()) record(0x02, ByteArray(dir.size) { i -> if (dir[i] == '/'.code.toByte()) 0xFF.toByte() else dir[i] })
            record(0x50, byteArrayOf(mode.toByte(), (mode ushr 8).toByte()))
            if (uid != null || gid != null) {
                val g = gid ?: 0
                val u = uid ?: 0
                record(0x51, byteArrayOf(g.toByte(), (g ushr 8).toByte(), u.toByte(), (u ushr 8).toByte()))
            }
            if (level > 0) {
                spec.groupName?.let { record(0x52, it.encodeToByteArray()) }
                spec.ownerName?.let { record(0x53, it.encodeToByteArray()) }
            }
            if (timestamp) record(0x54, ByteArray(4).also { b -> for (i in 0..3) b[i] = (time ushr (8 * i)).toByte() })
            e.u16(0)
            return e.takeByteArray()
        }
    }

    /** The methods and their window bits, 0 for stored. */
    private val METHODS = mapOf(CodecId.STORE to 0, LH5 to 13, LH6 to 15, LH7 to 16)

    private fun fail(message: String, name: String): Nothing = throw ArchiveFormatException("LHA: $message", entryName = name)
}
