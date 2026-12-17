package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.describeName
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * HFS+ and HFSX volume writer, after Apple's Technical Note TN1150: the volume header and its
 * alternate, the allocation file, the catalog B-tree with a thread record for every folder and
 * file, an empty extents overflow B-tree (every fork is one extent), and the attributes B-tree for
 * extended attributes. [HfsReader], [DmgWriter], `fsck.hfsplus` and 7-Zip read the volumes.
 *
 * Names are decomposed as HFS+ stores them ([Options.caseSensitive] picks HFSX's binary order
 * over HFS+'s folded one), a `:` in a name is stored as the `/` macOS shows as `:`, and missing
 * parent folders are added. Kept: folders and files; an entry named `path:rsrc` after the file
 * `path` becomes that file's resource fork, as [HfsReader] lists it; symbolic links (`slnk`
 * files whose data is the target); hard links, through `iNode` files in the private metadata
 * folder as macOS makes them; character and block devices, FIFOs and sockets; the mode, uid and
 * gid, the creation, modification, change and access times to the second (1904 to 2040), and
 * extended attributes up to [MAX_INLINE_ATTRIBUTE] bytes, stored inline. Dropped, and refused
 * when [ArchiveWriteOptions.strict]: owner and group names, Windows attributes, comments, the
 * archive comment, times outside 1904 to 2040 and larger attributes. No clock is read: the
 * volume's dates are the latest time among the entries.
 *
 * The volume is written in one pass: every size is known before the first byte, so the
 * allocation file and the B-trees go first, then each fork in entry order. Memory is the
 * B-trees, not the data.
 */
public object HfsWriter {
    /** The largest extended attribute stored, in bytes: what fits one attributes B-tree node. */
    public const val MAX_INLINE_ATTRIBUTE: Int = 3802

    /** The writer's settings. */
    public class Options private constructor(builder: Builder) {
        /** HFSX, with names in binary order, rather than HFS+ (the default), with case folded. */
        public val caseSensitive: Boolean = builder.caseSensitive

        /** The volume name, the root folder's (default `Untitled`); up to 255 UTF-16 units. */
        public val volumeName: String = builder.volumeName

        /** The allocation block size: 4096 (the default) or another power of two from 512 to 65536. */
        public val blockSize: Int = builder.blockSize

        /** The volume size in bytes (whole blocks of it), or null for the least that holds the entries. */
        public val size: Long? = builder.size

        init {
            require(volumeName.isNotEmpty() && volumeName.length <= 255 && ':' !in volumeName && volumeName.none { it.code == 0 }) {
                "HFS+: the volume name is empty, longer than 255, or holds : or NUL"
            }
            require(blockSize in 512..65536 && blockSize and (blockSize - 1) == 0) { "HFS+: the block size is a power of two from 512 to 65536, not $blockSize" }
            require(size == null || size > 0) { "HFS+: the size is not positive" }
        }

        /** Mutable settings for [Options]. */
        public class Builder public constructor() {
            /** See [Options.caseSensitive]. */
            public var caseSensitive: Boolean = false

            /** See [Options.volumeName]. */
            public var volumeName: String = "Untitled"

            /** See [Options.blockSize]. */
            public var blockSize: Int = 4096

            /** See [Options.size]. */
            public var size: Long? = null

            internal constructor(options: Options) : this() {
                caseSensitive = options.caseSensitive
                volumeName = options.volumeName
                blockSize = options.blockSize
                size = options.size
            }

            /**
             * The settings as [Options].
             * @throws IllegalArgumentException for a volume name, block size or size HFS+ does not take.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Options = Options(this)
        }

        /**
         * A copy with [configure] applied.
         * @throws IllegalArgumentException as [Builder.build] throws it.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): Options = Builder(this).apply(configure).build()

        override fun toString(): String = "HfsWriter.Options(caseSensitive=$caseSensitive, volumeName=\"${describeName(volumeName)}\", blockSize=$blockSize, size=$size)"

        /** The defaults, and a factory with a builder action. */
        public companion object {
            /** HFS+ (case folded), 4 KiB blocks, `Untitled`, as small as the entries allow. */
            @JvmField public val DEFAULT: Options = Builder().build()

            /**
             * Configure settings, for example `HfsWriter.Options { caseSensitive = true }`.
             * @throws IllegalArgumentException as [Builder.build] throws it.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(configure: Builder.() -> Unit): Options = Builder().apply(configure).build()
        }
    }

    /**
     * Write [entries] as an HFS+ volume and return its bytes.
     *
     * @throws ArchiveFormatException for an invalid or repeated name, a name over 255 UTF-16
     *   units, a hard link whose target is not an earlier file, data that ends before or runs
     *   past its size, a [Options.size] too small for the entries, or, when strict, metadata HFS+
     *   drops.
     * @throws ArchiveSizeException for a volume above 2 GiB, which a ByteArray cannot hold.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, hfsOptions: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray {
        val volume = Volume(entries, hfsOptions, options)
        if (volume.size > Int.MAX_VALUE - 8) throw ArchiveSizeException("HFS+: a volume of ${volume.size} B does not fit a ByteArray")
        val out = ByteArrayBuilder(volume.size.toInt())
        volume.write { b, o, n -> out.append(b, o, n) }
        return out.takeByteArray()
    }

    /**
     * Write [entries] as an HFS+ volume to [sink] and return its size.
     * @throws ArchiveFormatException as [writeEntries] throws it.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, sink: ByteSink, hfsOptions: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): Long {
        val volume = Volume(entries, hfsOptions, options)
        volume.write(sink)
        return volume.size
    }

    /** A planned volume, for [DmgWriter]: its size, and how to write it, which reads the entries' data. */
    internal fun volume(entries: List<EntrySpec>, hfsOptions: Options, options: ArchiveWriteOptions): Pair<Long, (ByteSink) -> Unit> {
        val volume = Volume(entries, hfsOptions, options)
        return volume.size to { sink -> volume.write(sink) }
    }

    // ---- Planning ----

    private class Fork(val source: () -> ByteSource, val size: Long, val name: String) {
        var start = 0L
        var blocks = 0L
    }

    private class Node(val name: String, val parent: Node?, val folder: Boolean, var spec: EntrySpec?) {
        var id = 0L
        val children = LinkedHashMap<String, Node>()
        var data: Fork? = null
        var resource: Fork? = null
        var fileType = 0L
        var creator = 0L
        var special = 0L
        var mode = 0
        /** For a hard-link file: the previous and next links of its chain. */
        var chain: Pair<Long, Long>? = null
        /** For an iNode file: its first link. */
        var firstLink = 0L
        var attributes: List<Pair<String, ByteArray>> = emptyList()
        var finderFlags = 0
        var ownerFlags = 0
        val path: String get() = if (parent == null || parent.parent == null) name else "${parent.path}/$name"
    }

    private class Volume(entries: List<EntrySpec>, val options: Options, write: ArchiveWriteOptions) {
        val strict = write.strict
        val blockSize = options.blockSize
        val root = Node(HfsNames.decompose(options.volumeName), null, true, null)
        val nodes = ArrayList<Node>()
        val forks = ArrayList<Fork>()
        var privateFolder: Node? = null
        var nextId = 16L
        val compare: (String, String) -> Int = if (options.caseSensitive) ::binaryCompare else ::foldedCompare
        var latest = 0L

        // Layout, in blocks.
        var totalBlocks = 0L
        var bitmapBlocks = 0L
        var extentsNodes = 0
        var catalogNodes = 0
        var attributesNodes = 0
        var catalogTree = ByteArray(0)
        var attributesTree = ByteArray(0)
        var extentsTree = ByteArray(0)
        var usedBlocks = 0L
        val size: Long get() = totalBlocks * blockSize

        val inodeSets = ArrayList<Pair<Node, List<Node>>>()
        val inodeNames = HashMap<Node, String>()
        val inodeOfLink = HashMap<Node, Node>()

        var nodeSize = NODE_SIZE
        var extentsStart = 0L
        var catalogStart = 0L
        var attributesStart = 0L

        init {
            if (strict && write.comment != null) fail("there is no archive comment; strict writing refuses to drop it")
            root.id = 2
            plan(entries)
            layout()
        }

        private fun fail(message: String, name: String? = null): Nothing = throw ArchiveFormatException("HFS+: $message", entryName = name)

        private fun plan(entries: List<EntrySpec>) {
            val links = ArrayList<Pair<Node, Node>>()
            for (spec in entries) {
                if (strict) checkDropped(spec)
                val directory = spec.type == EntryType.DIRECTORY
                val trimmed = if (directory) spec.name.removeSuffix("/") else spec.name
                val parts = trimmed.split('/')
                if (trimmed.startsWith('/') || parts.any { it.isEmpty() || it == "." || it == ".." } || trimmed.any { it.code == 0 }) {
                    fail("expected a relative path without empty, . or .. components or NUL", spec.name)
                }
                // A file's resource fork: "path:rsrc" after the file "path".
                if (spec.type == EntryType.FILE && trimmed.endsWith(":rsrc")) {
                    val owner = find(trimmed.removeSuffix(":rsrc"))
                    if (owner != null && !owner.folder && owner.spec?.type == EntryType.FILE) {
                        if (owner.resource != null) fail("the resource fork of \"${describeName(owner.path)}\" is written twice", spec.name)
                        owner.resource = Fork(spec::openData, spec.size, spec.name).also { forks += it }
                        continue
                    }
                }
                var dir = root
                for (part in parts.dropLast(1)) {
                    val name = stored(part, spec.name)
                    val key = identity(name)
                    val child = dir.children[key]
                    dir = when {
                        child == null -> Node(name, dir, true, null).also { dir.children[key] = it; nodes += it }
                        child.folder -> child
                        else -> fail("\"${describeName(child.path)}\" is not a folder", spec.name)
                    }
                }
                val leaf = stored(parts.last(), spec.name)
                val key = identity(leaf)
                val existing = dir.children[key]
                if (existing != null) {
                    if (existing.folder && existing.spec == null && directory) {
                        existing.spec = spec
                        continue
                    }
                    fail("\"${describeName(spec.name)}\" is written twice", spec.name)
                }
                val node = Node(leaf, dir, directory, spec)
                dir.children[key] = node
                nodes += node
                when (spec.type) {
                    EntryType.FILE -> if (spec.size > 0) node.data = Fork(spec::openData, spec.size, spec.name).also { forks += it }
                    EntryType.SYMBOLIC_LINK -> {
                        val target = spec.linkTarget!!.encodeToByteArray()
                        node.data = Fork({ ByteSource.of(target) }, target.size.toLong(), spec.name).also { forks += it }
                        node.fileType = SLNK
                        node.creator = RHAP
                    }
                    EntryType.HARD_LINK -> {
                        val target = find(spec.linkTarget!!.trimEnd('/'))
                        if (target == null || target.folder || target.spec?.type != EntryType.FILE) {
                            fail("a hard link points at an earlier file, not at \"${describeName(spec.linkTarget!!)}\"", spec.name)
                        }
                        links += node to target
                    }
                    EntryType.CHARACTER_DEVICE, EntryType.BLOCK_DEVICE -> {
                        val major = spec.deviceMajor ?: 0
                        val minor = spec.deviceMinor ?: 0
                        if (major > 0xFF || minor > 0xFFFFFF) fail("device numbers $major,$minor do not fit macOS's 8 and 24 bits", spec.name)
                        node.special = (major shl 24) or minor
                    }
                    else -> Unit
                }
                node.attributes = spec.xattrs.entries.map { (name, value) ->
                    if (name.isEmpty() || name.length > 127 || name.any { it.code == 0 }) fail("an extended attribute name is empty, longer than 127 or holds NUL", spec.name)
                    name to value
                }.filter { (_, value) ->
                    if (value.size <= MAX_INLINE_ATTRIBUTE) true
                    else if (strict) fail("an extended attribute of ${value.size} B is larger than the $MAX_INLINE_ATTRIBUTE B stored inline", spec.name)
                    else false
                }.sortedWith { a, b -> binaryCompare(a.first, b.first) }
            }
            // Hard links: the target's data moves to an iNode file in the private folder, and every
            // name of it becomes a link file, as macOS makes them.
            val sets = LinkedHashMap<Node, MutableList<Node>>()
            for ((link, target) in links) sets.getOrPut(target) { mutableListOf(target) } += link
            if (sets.isNotEmpty()) {
                val private = Node(PRIVATE_FILES, root, true, null)
                root.children[identity(PRIVATE_FILES)] = private
                nodes += private
                private.mode = 0x416D
                private.ownerFlags = 0x02
                private.finderFlags = 0x5000
                privateFolder = private
                for ((target, set) in sets) {
                    val inode = Node("", private, false, target.spec)
                    inode.data = target.data
                    inode.resource = target.resource
                    inode.attributes = target.attributes
                    target.data = null
                    target.resource = null
                    target.attributes = emptyList()
                    nodes += inode
                    for (member in set) {
                        inodeOfLink[member] = inode
                        member.fileType = HLNK
                        member.creator = HFSP
                        member.spec = member.spec ?: target.spec
                    }
                    inodeSets += inode to set
                }
            }
            // Ids, in the order the nodes were made.
            for (node in nodes) node.id = nextId++
            for ((inode, set) in inodeSets) {
                val renamed = "iNode${inode.id}"
                inode.parent!!.children[identity(renamed)] = inode
                inodeNames[inode] = renamed
                inode.special = set.size.toLong()
                inode.firstLink = set.first().id
                for ((i, member) in set.withIndex()) {
                    member.special = inode.id
                    member.chain = (if (i > 0) set[i - 1].id else 0L) to (if (i + 1 < set.size) set[i + 1].id else 0L)
                }
            }
            for (node in nodes) {
                val spec = node.spec
                if (node === privateFolder) continue
                val type = when {
                    node.folder -> EntryType.DIRECTORY
                    inodeNames.containsKey(node) -> EntryType.FILE
                    node.fileType == HLNK -> EntryType.FILE
                    else -> spec?.type ?: EntryType.FILE
                }
                val modeSpec = if (node.fileType == HLNK) inodeOf(node)?.spec ?: spec else spec
                val permissions = modeSpec?.mode ?: when (type) {
                    EntryType.DIRECTORY -> 0x1ED
                    EntryType.SYMBOLIC_LINK -> 0x1ED
                    else -> 0x1A4
                }
                node.mode = permissions or TYPE_BITS.getValue(type)
                for (time in listOfNotNull(spec?.lastModified, spec?.created, spec?.statusChanged, spec?.lastAccessed)) {
                    if (time.epochSeconds in MIN_TIME..MAX_TIME) latest = maxOf(latest, time.epochSeconds)
                }
            }
        }

        private fun inodeOf(link: Node): Node? = inodeOfLink[link]

        private fun nameOf(node: Node): String = inodeNames[node] ?: node.name

        private fun find(path: String): Node? {
            var node = root
            for (part in path.split('/')) node = node.children[identity(stored(part, path))] ?: return null
            return node
        }

        /** The name two entries of one folder must not share: the name itself, case folded on HFS+. */
        private fun identity(name: String): String = if (options.caseSensitive) name else buildString {
            for (c in name) {
                val f = HfsNames.fold(c)
                if (f != 0) append(f.toChar())
            }
        }

        /** A path component as the catalog stores it: decomposed, `:` as `/`. */
        private fun stored(part: String, name: String): String {
            val s = HfsNames.decompose(part).replace(':', '/')
            if (s.length > 255) fail("a name of ${s.length} UTF-16 units is longer than 255", name)
            return s
        }

        private fun checkDropped(spec: EntrySpec) {
            val bad = listOfNotNull(spec.lastModified, spec.created, spec.statusChanged, spec.lastAccessed).any { it.epochSeconds !in MIN_TIME..MAX_TIME }
            val dropped = listOfNotNull(
                "ownerName".takeIf { spec.ownerName != null }, "groupName".takeIf { spec.groupName != null },
                "windowsAttributes".takeIf { spec.windowsAttributes != null }, "comment".takeIf { spec.comment != null },
                "a time outside 1904 to 2040".takeIf { bad },
                "uid".takeIf { (spec.uid ?: 0) > 0xFFFFFFFFL }, "gid".takeIf { (spec.gid ?: 0) > 0xFFFFFFFFL },
            )
            if (dropped.isNotEmpty()) throw ArchiveFormatException("HFS+ cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = spec.name)
        }

        // ---- Layout ----

        private fun blocksOf(bytes: Long): Long = (bytes + blockSize - 1) / blockSize

        private fun layout() {
            // Nodes of 4 KiB, or a block up to 32 KiB, the largest a node can be; a tree fills whole blocks.
            val nodeSize = blockSize.coerceIn(NODE_SIZE, 32768)
            fun padded(nodes: Int): Int = (blocksOf(nodes.toLong() * nodeSize) * blockSize / nodeSize).toInt()
            // The trees' sizes do not depend on where forks go, so count nodes first, then place.
            catalogNodes = padded(Btree(catalogRecords(), nodeSize, CATALOG_KEY, variableIndex = true).nodes)
            attributesNodes = padded(Btree(attributeRecords(), nodeSize, ATTRIBUTE_KEY, variableIndex = true).nodes)
            extentsNodes = padded(Btree(emptyList(), nodeSize, EXTENT_KEY, variableIndex = false).nodes)
            val treeBlocks = (catalogNodes + attributesNodes + extentsNodes).toLong() * nodeSize / blockSize
            val forkBlocks = forks.sumOf { blocksOf(it.size) }
            val reserved = blocksOf(1024L + 512) // the boot blocks and the volume header
            val tail = blocksOf(1024L) // the alternate header and the 512 bytes after it
            // The allocation file covers every block, itself included.
            var total = reserved + treeBlocks + forkBlocks + tail
            while (true) {
                val bitmap = blocksOf((total + 7) / 8)
                val needed = reserved + bitmap + treeBlocks + forkBlocks + tail
                if (needed <= total) { bitmapBlocks = bitmap; break }
                total = needed
            }
            options.size?.let { wanted ->
                val blocks = wanted / blockSize
                if (blocks < total) fail("the entries need ${total * blockSize} B, more than the size $wanted")
                total = blocks
                bitmapBlocks = blocksOf((total + 7) / 8)
                if (reserved + bitmapBlocks + treeBlocks + forkBlocks + tail > total) fail("the entries need more than the size $wanted")
            }
            if (total > 0xFFFFFFFFL) fail("a volume of $total blocks has more than 2^32")
            totalBlocks = total
            var next = reserved + bitmapBlocks
            extentsStart = next; next += extentsNodes.toLong() * nodeSize / blockSize
            catalogStart = next; next += catalogNodes.toLong() * nodeSize / blockSize
            attributesStart = next; next += attributesNodes.toLong() * nodeSize / blockSize
            for (fork in forks) {
                fork.blocks = blocksOf(fork.size)
                fork.start = if (fork.blocks == 0L) 0L else next
                next += fork.blocks
            }
            usedBlocks = next + tail
            catalogTree = Btree(catalogRecords(), nodeSize, CATALOG_KEY, variableIndex = true).layout(catalogNodes, 0, if (options.caseSensitive) 0xBC else 0xCF)
            attributesTree = Btree(attributeRecords(), nodeSize, ATTRIBUTE_KEY, variableIndex = true).layout(attributesNodes, 0xFF, 0)
            extentsTree = Btree(emptyList(), nodeSize, EXTENT_KEY, variableIndex = false).layout(extentsNodes, 0, 0)
            this.nodeSize = nodeSize
        }


        // ---- Catalog ----

        private fun hfsTime(time: ArchiveTime?): Long {
            val seconds = time?.epochSeconds ?: return 0L
            return if (seconds in MIN_TIME..MAX_TIME) seconds + MAC_EPOCH_OFFSET else 0L
        }

        private fun catalogRecords(): List<Record> {
            val records = ArrayList<Triple<Long, String, Record>>()
            fun key(parent: Long, name: String): ByteArray {
                val u = uni(name)
                return ByteArray(6 + u.size).also { be16(it, 0, 4 + u.size); be32(it, 2, parent); u.copyInto(it, 6) }
            }
            fun thread(type: Int, parent: Long, name: String): ByteArray {
                val u = uni(name)
                return ByteArray(8 + u.size).also { be16(it, 0, type); be32(it, 4, parent); u.copyInto(it, 8) }
            }
            records += Triple(1L, root.name, Record(key(1, root.name), folderRecord(root)))
            records += Triple(2L, "", Record(key(2, ""), thread(FOLDER_THREAD, 1, root.name)))
            for (node in nodes) {
                val name = nameOf(node)
                val parent = node.parent!!.id
                records += Triple(parent, name, Record(key(parent, name), if (node.folder) folderRecord(node) else fileRecord(node)))
                records += Triple(node.id, "", Record(key(node.id, ""), thread(if (node.folder) FOLDER_THREAD else FILE_THREAD, parent, name)))
            }
            records.sortWith { a, b -> if (a.first != b.first) a.first.compareTo(b.first) else compare(a.second, b.second) }
            return records.map { it.third }
        }

        private fun dates(r: ByteArray, spec: EntrySpec?) {
            val modified = if (spec == null) volumeTime else hfsTime(spec.lastModified)
            be32(r, 12, hfsTime(spec?.created).takeIf { it != 0L } ?: modified)
            be32(r, 16, modified)
            be32(r, 20, hfsTime(spec?.statusChanged).takeIf { it != 0L } ?: modified)
            be32(r, 24, hfsTime(spec?.lastAccessed).takeIf { it != 0L } ?: modified)
        }

        private fun bsd(r: ByteArray, node: Node, spec: EntrySpec?) {
            be32(r, 32, (spec?.uid ?: 0).coerceAtMost(0xFFFFFFFFL))
            be32(r, 36, (spec?.gid ?: 0).coerceAtMost(0xFFFFFFFFL))
            r[41] = node.ownerFlags.toByte()
            be16(r, 42, node.mode)
            be32(r, 44, node.special)
        }

        private fun folderRecord(node: Node): ByteArray = ByteArray(88).also { r ->
            be16(r, 0, FOLDER)
            if (node.attributes.isNotEmpty()) be16(r, 2, HAS_ATTRIBUTES)
            be32(r, 4, node.children.size.toLong())
            be32(r, 8, node.id)
            if (node === root) {
                for (k in 0 until 4) be32(r, 12 + 4 * k, volumeTime)
                be16(r, 42, 0x41ED)
            } else {
                dates(r, node.spec)
                bsd(r, node, node.spec)
            }
            be16(r, 56, node.finderFlags)
        }

        private fun fileRecord(node: Node): ByteArray = ByteArray(248).also { r ->
            be16(r, 0, FILE)
            var flags = THREAD_EXISTS
            if (node.attributes.isNotEmpty()) flags = flags or HAS_ATTRIBUTES
            val inode = inodeNames.containsKey(node)
            if (inode || node.chain != null) flags = flags or HAS_LINK_CHAIN
            be16(r, 2, flags)
            if (inode) be32(r, 4, node.firstLink)
            be32(r, 8, node.id)
            val spec = if (node.fileType == HLNK) inodeOf(node)?.spec ?: node.spec else node.spec
            dates(r, spec)
            bsd(r, node, spec)
            // A link's owner and group fields hold the previous and next links of its chain.
            node.chain?.let { (previous, next) -> be32(r, 32, previous); be32(r, 36, next) }
            // A link's creation date is the private folder's, as fsck_hfs checks.
            if (node.fileType == HLNK) be32(r, 12, volumeTime)
            be32(r, 48, node.fileType)
            be32(r, 52, node.creator)
            forkData(r, 88, node.data)
            forkData(r, 168, node.resource)
        }

        private fun forkData(out: ByteArray, at: Int, fork: Fork?) {
            if (fork == null) return
            be64(out, at, fork.size)
            be32(out, at + 12, fork.blocks)
            if (fork.blocks > 0) {
                be32(out, at + 16, fork.start)
                be32(out, at + 20, fork.blocks)
            }
        }

        private fun attributeRecords(): List<Record> {
            val records = ArrayList<Record>()
            val owners = nodes.filter { it.attributes.isNotEmpty() }.sortedBy { it.id }
            for (node in owners) for ((name, value) in node.attributes) {
                val u = uni(name)
                val k = ByteArray(12 + u.size).also { be16(it, 0, 10 + u.size); be32(it, 4, node.id); u.copyInto(it, 12) }
                val v = ByteArray(16 + value.size + (value.size and 1)).also { be32(it, 0, 0x10); be32(it, 12, value.size.toLong()); value.copyInto(it, 16) }
                records += Record(k, v)
            }
            return records
        }

        val volumeTime: Long get() = if (latest == 0L) 0L else latest + MAC_EPOCH_OFFSET

        // ---- Writing ----

        fun write(sink: ByteSink) {
            var written = 0L
            fun put(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
                sink.write(bytes, offset, length)
                written += length
            }
            fun zeros(n: Long) {
                var left = n
                while (left > 0) {
                    val k = minOf(left, ZEROS.size.toLong()).toInt()
                    put(ZEROS, 0, k)
                    left -= k
                }
            }
            val header = volumeHeader()
            // Block 0 onwards: the boot blocks, the header, then zeros to the allocation file.
            zeros(1024)
            put(header)
            zeros(blocksOf(1024L + 512) * blockSize - written)
            put(bitmap())
            zeros(extentsStart * blockSize - written)
            put(extentsTree)
            zeros(catalogStart * blockSize - written)
            put(catalogTree)
            zeros(attributesStart * blockSize - written)
            put(attributesTree)
            check(written == attributesStart * blockSize + attributesNodes.toLong() * nodeSize)
            val piece = ByteArray(64 * 1024)
            for (fork in forks) {
                if (fork.blocks == 0L) {
                    if (fork.source().read(ByteArray(1), 0, 1) >= 0) fail("'${fork.name}' has more data than its size 0", fork.name)
                    continue
                }
                zeros(fork.start * blockSize - written)
                val source = fork.source()
                var left = fork.size
                while (left > 0) {
                    val want = minOf(left, piece.size.toLong()).toInt()
                    val n = source.read(piece, 0, want)
                    if (n < 0) fail("'${fork.name}' ended after ${fork.size - left} of ${fork.size} bytes", fork.name)
                    FailStop.checkRead(n, want, "HFS+", fork.name)
                    put(piece, 0, n)
                    left -= n
                }
                if (source.read(ByteArray(1), 0, 1) >= 0) fail("'${fork.name}' has more data than its size ${fork.size}", fork.name)
            }
            zeros(size - 1024 - written)
            put(header)
            zeros(size - written)
        }

        private fun bitmap(): ByteArray {
            val bytes = ByteArray((bitmapBlocks * blockSize).toInt())
            fun mark(from: Long, until: Long) {
                for (b in from until until) bytes[(b / 8).toInt()] = (bytes[(b / 8).toInt()].toInt() or (0x80 ushr (b % 8).toInt())).toByte()
            }
            val tail = blocksOf(1024L)
            mark(0, usedBlocks - tail)
            mark(totalBlocks - tail, totalBlocks)
            return bytes
        }

        private fun volumeHeader(): ByteArray {
            val h = ByteArray(512)
            val treeBytes = { n: Int -> n.toLong() * nodeSize }
            be16(h, 0, if (options.caseSensitive) 0x4858 else 0x482B)
            be16(h, 2, if (options.caseSensitive) 5 else 4)
            be32(h, 4, 1L shl 8) // unmounted cleanly
            be32(h, 8, 0x31302E30) // '10.0'
            be32(h, 16, volumeTime) // created (local time on HFS+; written as UTC, no zone known)
            be32(h, 20, volumeTime)
            be32(h, 28, volumeTime)
            be32(h, 32, nodes.count { !it.folder }.toLong())
            be32(h, 36, nodes.count { it.folder }.toLong())
            be32(h, 40, blockSize.toLong())
            be32(h, 44, totalBlocks)
            be32(h, 48, totalBlocks - usedBlocks)
            be32(h, 52, usedBlocks - blocksOf(1024L))
            be32(h, 56, blockSize.toLong())
            be32(h, 60, blockSize.toLong())
            be32(h, 64, nextId)
            be32(h, 68, 1)
            be64(h, 72, 1) // MacRoman text encoding
            special(h, 112, bitmapBlocks * blockSize, bitmapBlocks, blocksOf(1024L + 512), blockSize.toLong())
            special(h, 192, treeBytes(extentsNodes), treeBytes(extentsNodes) / blockSize, extentsStart, treeBytes(extentsNodes))
            special(h, 272, treeBytes(catalogNodes), treeBytes(catalogNodes) / blockSize, catalogStart, treeBytes(catalogNodes))
            special(h, 352, treeBytes(attributesNodes), treeBytes(attributesNodes) / blockSize, attributesStart, treeBytes(attributesNodes))
            return h
        }

        private fun special(h: ByteArray, at: Int, size: Long, blocks: Long, start: Long, clump: Long) {
            be64(h, at, size)
            be32(h, at + 8, clump)
            be32(h, at + 12, blocks)
            be32(h, at + 16, start)
            be32(h, at + 20, blocks)
        }
    }

    // ---- B-trees ----

    private class Record(val key: ByteArray, val data: ByteArray)

    /**
     * A B-tree of [records] (sorted): the header node, the leaves, then each index level up to the
     * root, every level linked left to right.
     */
    private class Btree(val records: List<Record>, val nodeSize: Int, val maxKey: Int, val variableIndex: Boolean) {
        private val levels = ArrayList<List<List<Record>>>()
        val nodes: Int

        init {
            var level = pack(records) { it.key.size + it.data.size }
            if (level.isNotEmpty()) levels += level
            while (level.size > 1) {
                val up = level.map { node -> Record(indexKey(node.first().key), ByteArray(4)) }
                level = pack(up) { it.key.size + 4 }
                levels += level
            }
            nodes = 1 + levels.sumOf { it.size }
            if (nodes + 64 > (nodeSize - 256) * 8) throw ArchiveFormatException("HFS+: a B-tree of $nodes nodes needs map nodes, which the writer does not write")
        }

        private fun indexKey(key: ByteArray): ByteArray = if (variableIndex) key else key.copyOf(maxKey + 2).also { be16(it, 0, maxKey) }

        private fun pack(items: List<Record>, size: (Record) -> Int): List<List<Record>> {
            val out = ArrayList<List<Record>>()
            var current = ArrayList<Record>()
            var used = 14 + 2
            for (r in items) {
                val s = (size(r) + 1) and 1.inv()
                if (used + s + 2 > nodeSize && current.isNotEmpty()) {
                    out += current
                    current = ArrayList()
                    used = 14 + 2
                }
                if (used + s + 2 > nodeSize) throw ArchiveFormatException("HFS+: a B-tree record of $s B does not fit a node")
                current += r
                used += s + 2
            }
            if (current.isNotEmpty()) out += current
            return out
        }

        /** The tree as [total] nodes, those past [nodes] free. */
        fun layout(total: Int, btreeType: Int, compareType: Int): ByteArray {
            val out = ByteArray(total * nodeSize)
            // Node numbers: the header 0, the leaves from 1, then each index level.
            val firstOf = IntArray(levels.size)
            var next = 1
            for ((i, level) in levels.withIndex()) { firstOf[i] = next; next += level.size }
            for ((height, level) in levels.withIndex()) {
                var child = 0
                for ((k, members) in level.withIndex()) {
                    val node = firstOf[height] + k
                    val base = node * nodeSize
                    be32(out, base, if (k + 1 < level.size) node + 1L else 0L)
                    be32(out, base + 4, if (k > 0) node - 1L else 0L)
                    out[base + 8] = if (height == 0) -1 else 0
                    out[base + 9] = (height + 1).toByte()
                    be16(out, base + 10, members.size)
                    var at = 14
                    for ((j, r) in members.withIndex()) {
                        be16(out, base + nodeSize - 2 * (j + 1), at)
                        r.key.copyInto(out, base + at)
                        if (height == 0) {
                            r.data.copyInto(out, base + at + r.key.size)
                            at += r.key.size + r.data.size
                        } else {
                            // The child: the node of the level below that this key starts.
                            be32(out, base + at + r.key.size, firstOf[height - 1] + child.toLong())
                            child++
                            at += r.key.size + 4
                        }
                        if (at % 2 != 0) at++
                    }
                    be16(out, base + nodeSize - 2 * (members.size + 1), at)
                }
            }
            // The header node: header record, user data record, map record.
            out[8] = 1
            be16(out, 10, 3)
            val depth = levels.size
            be16(out, 14, depth)
            be32(out, 16, if (depth == 0) 0L else firstOf[depth - 1].toLong())
            be32(out, 20, records.size.toLong())
            be32(out, 24, if (depth == 0) 0L else 1L)
            be32(out, 28, if (depth == 0) 0L else levels[0].size.toLong())
            be16(out, 32, nodeSize)
            be16(out, 34, maxKey)
            be32(out, 36, total.toLong())
            be32(out, 40, (total - nodes).toLong())
            be32(out, 46, nodeSize.toLong())
            out[50] = btreeType.toByte()
            out[51] = compareType.toByte()
            be32(out, 52, if (variableIndex) 6L else 2L)
            be16(out, nodeSize - 2, 14)
            be16(out, nodeSize - 4, 14 + 106)
            be16(out, nodeSize - 6, 14 + 106 + 128)
            be16(out, nodeSize - 8, nodeSize - 8)
            val mapStart = 14 + 106 + 128
            for (n in 0 until nodes) out[mapStart + n / 8] = (out[mapStart + n / 8].toInt() or (0x80 ushr (n % 8))).toByte()
            return out
        }
    }

    // ---- Names and numbers ----

    private fun uni(name: String): ByteArray = ByteArray(2 + 2 * name.length).also { b ->
        be16(b, 0, name.length)
        for (i in name.indices) be16(b, 2 + 2 * i, name[i].code)
    }

    private fun binaryCompare(a: String, b: String): Int {
        for (i in 0 until minOf(a.length, b.length)) if (a[i] != b[i]) return a[i].code - b[i].code
        return a.length - b.length
    }

    /** HFS+'s order: characters case folded, those that fold to nothing skipped. */
    private fun foldedCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (true) {
            var x = 0
            while (i < a.length && x == 0) x = HfsNames.fold(a[i++])
            var y = 0
            while (j < b.length && y == 0) y = HfsNames.fold(b[j++])
            if (x != y) return x - y
            if (x == 0) return 0
        }
    }

    private fun be16(out: ByteArray, at: Int, v: Int) { out[at] = (v shr 8).toByte(); out[at + 1] = v.toByte() }
    private fun be32(out: ByteArray, at: Int, v: Long) { be16(out, at, (v shr 16).toInt()); be16(out, at + 2, v.toInt()) }
    private fun be64(out: ByteArray, at: Int, v: Long) { be32(out, at, v ushr 32); be32(out, at + 4, v) }

    private const val NODE_SIZE = 4096
    private const val CATALOG_KEY = 516
    private const val ATTRIBUTE_KEY = 266
    private const val EXTENT_KEY = 10
    private const val FOLDER = 1
    private const val FILE = 2
    private const val FOLDER_THREAD = 3
    private const val FILE_THREAD = 4
    private const val THREAD_EXISTS = 0x0002
    private const val HAS_ATTRIBUTES = 0x0004
    private const val HAS_LINK_CHAIN = 0x0020
    private const val SLNK = 0x736C6E6BL
    private const val RHAP = 0x72686170L
    private const val HLNK = 0x686C6E6BL
    private const val HFSP = 0x6866732BL
    private const val MAC_EPOCH_OFFSET = 2_082_844_800L
    private const val MIN_TIME = -2_082_844_800L + 1
    private const val MAX_TIME = 0xFFFFFFFFL - 2_082_844_800L
    private const val PRIVATE_FILES = "\u0000\u0000\u0000\u0000HFS+ Private Data"
    private val ZEROS = ByteArray(64 * 1024)
    private val TYPE_BITS = mapOf(
        EntryType.FILE to 0x8000, EntryType.DIRECTORY to 0x4000, EntryType.SYMBOLIC_LINK to 0xA000,
        EntryType.CHARACTER_DEVICE to 0x2000, EntryType.BLOCK_DEVICE to 0x6000, EntryType.FIFO to 0x1000,
        EntryType.SOCKET to 0xC000, EntryType.HARD_LINK to 0x8000,
    )
}
