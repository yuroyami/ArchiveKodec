package io.github.yuroyami.archivekodec.archive.iso

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSink
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.util.describeName
import io.github.yuroyami.archivekodec.wrapper.Zlib
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * ISO 9660 (ECMA-119) image writer, with Rock Ridge (RRIP 1.10 over SUSP 1.10), Joliet and El
 * Torito, as `xorriso -as mkisofs -R -J` and `genisoimage -R -J` write them.
 *
 * The image holds three directory trees over the same file data, each read by different
 * systems: the plain ISO 9660 tree with names of [Options.level] 1 (8.3), 2 or 3 (up to 30
 * characters) mapped to upper-case d-characters, made unique in each directory and sorted as
 * ECMA-119 orders them; with [Options.rockRidge], the same tree carries each entry's exact
 * name (`NM`), POSIX mode, link count, uid and gid (`PX`), times (`TF`), symbolic link target
 * (`SL`) and device numbers (`PN`), announced by `SP` and `ER` in the root, with long areas in
 * continuation areas (`CE`); and with [Options.joliet], a second tree of UTF-16 names of at
 * most 64 units, as Windows reads them.
 *
 * Device numbers that fit 8 bits each go in `PN`'s low word as an old 8:8 number, which Linux,
 * libarchive and libisofs read alike; larger ones as the major and minor words RRIP names, as
 * genisoimage writes them (Linux reads those; libarchive and xorriso take the words for a raw
 * `dev_t`).
 *
 * Files of 4 GiB or more are recorded in several extents (ISO level 3 only), each of
 * 4 GiB - 2048 bytes but the last. Hard links share their target's extent. A file whose method
 * is [CodecId.ZLIB], or every file when [Options.zisofs] is set, is stored as zisofs (version
 * 1, 32 KiB blocks, a Rock Ridge `ZF` entry), which Linux, libarchive and xorriso decompress
 * as they read; zisofs needs Rock Ridge and files below 3.75 GiB, and larger files are stored.
 * [Options.boot] adds an El Torito boot record, a boot catalog and a no-emulation boot entry
 * for one of the files, optionally patched with an isolinux boot information table.
 *
 * The layout is that of mkisofs: the system area, the volume descriptors, the boot catalog,
 * the path tables, the directories (each followed by its continuation areas) and then the file
 * data in the order given, so streaming readers (libarchive) meet every directory before any
 * data. Entries may come in any order; missing parent directories are added with mode 0755.
 * Output is a function of the entries and options alone (design/stage-6-symmetry.md, D4): no
 * clock is read; a missing time is [Options.time], and with none either the field is zero
 * ("not specified") and the Rock Ridge `TF` entry is left out. Directories nested deeper than
 * ECMA-119's eight levels are written in place, not relocated, as Linux, libarchive and xorriso
 * read them.
 *
 * Dropped, and refused by [ArchiveWriteOptions.strict] instead: the archive comment, and owner
 * and group names, extended attributes, comments and Windows attributes other than hidden
 * (written as the existence flag), always; without Rock Ridge also modes, ids, access, change and creation times,
 * symbolic links, devices, FIFOs and sockets (which are then left out), and names that neither
 * Joliet nor ISO 9660 names keep as given. Sockets need Rock Ridge.
 */
public object IsoWriter {
    /** The El Torito platform id of x86 PCs (BIOS). */
    public const val PLATFORM_X86: Int = 0x00

    /** The El Torito platform id of UEFI. */
    public const val PLATFORM_EFI: Int = 0xEF

    /**
     * An El Torito no-emulation boot entry for the file at [imagePath], an entry of the image.
     */
    public class Boot @JvmOverloads public constructor(
        /** The path of the boot image among the entries, for example `isolinux/isolinux.bin`. */
        public val imagePath: String,
        /** Where the boot catalog is listed in the tree, or null to leave it out of the tree. */
        public val catalogPath: String? = "boot.cat",
        /** The platform id of the validation entry: [PLATFORM_X86] or [PLATFORM_EFI]. */
        public val platform: Int = PLATFORM_X86,
        /** The 512-byte sectors the firmware loads, or null for the whole image (at most 65535). */
        public val loadSectors: Int? = null,
        /** Patch an isolinux boot information table into bytes 8 to 63 of the image, as `-boot-info-table`. */
        public val bootInfoTable: Boolean = false,
    ) {
        init {
            require(imagePath.isNotEmpty()) { "IsoWriter.Boot: the image path is empty" }
            require(catalogPath == null || catalogPath.isNotEmpty()) { "IsoWriter.Boot: the catalog path is empty" }
            require(platform in 0..255) { "IsoWriter.Boot: platform $platform is not a byte" }
            require(loadSectors == null || loadSectors in 1..0xFFFF) { "IsoWriter.Boot: loadSectors must be within 1..65535" }
        }

        override fun toString(): String = "IsoWriter.Boot(imagePath=\"${describeName(imagePath)}\", platform=$platform)"
    }

    /** Image settings; build with [Builder] or `IsoWriter.Options { ... }`. */
    public class Options private constructor(builder: Builder) {
        /** The ISO 9660 interchange level, 1 to 3: 8.3 names, 30-character names, and multi-extent files. */
        public val level: Int = builder.level

        /** Write Rock Ridge (POSIX names, modes, owners, times, links and devices); true by default. */
        public val rockRidge: Boolean = builder.rockRidge

        /** Write a Joliet tree (UTF-16 names); true by default. */
        public val joliet: Boolean = builder.joliet

        /** The volume identifier, at most 32 printable ASCII characters; `CDROM` by default. */
        public val volumeId: String = builder.volumeId

        /** The system identifier, or null for blanks. */
        public val systemId: String? = builder.systemId

        /** The volume set identifier, or null for blanks. */
        public val volumeSetId: String? = builder.volumeSetId

        /** The publisher identifier, or null for blanks. */
        public val publisherId: String? = builder.publisherId

        /** The data preparer identifier, or null for blanks. */
        public val preparerId: String? = builder.preparerId

        /** The application identifier, or null for blanks. */
        public val applicationId: String? = builder.applicationId

        /**
         * The volume's creation and modification time, also used for entries and added
         * directories that have no time; null leaves them "not specified".
         */
        public val time: ArchiveTime? = builder.time

        /** Store every file as zisofs unless its method says [CodecId.STORE]; false by default. */
        public val zisofs: Boolean = builder.zisofs

        /** The El Torito boot entry, or null for none. */
        public val boot: Boot? = builder.boot

        init {
            require(level in 1..3) { "IsoWriter.Options: level $level is not within 1..3" }
            require(volumeId.length <= 32 && volumeId.all { it in ' '..'~' }) { "IsoWriter.Options: the volume id must be at most 32 printable ASCII characters" }
            require(systemId == null || systemId.length <= 32 && systemId.all { it in ' '..'~' }) { "IsoWriter.Options: the system id must be at most 32 printable ASCII characters" }
            for (text in listOf(volumeSetId, publisherId, preparerId, applicationId)) {
                require(text == null || text.length <= 128 && text.all { it in ' '..'~' }) { "IsoWriter.Options: identifiers must be at most 128 printable ASCII characters" }
            }
        }

        /** Mutable settings; [build] takes a snapshot. */
        public class Builder public constructor() {
            /** See [Options.level]; initially 3. */
            public var level: Int = 3
            /** See [Options.rockRidge]; initially true. */
            public var rockRidge: Boolean = true
            /** See [Options.joliet]; initially true. */
            public var joliet: Boolean = true
            /** See [Options.volumeId]; initially `CDROM`. */
            public var volumeId: String = "CDROM"
            /** See [Options.systemId]. */
            public var systemId: String? = null
            /** See [Options.volumeSetId]. */
            public var volumeSetId: String? = null
            /** See [Options.publisherId]. */
            public var publisherId: String? = null
            /** See [Options.preparerId]. */
            public var preparerId: String? = null
            /** See [Options.applicationId]. */
            public var applicationId: String? = null
            /** See [Options.time]. */
            public var time: ArchiveTime? = null
            /** See [Options.zisofs]; initially false. */
            public var zisofs: Boolean = false
            /** See [Options.boot]. */
            public var boot: Boot? = null

            /**
             * Snapshot the settings.
             * @throws IllegalArgumentException for a level outside 1..3 or identifiers too long or not printable ASCII.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Options = Options(this)
        }

        override fun toString(): String = "IsoWriter.Options(level=$level, rockRidge=$rockRidge, joliet=$joliet, zisofs=$zisofs, boot=${boot != null})"

        /** The defaults and builder-based construction. */
        public companion object {
            /** Level 3, Rock Ridge and Joliet, volume `CDROM`, no times, no zisofs, no boot entry. */
            @JvmField
            public val DEFAULT: Options = Builder().build()

            /** Configure options, for example `IsoWriter.Options { level = 1; joliet = false }`. */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(configure: Builder.() -> Unit): Options = Builder().apply(configure).build()
        }
    }

    /**
     * Write [entries] as an image in memory (at most about 2 GiB); see the class description.
     * Data given as a [ByteSource] is read once.
     *
     * @throws ArchiveFormatException for an invalid or duplicate name, a path through a
     *   non-directory, a hard link to no file, a method other than store or zlib, a file of
     *   4 GiB or more below level 3, data that ends before or runs past its size, a boot image
     *   that is missing or too small, or, when strict, metadata the image drops.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the image cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, iso: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray {
        val sink = ByteArrayRandomAccessSink()
        writeEntries(entries, sink, iso, options)
        return sink.toByteArray()
    }

    /**
     * Write [entries] as an image to [sink] from offset 0, streaming each file's data into
     * place, and return the image size. The tables are planned before any byte is written and
     * written last; memory stays near one copy buffer (or zisofs block) plus the tables.
     *
     * @throws ArchiveException as the [ByteArray] overload, or as [sink] reports.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, sink: RandomAccessSink, iso: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): Long =
        IsoImage(entries, iso, options).write(sink)
}

/** One name in the image tree. */
private class Node(val name: String, val parent: Node?, val type: EntryType) {
    var spec: EntrySpec? = null
    val children = LinkedHashMap<String, Node>()
    /** For a hard link: the file whose data it shares. */
    var link: Node? = null
    var catalog = false
    var boot = false
    var index = -1

    // Names in each tree.
    var isoId = ByteArray(0)
    var jolietId = ByteArray(0)
    var nlink = 1

    // Directories, per tree.
    var isoChildren: List<Node> = emptyList()
    var jolietChildren: List<Node> = emptyList()
    var isoLba = 0L
    var isoSectors = 0L
    var jolietLba = 0L
    var jolietSectors = 0L
    var isoNumber = 0
    var jolietNumber = 0
    var dotSua: Sua? = null
    var dotDotSua: Sua? = null

    // Files.
    var zisofs = false
    var extentCount = 1
    var lba = 0L
    var stored = 0L

    /** The Rock Ridge area of this node's record(s) in its parent. */
    var sua: Sua? = null

    val isDirectory: Boolean get() = type == EntryType.DIRECTORY
    val data: Node get() = link ?: this
    val path: String get() = if (parent == null || parent.parent == null) name else "${parent.path}/$name"
}

/** A System Use area: entries in the record, then continuation areas, each chained by a `CE`. */
private class Sua(val inRecord: List<ByteArray>, val areas: List<List<ByteArray>>) {
    val recordBytes: Int = inRecord.sumOf { it.size } + if (areas.isEmpty()) 0 else CE_SIZE
    val areaLba = LongArray(areas.size)
    val areaOffset = IntArray(areas.size)
    fun areaBytes(i: Int): Int = areas[i].sumOf { it.size } + if (i + 1 < areas.size) CE_SIZE else 0

    companion object {
        const val CE_SIZE = 28
        val EMPTY = Sua(emptyList(), emptyList())
    }
}

private class IsoImage(private val specs: List<EntrySpec>, private val options: IsoWriter.Options, writeOptions: ArchiveWriteOptions) {
    private val strict = writeOptions.strict
    private val archiveComment = writeOptions.comment
    private val rockRidge = options.rockRidge
    private val joliet = options.joliet
    private val root = Node("", null, EntryType.DIRECTORY)
    private val files = ArrayList<Node>() // data owners, in entry order
    private val nodes = ArrayList<Node>() // every listed node but the root, in entry order
    private var bootNode: Node? = null
    private var catalogNode: Node? = null
    private var bootChecksum = 0L

    // Layout, in sectors.
    private var bootRecordLba = 0L
    private var jolietSvdLba = 0L
    private var catalogLba = 0L
    private var isoPathL = 0L
    private var isoPathM = 0L
    private var jolietPathL = 0L
    private var jolietPathM = 0L
    private var isoPathTable = ByteArray(0)
    private var isoPathTableM = ByteArray(0)
    private var jolietPathTable = ByteArray(0)
    private var jolietPathTableM = ByteArray(0)
    private var isoDirs: List<Node> = emptyList()
    private var jolietDirs: List<Node> = emptyList()
    private var cursor = 0L

    private fun fail(message: String, name: String? = null): Nothing = throw ArchiveFormatException("ISO 9660: $message", entryName = name)

    fun write(sink: RandomAccessSink): Long {
        plan()
        layout()
        val buffer = ByteArray(COPY_BUFFER)
        for (node in files) writeData(node, sink, buffer)
        val end = cursor
        writeTables(sink)
        // The image ends on a whole sector.
        if (sink.size < end * SECTOR) sink.write(end * SECTOR - 1, ByteArray(1))
        return end * SECTOR
    }

    // ---- Planning: the tree, names and what each entry keeps ----

    private fun plan() {
        if (strict && archiveComment != null) fail("an image has no archive comment; strict writing refuses to drop it")
        for ((index, spec) in specs.withIndex()) add(spec, index)
        // Hard links resolve once every name is in, through chains of links.
        for (node in nodes) if (node.type == EntryType.HARD_LINK) resolve(node)
        for (node in nodes) node.link?.let { it.nlink++ }
        for (node in nodes) node.link?.let { node.nlink = it.nlink }
        options.boot?.let { boot ->
            val image = lookup(boot.imagePath)?.data ?: fail("the boot image \"${describeName(boot.imagePath)}\" is not an entry")
            if (image.type != EntryType.FILE || image.catalog) fail("the boot image \"${describeName(boot.imagePath)}\" is not a file")
            if (boot.bootInfoTable && image.spec!!.size < 64) fail("a boot image with a boot information table needs at least 64 bytes", boot.imagePath)
            image.boot = true
            bootNode = image
            boot.catalogPath?.let { path ->
                val parts = split(path, false, path)
                val parent = directoryFor(parts, path)
                if (parts.last() in parent.children) fail("the boot catalog path \"${describeName(path)}\" is taken", path)
                val node = Node(parts.last(), parent, EntryType.FILE).apply { catalog = true; stored = SECTOR.toLong() }
                parent.children[node.name] = node
                catalogNode = node
            }
        }
        for (node in files) planData(node)
        for (node in nodes) node.link?.let { node.extentCount = it.extentCount }
        nameTree(root)
    }

    private fun resolve(start: Node): Node {
        // Walk the chain without recursion, so a long chain of links cannot exhaust the stack.
        val chain = ArrayList<Node>()
        var node = start
        while (node.type == EntryType.HARD_LINK && node.link == null) {
            if (chain.size > nodes.size) fail("hard links form a cycle", start.spec!!.name)
            chain += node
            val target = node.spec!!.linkTarget!!
            node = lookup(target) ?: fail("hard link target \"${describeName(target)}\" is not an entry", node.spec!!.name)
        }
        val file = node.link ?: node
        for (link in chain) {
            val target = link.spec!!.linkTarget!!
            if (file.type != EntryType.FILE || file.catalog) fail("hard link target \"${describeName(target)}\" is not a file", link.spec!!.name)
            link.link = file
        }
        return file
    }

    private fun lookup(path: String): Node? {
        var node = root
        for (part in path.trimEnd('/').split('/')) {
            if (part.isEmpty()) return null
            node = node.children[part] ?: return null
        }
        return if (node === root) null else node
    }

    private fun split(name: String, directory: Boolean, entryName: String): List<String> {
        if ('\u0000' in name) fail("the name contains NUL", entryName)
        if (name.startsWith('/')) fail("the name is absolute", entryName)
        val trimmed = if (name.endsWith('/')) {
            if (!directory) fail("a name ending in a slash must be a directory", entryName)
            name.dropLast(1)
        } else name
        val parts = trimmed.split('/')
        if (parts.size > MAX_DEPTH + 1) fail("the name nests more than $MAX_DEPTH directories deep, deeper than images are read", entryName)
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) fail("the name has an empty, \".\" or \"..\" component", entryName)
        for (part in parts) if (part.encodeToByteArray().decodeToString() != part) fail("the name is not valid Unicode", entryName)
        if (rockRidge && parts.any { it.length > RockRidge.MAX_TEXT }) fail("a name component is longer than ${RockRidge.MAX_TEXT} characters, more than images are read with", entryName)
        return parts
    }

    private fun directoryFor(parts: List<String>, entryName: String): Node {
        var node = root
        for (part in parts.dropLast(1)) {
            val next = node.children[part]
            node = when {
                next == null -> Node(part, node, EntryType.DIRECTORY).also { node.children[part] = it }
                next.isDirectory -> next
                else -> fail("\"${describeName(next.path)}\" is not a directory", entryName)
            }
        }
        return node
    }

    private fun add(spec: EntrySpec, index: Int) {
        val type = spec.type
        val name = spec.name
        checkDropped(spec)
        if (!rockRidge && type in POSIX_ONLY) {
            if (strict) fail("a ${type.name.lowercase().replace('_', ' ')} needs Rock Ridge; strict writing refuses to drop it", name)
            return
        }
        if (type == EntryType.SYMBOLIC_LINK && '\u0000' in spec.linkTarget!!) fail("the link target contains NUL", name)
        if (type == EntryType.SYMBOLIC_LINK && rockRidge && spec.linkTarget!!.length > RockRidge.MAX_TEXT) {
            fail("the link target is longer than ${RockRidge.MAX_TEXT} characters, more than images are read with", name)
        }
        val parts = split(name, type == EntryType.DIRECTORY, name)
        val parent = directoryFor(parts, name)
        val last = parts.last()
        val existing = parent.children[last]
        if (existing != null) {
            if (existing.isDirectory && existing.spec == null && type == EntryType.DIRECTORY) {
                existing.spec = spec
                existing.index = index
                nodes.add(existing)
                return
            }
            fail("\"${describeName(existing.path)}\" is written twice", name)
        }
        val node = Node(last, parent, type).apply { this.spec = spec; this.index = index }
        parent.children[last] = node
        nodes.add(node)
        if (type == EntryType.FILE) files.add(node)
    }

    private fun checkDropped(spec: EntrySpec) {
        val method = spec.method
        if (method != null && method != CodecId.STORE && method != CodecId.ZLIB) {
            fail("files are stored or zisofs (zlib), not ${method.name}", spec.name)
        }
        if (method == CodecId.ZLIB && !rockRidge) fail("zisofs needs Rock Ridge", spec.name)
        if (!strict) return
        val dropped = buildList {
            if (spec.ownerName != null || spec.groupName != null) add("owner names")
            if (spec.xattrs.isNotEmpty()) add("extended attributes")
            if (spec.comment != null) add("a comment")
            spec.windowsAttributes?.let { if (it and (HIDDEN or 0x10 or 0x80).inv() != 0) add("Windows attributes other than hidden") }
            if (!rockRidge) {
                if (spec.mode != null) add("a mode")
                if (spec.uid != null || spec.gid != null) add("owner ids")
                if (spec.lastAccessed != null || spec.statusChanged != null || spec.created != null) add("access, change and creation times")
            }
        }
        if (dropped.isNotEmpty()) fail("the image cannot store ${dropped.joinToString()}; strict writing refuses to drop them", spec.name)
    }

    private fun planData(node: Node) {
        val spec = node.spec!!
        val size = spec.size
        node.zisofs = rockRidge && !node.boot && size > 0 && when (spec.method) {
            CodecId.ZLIB -> {
                if (size > ZISOFS_MAX) fail("zisofs holds files below ${ZISOFS_MAX + 1} bytes, not $size", spec.name)
                true
            }
            CodecId.STORE -> false
            else -> options.zisofs && size <= ZISOFS_MAX
        }
        if (size > MAX_EXTENT) {
            if (options.level < 3) fail("a file of $size bytes needs several extents, which only ISO level 3 has", spec.name)
            node.extentCount = ((size + MULTI_EXTENT - 1) / MULTI_EXTENT).toInt()
        }
    }

    // ---- Names ----

    private fun nameTree(dir: Node) {
        val children = dir.children.values.toList()
        // ISO 9660 identifiers: d-characters, unique in the directory, in the order of the entries' names.
        val taken = HashSet<String>()
        for (child in children.sortedWith(compareBy(utf8Order) { it.name })) {
            val id = uniqueIso(child, taken)
            if (strict && !rockRidge && !joliet && child.name != id.substringBefore(';').removeSuffix(".")) {
                fail("the name \"${describeName(child.name)}\" becomes \"$id\" without Rock Ridge or Joliet; strict writing refuses to change it", child.spec?.name ?: child.path)
            }
            child.isoId = id.encodeToByteArray()
        }
        dir.isoChildren = children.sortedWith { a, b -> compareIso(a.isoId, b.isoId) }
        if (joliet) {
            val jolietTaken = HashSet<String>()
            for (child in children.sortedWith(compareBy(utf8Order) { it.name })) {
                val id = uniqueJoliet(child, jolietTaken)
                if (strict && !rockRidge && id != child.name) {
                    fail("the name \"${describeName(child.name)}\" becomes \"${describeName(id)}\" in Joliet; strict writing refuses to change it", child.spec?.name ?: child.path)
                }
                child.jolietId = ucs2(id + if (child.isDirectory) "" else ";1")
            }
            dir.jolietChildren = children.sortedWith { a, b -> compareBytes(a.jolietId, b.jolietId) }
        }
        for (child in children) if (child.isDirectory) nameTree(child)
    }

    private fun uniqueIso(node: Node, taken: MutableSet<String>): String {
        val level1 = options.level == 1
        val mapped = buildString { for (c in node.name) append(if (c in 'a'..'z') c - 32 else if (c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '.') c else '_') }
        val maxBase: Int
        var base: String
        var ext: String
        if (node.isDirectory) {
            base = mapped.replace('.', '_')
            ext = ""
            maxBase = if (level1) 8 else 31
        } else {
            val dot = mapped.lastIndexOf('.')
            base = (if (dot >= 0) mapped.substring(0, dot) else mapped).replace('.', '_')
            ext = if (dot >= 0) mapped.substring(dot + 1) else ""
            if (level1) {
                ext = ext.take(3)
                maxBase = 8
            } else {
                if (base.length + ext.length > 30) ext = ext.take(8)
                maxBase = 30 - ext.length
            }
        }
        if (base.isEmpty() && ext.isEmpty()) base = "_"
        fun form(b: String) = if (node.isDirectory) b else "$b.$ext;1"
        var id = form(base.take(maxBase))
        var counter = 0
        while (!taken.add(id.uppercase())) {
            val digits = counter.toString().padStart(3, '0')
            if (digits.length >= maxBase) fail("too many names in one directory map to \"$id\"", node.path)
            id = form(base.take(maxBase - digits.length) + digits)
            counter++
        }
        return id
    }

    private fun uniqueJoliet(node: Node, taken: MutableSet<String>): String {
        val cleaned = buildString { for (c in node.name) append(if (c < ' ' || c in "*/:;?\\") '_' else c) }
        var id = truncateUtf16(cleaned, JOLIET_MAX)
        var counter = 0
        while (!taken.add(id)) {
            val digits = counter.toString().padStart(3, '0')
            val dot = cleaned.lastIndexOf('.')
            val ext = if (!node.isDirectory && dot > 0 && cleaned.length - dot <= 8) cleaned.substring(dot) else ""
            val base = if (ext.isEmpty()) cleaned else cleaned.substring(0, dot)
            id = truncateUtf16(base, JOLIET_MAX - digits.length - ext.length) + digits + ext
            counter++
            if (counter > 1_000_000) fail("too many Joliet names map to \"${describeName(id)}\"", node.path)
        }
        return id
    }

    private fun truncateUtf16(text: String, max: Int): String {
        if (text.length <= max) return text
        var end = max
        if (end > 0 && text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end)
    }

    // ---- Layout ----

    private fun layout() {
        var lba = 16L + 1 // after the primary volume descriptor
        if (options.boot != null) bootRecordLba = lba++
        if (joliet) jolietSvdLba = lba++
        lba++ // terminator
        if (options.boot != null) catalogLba = lba++
        catalogNode?.lba = catalogLba

        // Directory numbers and path tables, breadth first.
        isoDirs = breadthFirst { it.isoChildren }
        if (isoDirs.size > 0xFFFF) fail("${isoDirs.size} directories pass the path table's 65535")
        isoDirs.forEachIndexed { i, dir -> dir.isoNumber = i + 1 }
        val isoTableSize = isoDirs.sumOf { pathRecordSize(if (it === root) 1 else it.isoId.size) }
        isoPathL = lba; lba += sectors(isoTableSize.toLong())
        isoPathM = lba; lba += sectors(isoTableSize.toLong())
        var jolietTableSize = 0
        if (joliet) {
            jolietDirs = breadthFirst { it.jolietChildren }
            jolietDirs.forEachIndexed { i, dir -> dir.jolietNumber = i + 1 }
            jolietTableSize = jolietDirs.sumOf { pathRecordSize(if (it === root) 1 else it.jolietId.size) }
            jolietPathL = lba; lba += sectors(jolietTableSize.toLong())
            jolietPathM = lba; lba += sectors(jolietTableSize.toLong())
        }

        // The primary tree: each directory's records, then its continuation areas.
        for (dir in isoDirs) {
            if (rockRidge) {
                dir.dotSua = fit(dotEntries(dir, dir === root), 1)
                dir.dotDotSua = fit(attributeEntries(dir.parent ?: dir, null), 1)
                for (child in dir.isoChildren) child.sua = fit(childEntries(child), child.isoId.size)
            }
            dir.isoLba = lba
            val records = ArrayList<Int>()
            records += recordLength(1, dir.dotSua)
            records += recordLength(1, dir.dotDotSua)
            for (child in dir.isoChildren) repeat(child.extentCount) { records += recordLength(child.isoId.size, child.sua) }
            dir.isoSectors = packedSectors(records)
            lba += dir.isoSectors
            // Continuation areas never cross a sector, as Linux requires.
            if (rockRidge) {
                var used = SECTOR
                var areaLba = lba - 1
                val suas = listOfNotNull(dir.dotSua, dir.dotDotSua) + dir.isoChildren.mapNotNull { it.sua }
                for (sua in suas) for (i in sua.areas.indices) {
                    val size = sua.areaBytes(i)
                    if (used + size > SECTOR) { areaLba++; used = 0 }
                    sua.areaLba[i] = areaLba
                    sua.areaOffset[i] = used
                    used += size
                }
                lba = areaLba + 1
            }
        }
        if (joliet) for (dir in jolietDirs) {
            dir.jolietLba = lba
            val records = ArrayList<Int>()
            records += 34; records += 34
            for (child in dir.jolietChildren) repeat(child.extentCount) { records += recordLength(child.jolietId.size, null) }
            dir.jolietSectors = packedSectors(records)
            lba += dir.jolietSectors
        }
        isoPathTable = pathTable(isoDirs, littleEndian = true, joliet = false)
        isoPathTableM = pathTable(isoDirs, littleEndian = false, joliet = false)
        check(isoPathTable.size == isoTableSize)
        if (joliet) {
            jolietPathTable = pathTable(jolietDirs, littleEndian = true, joliet = true)
            jolietPathTableM = pathTable(jolietDirs, littleEndian = false, joliet = true)
            check(jolietPathTable.size == jolietTableSize)
        }
        cursor = lba
    }

    private fun breadthFirst(children: (Node) -> List<Node>): List<Node> {
        val order = ArrayList<Node>()
        order.add(root)
        var i = 0
        while (i < order.size) {
            for (child in children(order[i])) if (child.isDirectory) order.add(child)
            i++
        }
        return order
    }

    private fun pathRecordSize(idLength: Int): Int = 8 + idLength + (idLength and 1)

    private fun pathTable(dirs: List<Node>, littleEndian: Boolean, joliet: Boolean): ByteArray {
        val ids = dirs.map { dir -> if (dir === root) byteArrayOf(0) else if (joliet) dir.jolietId else dir.isoId }
        val out = ByteArray(ids.sumOf { pathRecordSize(it.size) })
        var at = 0
        for ((i, dir) in dirs.withIndex()) {
            val id = ids[i]
            out[at] = id.size.toByte()
            val lba = if (joliet) dir.jolietLba else dir.isoLba
            val parent = (dir.parent ?: dir).let { if (joliet) it.jolietNumber else it.isoNumber }
            if (littleEndian) { le32(out, at + 2, lba); le16(out, at + 6, parent) } else { be32(out, at + 2, lba); be16(out, at + 6, parent) }
            id.copyInto(out, at + 8)
            at += pathRecordSize(id.size)
        }
        return out
    }

    private fun recordLength(idLength: Int, sua: Sua?): Int {
        val base = 33 + idLength + (if (idLength % 2 == 0) 1 else 0)
        val total = base + (sua?.recordBytes ?: 0)
        return total + (total and 1)
    }

    private fun packedSectors(records: List<Int>): Long {
        var sectors = 1L
        var used = 0
        for (length in records) {
            if (used + length > SECTOR) { sectors++; used = 0 }
            used += length
        }
        return sectors
    }

    /** Place [entries] in the record (with its identifier of [idLength]) and continuation areas. */
    private fun fit(entries: List<ByteArray>, idLength: Int): Sua {
        val room = 255 - (33 + idLength + (if (idLength % 2 == 0) 1 else 0)) - 1 // keep a byte for the even length
        if (entries.sumOf { it.size } <= room) return Sua(entries, emptyList())
        var used = 0
        var i = 0
        val inRecord = ArrayList<ByteArray>()
        while (i < entries.size && used + entries[i].size <= room - Sua.CE_SIZE) { used += entries[i].size; inRecord += entries[i++] }
        val areas = ArrayList<List<ByteArray>>()
        while (i < entries.size) {
            val area = ArrayList<ByteArray>()
            var size = 0
            val restSize = entries.subList(i, entries.size).sumOf { it.size }
            if (restSize <= SECTOR) {
                area.addAll(entries.subList(i, entries.size)); i = entries.size
            } else {
                while (i < entries.size && size + entries[i].size <= SECTOR - Sua.CE_SIZE) { size += entries[i].size; area += entries[i++] }
            }
            areas += area
        }
        return Sua(inRecord, areas)
    }

    // ---- Rock Ridge entries ----

    private fun dotEntries(dir: Node, isRoot: Boolean): List<ByteArray> {
        val entries = ArrayList<ByteArray>()
        if (isRoot) entries += byteArrayOf('S'.b, 'P'.b, 7, 1, 0xBE.toByte(), 0xEF.toByte(), 0)
        entries += attributeEntries(dir, null)
        if (isRoot) entries += er()
        return entries
    }

    private fun childEntries(node: Node): List<ByteArray> = attributeEntries(node, node.name)

    /** PX, TF, then NM (when [name] is given), SL, PN and ZF as the node needs them. */
    private fun attributeEntries(node: Node, name: String?): List<ByteArray> {
        val spec = node.spec
        val data = node.data
        val entries = ArrayList<ByteArray>()
        val typeBits = when (node.type) {
            EntryType.DIRECTORY -> 0x4000
            EntryType.FILE, EntryType.HARD_LINK -> 0x8000
            EntryType.SYMBOLIC_LINK -> 0xA000
            EntryType.CHARACTER_DEVICE -> 0x2000
            EntryType.BLOCK_DEVICE -> 0x6000
            EntryType.FIFO -> 0x1000
            EntryType.SOCKET -> 0xC000
        }
        // A hard link shows its target's attributes, as every name of one inode does.
        val owner = if (node.link != null) data.spec else spec
        val mode = owner?.mode ?: when (node.type) {
            EntryType.DIRECTORY -> 0x1ED
            EntryType.SYMBOLIC_LINK -> 0x1FF
            else -> if (node.catalog) 0x124 else 0x1A4
        }
        val links = if (node.isDirectory) 2 + node.children.values.count { it.isDirectory } else node.nlink
        val px = ByteArray(36)
        px[0] = 'P'.b; px[1] = 'X'.b; px[2] = 36; px[3] = 1
        both32(px, 4, (typeBits or mode).toLong())
        both32(px, 12, links.toLong())
        both32(px, 20, owner?.uid ?: 0)
        both32(px, 28, owner?.gid ?: 0)
        entries += px
        val times = listOf(owner?.created, owner?.lastModified ?: options.time, owner?.lastAccessed, owner?.statusChanged)
        if (times.any { it != null }) {
            val count = times.count { it != null }
            val tf = ByteArray(5 + 7 * count)
            tf[0] = 'T'.b; tf[1] = 'F'.b; tf[2] = tf.size.toByte(); tf[3] = 1
            var flags = 0
            var at = 5
            for ((bit, time) in times.withIndex()) {
                if (time == null) continue
                flags = flags or (1 shl bit)
                recordingTime(time, tf, at)
                at += 7
            }
            tf[4] = flags.toByte()
            entries += tf
        }
        if (name != null) entries += pieces("NM", name.encodeToByteArray())
        if (node.type == EntryType.SYMBOLIC_LINK) entries += symbolicLink(spec!!.linkTarget!!)
        if (node.type == EntryType.CHARACTER_DEVICE || node.type == EntryType.BLOCK_DEVICE) {
            val pn = ByteArray(20)
            pn[0] = 'P'.b; pn[1] = 'N'.b; pn[2] = 20; pn[3] = 1
            // Numbers below 256 as the old 8:8 dev_t in the low word, which Linux, libarchive and
            // libisofs all read; larger ones as RRIP's high and low words (major and minor), as
            // genisoimage writes them and Linux reads them.
            val major = spec!!.deviceMajor ?: 0
            val minor = spec.deviceMinor ?: 0
            val small = major < 256 && minor < 256
            both32(pn, 4, if (small) 0 else major)
            both32(pn, 12, if (small) (major shl 8) or minor else minor)
            entries += pn
        }
        if (data.zisofs && !node.isDirectory) {
            val zf = ByteArray(16)
            zf[0] = 'Z'.b; zf[1] = 'F'.b; zf[2] = 16; zf[3] = 1
            zf[4] = 'p'.b; zf[5] = 'z'.b; zf[6] = 4; zf[7] = ZISOFS_LOG2.toByte()
            both32(zf, 8, data.spec!!.size)
            entries += zf
        }
        return entries
    }

    /** NM entries of at most 250 name bytes each, split on character boundaries, all but the last flagged CONTINUE. */
    private fun pieces(signature: String, bytes: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var at = 0
        do {
            var end = minOf(bytes.size, at + 250)
            while (end < bytes.size && end > at && bytes[end].toInt() and 0xC0 == 0x80) end--
            val entry = ByteArray(5 + end - at)
            entry[0] = signature[0].b; entry[1] = signature[1].b; entry[2] = entry.size.toByte(); entry[3] = 1
            entry[4] = if (end < bytes.size) 1 else 0
            bytes.copyInto(entry, 5, at, end)
            out += entry
            at = end
        } while (at < bytes.size)
        return out
    }

    /**
     * SL entries of at most 255 bytes: the target's components (root, ".", "..", or text), text
     * split across entries with the component CONTINUE flag. An entry ends inside a text
     * component wherever the target has one to cut, never between two whole components: Linux
     * puts a slash there, but libarchive does not.
     */
    private fun symbolicLink(target: String): List<ByteArray> {
        // Components as (flags, text): 0x08 root, 0x02 ".", 0x04 "..", 0 text, 1 text that continues.
        val parts = ArrayList<Pair<Int, ByteArray>>()
        if (target.startsWith('/')) parts += 0x08 to ByteArray(0)
        for (part in target.split('/')) {
            when (part) {
                "" -> {}
                "." -> parts += 0x02 to ByteArray(0)
                ".." -> parts += 0x04 to ByteArray(0)
                else -> parts += 0 to part.encodeToByteArray()
            }
        }
        val entries = ArrayList<ByteArray>()
        var current = ArrayList<Pair<Int, ByteArray>>()
        fun used() = current.sumOf { 2 + it.second.size }
        fun emit(more: Boolean) {
            val entry = ByteArray(5 + used())
            entry[0] = 'S'.b; entry[1] = 'L'.b; entry[2] = entry.size.toByte(); entry[3] = 1
            entry[4] = if (more) 1 else 0
            var at = 5
            for ((flags, text) in current) {
                entry[at] = flags.toByte(); entry[at + 1] = text.size.toByte()
                text.copyInto(entry, at + 2); at += 2 + text.size
            }
            entries += entry
        }
        /** End the current entry with more to come, moving the tail of its last whole text (and any specials after it) on. */
        fun close() {
            val carry = ArrayList<Pair<Int, ByteArray>>()
            val split = current.indexOfLast { it.first == 0 && it.second.isNotEmpty() }
            if (split >= 0 && current.subList(split + 1, current.size).all { it.second.isEmpty() }) {
                val text = current[split].second
                val cut = utf8Boundary(text, 0, text.size - 1)
                if (cut > 0) {
                    carry += 0 to text.copyOfRange(cut, text.size)
                    carry += current.subList(split + 1, current.size)
                    while (current.size > split) current.removeAt(current.size - 1)
                    current += 1 to text.copyOfRange(0, cut)
                }
            }
            emit(true)
            current = carry
        }
        for ((flags, text) in parts) {
            if (text.isEmpty()) {
                if (used() + 2 > SL_AREA) close()
                current += flags to text
                continue
            }
            var at = 0
            while (at < text.size) {
                val end = utf8Boundary(text, at, minOf(text.size, at + SL_AREA - used() - 2))
                if (end <= at) { close(); continue }
                current += (if (end < text.size) 1 else 0) to text.copyOfRange(at, end)
                at = end
                if (at < text.size) close()
            }
        }
        emit(false)
        return entries
    }

    /** The largest end at most [end] that does not split a UTF-8 sequence begun after [start]. */
    private fun utf8Boundary(bytes: ByteArray, start: Int, end: Int): Int {
        var e = end
        while (e > start && e < bytes.size && bytes[e].toInt() and 0xC0 == 0x80) e--
        return e
    }

    private fun er(): ByteArray {
        val id = "RRIP_1991A".encodeToByteArray()
        val descriptor = "THE ROCK RIDGE INTERCHANGE PROTOCOL PROVIDES SUPPORT FOR POSIX FILE SYSTEM SEMANTICS".encodeToByteArray()
        val source = ("PLEASE CONTACT DISC PUBLISHER FOR SPECIFICATION SOURCE.  SEE PUBLISHER IDENTIFIER IN PRIMARY " +
            "VOLUME DESCRIPTOR FOR CONTACT INFORMATION.").encodeToByteArray()
        val entry = ByteArray(8 + id.size + descriptor.size + source.size)
        entry[0] = 'E'.b; entry[1] = 'R'.b; entry[2] = entry.size.toByte(); entry[3] = 1
        entry[4] = id.size.toByte(); entry[5] = descriptor.size.toByte(); entry[6] = source.size.toByte(); entry[7] = 1
        id.copyInto(entry, 8)
        descriptor.copyInto(entry, 8 + id.size)
        source.copyInto(entry, 8 + id.size + descriptor.size)
        return entry
    }

    // ---- Data ----

    private fun writeData(node: Node, sink: RandomAccessSink, buffer: ByteArray) {
        val spec = node.spec!!
        val size = spec.size
        val start = cursor * SECTOR
        node.lba = cursor
        val source = spec.openData()
        node.stored = if (node.zisofs) writeZisofs(spec, source, sink, start) else copy(spec, source, sink, start, buffer, node.boot)
        cursor += sectors(node.stored)
        if (size == 0L && node.stored == 0L) node.lba = cursor
    }

    private fun readBlock(spec: EntrySpec, source: ByteSource, into: ByteArray, count: Int, position: Long) {
        var done = 0
        while (done < count) {
            val asked = count - done
            val n = source.read(into, done, asked)
            if (n < 0) fail("'${describeName(spec.name)}' ended after ${position + done} of ${spec.size} bytes", spec.name)
            FailStop.checkRead(n, asked, "ISO 9660", spec.name)
            done += n
        }
    }

    private fun checkEnd(spec: EntrySpec, source: ByteSource, buffer: ByteArray) {
        if (source.read(buffer, 0, 1) >= 0) fail("'${describeName(spec.name)}' has more data than its size ${spec.size}", spec.name)
    }

    private fun copy(spec: EntrySpec, source: ByteSource, sink: RandomAccessSink, start: Long, buffer: ByteArray, boot: Boolean): Long {
        var position = 0L
        while (position < spec.size) {
            val n = minOf(buffer.size.toLong(), spec.size - position).toInt()
            readBlock(spec, source, buffer, n, position)
            if (boot) bootSum(buffer, n, position)
            sink.write(start + position, buffer, 0, n)
            position += n
        }
        checkEnd(spec, source, buffer)
        return spec.size
    }

    /** The boot information table's checksum: the 32-bit little-endian words from byte 64 on. */
    private fun bootSum(bytes: ByteArray, count: Int, position: Long) {
        for (i in 0 until count) {
            val at = position + i
            if (at < 64) continue
            bootChecksum = (bootChecksum + ((bytes[i].toLong() and 0xFF) shl (8 * (at and 3).toInt()))) and 0xFFFFFFFFL
        }
    }

    /** zisofs version 1: header, block pointers, then a zlib stream per 32 KiB block, an all-zero block left empty. */
    private fun writeZisofs(spec: EntrySpec, source: ByteSource, sink: RandomAccessSink, start: Long): Long {
        val size = spec.size
        val blockSize = 1 shl ZISOFS_LOG2
        val blocks = ((size + blockSize - 1) / blockSize).toInt()
        val header = ByteArray(16 + 4 * (blocks + 1))
        byteArrayOf(0x37, 0xE4.toByte(), 0x53, 0x96.toByte(), 0xC9.toByte(), 0xDB.toByte(), 0xD6.toByte(), 0x07).copyInto(header)
        le32(header, 8, size)
        header[12] = 4
        header[13] = ZISOFS_LOG2.toByte()
        var at = header.size.toLong()
        le32(header, 16, at)
        val block = ByteArray(blockSize)
        var position = 0L
        for (i in 0 until blocks) {
            val n = minOf(blockSize.toLong(), size - position).toInt()
            readBlock(spec, source, block, n, position)
            position += n
            if ((0 until n).any { block[it].toInt() != 0 }) {
                val packed = Zlib.compress(if (n == blockSize) block else block.copyOf(n))
                sink.write(start + at, packed)
                at += packed.size
            }
            le32(header, 16 + 4 * (i + 1), at)
        }
        checkEnd(spec, source, block)
        sink.write(start, header)
        return at
    }

    // ---- Tables ----

    private fun writeTables(sink: RandomAccessSink) {
        val volumeSectors = cursor
        sink.write(16L * SECTOR, volumeDescriptor(1, volumeSectors, isoPathTable.size, isoPathL, isoPathM, root.isoLba, root.isoSectors))
        options.boot?.let { boot ->
            val record = ByteArray(SECTOR)
            record[0] = 0
            "CD001".encodeToByteArray().copyInto(record, 1)
            record[6] = 1
            "EL TORITO SPECIFICATION".encodeToByteArray().copyInto(record, 7)
            le32(record, 0x47, catalogLba)
            sink.write(bootRecordLba * SECTOR, record)
            sink.write(catalogLba * SECTOR, catalog(boot))
            if (boot.bootInfoTable) {
                val image = bootNode!!
                val table = ByteArray(56)
                le32(table, 0, 16)
                le32(table, 4, image.lba)
                le32(table, 8, image.stored)
                le32(table, 12, bootChecksum)
                sink.write(image.lba * SECTOR + 8, table)
            }
        }
        if (joliet) sink.write(jolietSvdLba * SECTOR, volumeDescriptor(2, volumeSectors, jolietPathTable.size, jolietPathL, jolietPathM, root.jolietLba, root.jolietSectors))
        val terminator = ByteArray(SECTOR)
        terminator[0] = 0xFF.toByte()
        "CD001".encodeToByteArray().copyInto(terminator, 1)
        terminator[6] = 1
        sink.write((16L + 1 + (if (options.boot != null) 1 else 0) + (if (joliet) 1 else 0)) * SECTOR, terminator)
        sink.write(isoPathL * SECTOR, isoPathTable)
        sink.write(isoPathM * SECTOR, isoPathTableM)
        if (joliet) {
            sink.write(jolietPathL * SECTOR, jolietPathTable)
            sink.write(jolietPathM * SECTOR, jolietPathTableM)
        }
        for (dir in isoDirs) {
            sink.write(dir.isoLba * SECTOR, directory(dir, false))
            if (rockRidge) {
                val suas = listOfNotNull(dir.dotSua, dir.dotDotSua) + dir.isoChildren.mapNotNull { it.sua }
                for (sua in suas) for (i in sua.areas.indices) {
                    val area = ByteArray(sua.areaBytes(i))
                    var at = 0
                    for (entry in sua.areas[i]) { entry.copyInto(area, at); at += entry.size }
                    if (i + 1 < sua.areas.size) ce(sua, i + 1).copyInto(area, at)
                    sink.write(sua.areaLba[i] * SECTOR + sua.areaOffset[i], area)
                }
            }
        }
        if (joliet) for (dir in jolietDirs) sink.write(dir.jolietLba * SECTOR, directory(dir, true))
    }

    private fun ce(sua: Sua, area: Int): ByteArray {
        val entry = ByteArray(Sua.CE_SIZE)
        entry[0] = 'C'.b; entry[1] = 'E'.b; entry[2] = Sua.CE_SIZE.toByte(); entry[3] = 1
        both32(entry, 4, sua.areaLba[area])
        both32(entry, 12, sua.areaOffset[area].toLong())
        both32(entry, 20, sua.areaBytes(area).toLong())
        return entry
    }

    private fun catalog(boot: IsoWriter.Boot): ByteArray {
        val catalog = ByteArray(SECTOR)
        catalog[0] = 1
        catalog[1] = boot.platform.toByte()
        catalog[30] = 0x55
        catalog[31] = 0xAA.toByte()
        var sum = 0
        for (i in 0 until 32 step 2) sum += (catalog[i].toInt() and 0xFF) or ((catalog[i + 1].toInt() and 0xFF) shl 8)
        le16(catalog, 28, (-sum) and 0xFFFF)
        val image = bootNode!!
        catalog[32] = 0x88.toByte() // bootable, no emulation
        val sectors = boot.loadSectors ?: ((image.stored + 511) / 512).coerceIn(1, 0xFFFF).toInt()
        le16(catalog, 32 + 6, sectors)
        le32(catalog, 32 + 8, image.lba)
        return catalog
    }

    private fun volumeDescriptor(type: Int, volumeSectors: Long, pathTableSize: Int, pathL: Long, pathM: Long, rootLba: Long, rootSectors: Long): ByteArray {
        val d = ByteArray(SECTOR)
        val ucs = type == 2
        d[0] = type.toByte()
        "CD001".encodeToByteArray().copyInto(d, 1)
        d[6] = 1
        text(d, 8, 32, options.systemId ?: "", ucs)
        text(d, 40, 32, options.volumeId, ucs)
        both32(d, 80, volumeSectors)
        if (ucs) { d[88] = '%'.b; d[89] = '/'.b; d[90] = 'E'.b }
        both16(d, 120, 1)
        both16(d, 124, 1)
        both16(d, 128, SECTOR)
        both32(d, 132, pathTableSize.toLong())
        le32(d, 140, pathL)
        be32(d, 148, pathM)
        record(d, 156, rootLba, rootSectors * SECTOR, 0x02, byteArrayOf(0), null, options.time)
        text(d, 190, 128, options.volumeSetId ?: "", ucs)
        text(d, 318, 128, options.publisherId ?: "", ucs)
        text(d, 446, 128, options.preparerId ?: "", ucs)
        text(d, 574, 128, options.applicationId ?: "", ucs)
        text(d, 702, 37, "", ucs)
        text(d, 739, 37, "", ucs)
        text(d, 776, 37, "", ucs)
        volumeTime(d, 813, options.time)
        volumeTime(d, 830, options.time)
        volumeTime(d, 847, null)
        volumeTime(d, 864, null)
        d[881] = 1
        return d
    }

    private fun directory(dir: Node, jolietTree: Boolean): ByteArray {
        val sectors = if (jolietTree) dir.jolietSectors else dir.isoSectors
        val out = ByteArray((sectors * SECTOR).toInt())
        var at = 0
        fun put(length: Int, fill: (Int) -> Unit) {
            if ((at % SECTOR) + length > SECTOR) at = (at / SECTOR + 1) * SECTOR
            fill(at)
            at += length
        }
        val parent = dir.parent ?: dir
        val dirLba = if (jolietTree) dir.jolietLba else dir.isoLba
        val parentLba = if (jolietTree) parent.jolietLba else parent.isoLba
        val parentSectors = if (jolietTree) parent.jolietSectors else parent.isoSectors
        val dotSua = if (jolietTree) null else dir.dotSua
        val dotDotSua = if (jolietTree) null else dir.dotDotSua
        put(recordLength(1, dotSua)) { record(out, it, dirLba, sectors * SECTOR, 0x02, byteArrayOf(0), dotSua, time(dir)) }
        put(recordLength(1, dotDotSua)) { record(out, it, parentLba, parentSectors * SECTOR, 0x02, byteArrayOf(1), dotDotSua, time(parent)) }
        for (child in if (jolietTree) dir.jolietChildren else dir.isoChildren) {
            val id = if (jolietTree) child.jolietId else child.isoId
            val sua = if (jolietTree) null else child.sua
            val hidden = if ((child.spec?.windowsAttributes ?: 0) and HIDDEN != 0) 0x01 else 0
            if (child.isDirectory) {
                val lba = if (jolietTree) child.jolietLba else child.isoLba
                val size = (if (jolietTree) child.jolietSectors else child.isoSectors) * SECTOR
                put(recordLength(id.size, sua)) { record(out, it, lba, size, 0x02 or hidden, id, sua, time(child)) }
                continue
            }
            val data = child.data
            val hasData = child.type == EntryType.FILE || child.type == EntryType.HARD_LINK
            val total = if (hasData) data.stored else 0L
            val lba = if (hasData) data.lba else 0L
            val count = child.extentCount
            for (i in 0 until count) {
                val length = if (count == 1) total else if (i < count - 1) MULTI_EXTENT else total - MULTI_EXTENT * (count - 1)
                val extent = lba + i * (MULTI_EXTENT / SECTOR)
                val flags = hidden or if (i < count - 1) 0x80 else 0
                put(recordLength(id.size, sua)) { record(out, it, extent, length, flags, id, sua, time(child)) }
            }
        }
        return out
    }

    private fun time(node: Node): ArchiveTime? = (if (node.link != null) node.link!!.spec else node.spec)?.lastModified ?: options.time

    private fun record(out: ByteArray, at: Int, lba: Long, length: Long, flags: Int, id: ByteArray, sua: Sua?, time: ArchiveTime?) {
        val size = recordLength(id.size, sua)
        out[at] = size.toByte()
        both32(out, at + 2, lba)
        both32(out, at + 10, length)
        if (time != null) recordingTime(time, out, at + 18)
        out[at + 25] = flags.toByte()
        both16(out, at + 28, 1)
        out[at + 32] = id.size.toByte()
        id.copyInto(out, at + 33)
        if (sua == null) return
        var p = at + 33 + id.size + (if (id.size % 2 == 0) 1 else 0)
        for (entry in sua.inRecord) { entry.copyInto(out, p); p += entry.size }
        if (sua.areas.isNotEmpty()) ce(sua, 0).copyInto(out, p)
    }

    private fun text(d: ByteArray, at: Int, width: Int, value: String, ucs: Boolean) {
        if (ucs) {
            for (i in 0 until width / 2) { d[at + 2 * i] = 0; d[at + 2 * i + 1] = 0x20 }
            if (width % 2 == 1) d[at + width - 1] = 0
            for ((i, c) in value.take(width / 2).withIndex()) { d[at + 2 * i] = (c.code shr 8).toByte(); d[at + 2 * i + 1] = c.code.toByte() }
        } else {
            d.fill(0x20, at, at + width)
            value.encodeToByteArray().copyInto(d, at)
        }
    }

    companion object {
        const val SECTOR = 2048
        const val COPY_BUFFER = 64 * 1024
        /** IsoReader's limit on directory nesting. */
        const val MAX_DEPTH = 255
        const val HIDDEN = 0x02
        const val JOLIET_MAX = 64
        /** The component bytes of one SL entry: 255 less its 5-byte head. */
        const val SL_AREA = 250
        /** The largest single extent. */
        const val MAX_EXTENT = 0xFFFFFFFFL
        /** The size of each extent but the last of a multi-extent file, as mkisofs and xorriso write it. */
        const val MULTI_EXTENT = 0xFFFFF800L
        const val ZISOFS_LOG2 = 15
        /** zisofs 1 has 32-bit sizes and offsets; this keeps the compressed file below 4 GiB too. */
        const val ZISOFS_MAX = 0xF0000000L
        val POSIX_ONLY = setOf(EntryType.SYMBOLIC_LINK, EntryType.CHARACTER_DEVICE, EntryType.BLOCK_DEVICE, EntryType.FIFO, EntryType.SOCKET)

        val utf8Order: Comparator<String> = Comparator { a, b -> compareBytes(a.encodeToByteArray(), b.encodeToByteArray()) }

        fun sectors(bytes: Long): Long = (bytes + SECTOR - 1) / SECTOR

        fun compareBytes(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until minOf(a.size, b.size)) {
                val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (d != 0) return d
            }
            return a.size - b.size
        }

        /** ECMA-119 9.3: by name, then extension, each padded with spaces; d-characters all sort above a space. */
        fun compareIso(a: ByteArray, b: ByteArray): Int {
            val (an, ae) = isoParts(a)
            val (bn, be) = isoParts(b)
            val names = compareBytes(an, bn)
            return if (names != 0) names else compareBytes(ae, be)
        }

        private fun isoParts(id: ByteArray): Pair<ByteArray, ByteArray> {
            var end = id.indexOf(';'.code.toByte()).let { if (it < 0) id.size else it }
            val dot = id.indexOf('.'.code.toByte())
            return if (dot in 0 until end) id.copyOfRange(0, dot) to id.copyOfRange(dot + 1, end) else id.copyOfRange(0, end) to ByteArray(0)
        }

        fun ucs2(text: String): ByteArray {
            val out = ByteArray(text.length * 2)
            for ((i, c) in text.withIndex()) { out[2 * i] = (c.code shr 8).toByte(); out[2 * i + 1] = c.code.toByte() }
            return out
        }

        val Char.b: Byte get() = code.toByte()

        fun le16(b: ByteArray, at: Int, v: Int) { b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte() }
        fun be16(b: ByteArray, at: Int, v: Int) { b[at] = (v shr 8).toByte(); b[at + 1] = v.toByte() }
        fun le32(b: ByteArray, at: Int, v: Long) { for (i in 0 until 4) b[at + i] = (v shr (8 * i)).toByte() }
        fun be32(b: ByteArray, at: Int, v: Long) { for (i in 0 until 4) b[at + i] = (v shr (8 * (3 - i))).toByte() }
        fun both16(b: ByteArray, at: Int, v: Int) { le16(b, at, v); be16(b, at + 2, v) }
        fun both32(b: ByteArray, at: Int, v: Long) { le32(b, at, v); be32(b, at + 4, v) }

        /** Year, month, day, hour, minute, second (UTC) of [epochSeconds]. */
        fun civil(epochSeconds: Long): IntArray {
            val days = epochSeconds.floorDiv(86_400L)
            val secs = epochSeconds.mod(86_400L).toInt()
            val z = days + 719_468
            val era = z.floorDiv(146_097L)
            val doe = (z - era * 146_097).toInt()
            val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val day = doy - (153 * mp + 2) / 5 + 1
            val month = if (mp < 10) mp + 3 else mp - 9
            val year = (yoe + era * 400 + if (month <= 2) 1 else 0).toInt()
            return intArrayOf(year, month, day, secs / 3600, secs / 60 % 60, secs % 60)
        }

        /** The 7-byte directory record and Rock Ridge time, clamped to 1900 to 2155, in UTC. */
        fun recordingTime(time: ArchiveTime, out: ByteArray, at: Int) {
            val seconds = time.epochSeconds.coerceIn(MIN_RECORD, MAX_RECORD)
            val c = civil(seconds)
            out[at] = (c[0] - 1900).toByte()
            for (i in 1 until 6) out[at + i] = c[i].toByte()
            out[at + 6] = 0
        }

        /** The 17-byte volume descriptor time: sixteen digits and the zone, or "not specified" (digits 0). */
        fun volumeTime(out: ByteArray, at: Int, time: ArchiveTime?) {
            if (time == null) {
                out.fill('0'.b, at, at + 16)
                out[at + 16] = 0
                return
            }
            val c = civil(time.epochSeconds.coerceIn(MIN_VOLUME, MAX_VOLUME))
            val text = c[0].toString().padStart(4, '0') + c.drop(1).joinToString("") { it.toString().padStart(2, '0') } +
                (time.nanoseconds / 10_000_000).toString().padStart(2, '0')
            text.encodeToByteArray().copyInto(out, at)
            out[at + 16] = 0
        }

        const val MIN_RECORD = -2_208_988_800L // 1900-01-01
        const val MAX_RECORD = 5_869_583_999L // 2155-12-31T23:59:59, the year byte's last
        const val MIN_VOLUME = -62_135_596_800L // 0001-01-01
        const val MAX_VOLUME = 253_402_300_799L // 9999-12-31T23:59:59
    }
}
