package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.archive.ExtentIndex
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyInto
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException

/** A fork of an HFS+ file: its logical size and the allocation-block extents that hold it. */
internal class HfsFork(val size: Long, val extents: List<LongArray>) {
    /** The extents' places in the fork, in blocks. */
    val index: ExtentIndex by lazy(LazyThreadSafetyMode.NONE) { ExtentIndex(LongArray(extents.size) { extents[it][1] }) }
}

/** How a listed HFS+ entry reads. */
internal class HfsItem(
    /** The fork whose bytes are the entry's, or null. */
    val fork: HfsFork?,
    /** Bytes the entry reads as directly: a link target. */
    val bytes: ByteArray?,
    /** The `com.apple.decmpfs` attribute of a compressed file, and its resource fork. */
    val decmpfs: ByteArray? = null,
    val resource: HfsFork? = null,
)

/**
 * An HFS+ or HFSX volume (Apple Technical Note TN1150), plain or wrapped in an HFS volume: the
 * volume header at byte 1024, the catalog B-tree, the extents overflow B-tree for fragmented
 * forks, and the attributes B-tree for extended attributes and `decmpfs` compression. The
 * listing is every folder and file below the root, depth first, with `:rsrc` entries for
 * nonempty resource forks. Hard links read their `iNode` file; the private folders that hold
 * those, and the journal files, are not listed.
 */
internal class HfsVolume(private val source: RandomAccessSource, private val limits: ArchiveLimits) {
    private val start: Long
    private val blockSize: Long
    private val totalBlocks: Long
    val entries: List<ArchiveEntry>
    val items: List<HfsItem>
    private val overflow = HashMap<Long, MutableList<LongArray>>()

    init {
        if (source.size < 1536) fail("volume is shorter than its header", 0)
        var header = source.readFully(1024, 512)
        var at = 0L
        if (u16(header, 0) == SIG_HFS) {
            // An HFS wrapper: the HFS+ volume is the embedded extent.
            if (u16(header, 0x7C) != SIG_HFS_PLUS) throw ArchiveUnsupportedException("DMG: HFS (Mac OS Standard) volumes are not supported", 1024)
            val allocationSize = u32(header, 0x14)
            val firstBlock = u16(header, 0x1C).toLong()
            val embedStart = u16(header, 0x7E).toLong()
            if (allocationSize <= 0 || allocationSize % 512 != 0L) fail("HFS wrapper has an allocation block size of $allocationSize", 1024 + 0x14)
            at = firstBlock * 512 + embedStart * allocationSize
            if (at < 0 || at > source.size - 1536) fail("embedded HFS+ volume lies outside the image", 1024 + 0x7E)
            header = source.readFully(at + 1024, 512)
        }
        val signature = u16(header, 0)
        if (signature != SIG_HFS_PLUS && signature != SIG_HFSX) fail("missing HFS+ volume signature", at + 1024)
        start = at
        blockSize = u32(header, 40)
        totalBlocks = u32(header, 44)
        if (blockSize < 512 || blockSize > (1L shl 20) || blockSize and (blockSize - 1) != 0L) fail("allocation block size is $blockSize", at + 1064)
        val journaled = u32(header, 4) and (1L shl 13) != 0L
        val extentsFork = fork(header, 192, EXTENTS_ID, 0, false)
        val catalogFork = fork(header, 272, CATALOG_ID, 0, false)
        val attributesFork = fork(header, 352, ATTRIBUTES_ID, 0, false)

        // The extents overflow tree first: the catalog and attributes files may need it.
        leaves(extentsFork, "extents") { node, offset, keyLength ->
            if (keyLength < 10) fail("extents key is $keyLength bytes")
            val forkType = node[offset + 2].toInt() and 0xFF
            val fileId = u32(node, offset + 4)
            val startBlock = u32(node, offset + 8)
            val data = offset + 2 + keyLength
            if (data + 64 > node.size) fail("extents record runs past its node")
            val list = overflow.getOrPut((fileId shl 8) or forkType.toLong()) { ArrayList() }
            if ((list.size + 2L) * 8 > limits.maxSegments) throw DecompressionBombException("DMG: HFS+ file $fileId has more than ${limits.maxSegments} extents", null, null, null)
            list += longArrayOf(startBlock) + LongArray(16) { u32(node, data + 4 * it) }
        }
        for (list in overflow.values) list.sortBy { it[0] }
        val catalog = withOverflow(catalogFork, CATALOG_ID, 0)
        val attributes = if (attributesFork.size > 0) withOverflow(attributesFork, ATTRIBUTES_ID, 0) else null

        // Inline attributes by file: names and values, at most a few KiB each.
        val attributeMap = HashMap<Long, MutableList<Pair<String, ByteArray>>>()
        var attributeBytes = 0L
        if (attributes != null) {
            leaves(attributes, "attributes") { node, offset, keyLength ->
                if (keyLength < 12) fail("attributes key is $keyLength bytes")
                val fileId = u32(node, offset + 4)
                val startBlock = u32(node, offset + 8)
                val nameLength = u16(node, offset + 12)
                if (14 + 2 * nameLength > keyLength + 2) fail("attribute name runs past its key")
                val name = utf16(node, offset + 14, nameLength)
                val data = offset + 2 + keyLength
                if (data + 4 > node.size) fail("attribute record runs past its node")
                if (u32(node, data) == ATTR_INLINE && startBlock == 0L) {
                    if (data + 16 > node.size) fail("attribute record runs past its node")
                    val size = u32(node, data + 12)
                    if (size > node.size - data - 16) fail("attribute value runs past its node")
                    attributeBytes += size
                    if (attributeBytes > limits.maxDecoderMemory) throw DecompressionBombException("DMG: HFS+ inline attributes exceed maxDecoderMemory", null, null, null)
                    attributeMap.getOrPut(fileId) { ArrayList() } += name to node.copyOfRange(data + 16, data + 16 + size.toInt())
                }
            }
        }

        // The catalog: folders by id, and every record under its parent, in catalog order.
        val folders = HashMap<Long, Pair<Long, String>>()
        val children = HashMap<Long, MutableList<Pair<String, ByteArray>>>()
        var count = 0
        leaves(catalog, "catalog") { node, offset, keyLength ->
            if (keyLength < 6) fail("catalog key is $keyLength bytes")
            val parent = u32(node, offset + 2)
            val nameLength = u16(node, offset + 6)
            if (6 + 2 * nameLength > keyLength) fail("catalog name runs past its key")
            val name = utf16(node, offset + 8, nameLength)
            val data = offset + 2 + keyLength
            if (data + 2 > node.size) fail("catalog record runs past its node")
            val type = u16(node, data)
            val length = when (type) {
                FOLDER -> 88
                FILE -> 248
                else -> return@leaves
            }
            if (data + length > node.size) fail("catalog record runs past its node")
            limits.checkEntryCount(++count)
            val record = node.copyOfRange(data, data + length)
            if (type == FOLDER) folders[u32(record, 8)] = parent to name
            children.getOrPut(parent) { ArrayList() } += name to record
        }

        // Hard-link targets live in the private data folder as iNode<number>.
        val rootChildren = children[ROOT_ID].orEmpty()
        val privateId = rootChildren.firstOrNull { it.first == PRIVATE_FILES && u16(it.second, 0) == FOLDER }?.let { u32(it.second, 8) }
        val directoryLinksId = rootChildren.firstOrNull { it.first == PRIVATE_FOLDERS && u16(it.second, 0) == FOLDER }?.let { u32(it.second, 8) }
        val inodes = HashMap<Long, ByteArray>()
        if (privateId != null) {
            for ((name, record) in children[privateId].orEmpty()) {
                if (u16(record, 0) == FILE && name.startsWith("iNode")) name.substring(5).toLongOrNull()?.let { inodes[it] = record }
            }
        }

        val list = ArrayList<ArchiveEntry>()
        val readers = ArrayList<HfsItem>()
        // Hard links to one iNode share its resolved forks and link target; a CNID listed twice
        // is refused. Kept link targets count against maxDecoderMemory.
        val forksById = HashMap<Long, Pair<HfsFork, HfsFork>>()
        val targetsById = HashMap<Long, ByteArray>()
        val listedIds = HashSet<Long>()
        var targetBytes = 0L
        // Depth first from the root folder, each folder before its contents.
        val stack = ArrayList<Pair<Long, String>>()
        stack += ROOT_ID to ""
        val visited = HashSet<Long>()
        while (stack.isNotEmpty()) {
            val (folder, prefix) = stack.removeAt(stack.size - 1)
            if (!visited.add(folder)) fail("catalog folder $folder is its own ancestor")
            val pending = ArrayList<Pair<Long, String>>()
            for ((rawName, record) in children[folder].orEmpty()) {
                if (folder == ROOT_ID && (rawName == PRIVATE_FILES || rawName == PRIVATE_FOLDERS)) continue
                if (folder == ROOT_ID && journaled && (rawName == ".journal" || rawName == ".journal_info_block")) continue
                if (rawName.isEmpty()) fail("catalog has an empty name")
                val name = rawName.replace('/', ':')
                val path = prefix + name
                if (u16(record, 0) == FOLDER) {
                    val id = u32(record, 8)
                    list += entry("$path/", 0, record, true, null, attributeMap[id])
                    readers += HfsItem(null, ByteArray(0))
                    pending += id to "$path/"
                    continue
                }
                var file = record
                val fileType = u32(record, 48)
                val creator = u32(record, 52)
                if (fileType == HLNK && creator == HFS_PLUS_CREATOR) {
                    file = inodes[u32(record, 44)] ?: fail("hard link '$path' names a missing iNode ${u32(record, 44)}")
                } else if (fileType == FDRP && creator == MACS && directoryLinksId != null) {
                    // A directory hard link: listed as the folder it names, without its contents.
                    list += entry("$path/", 0, record, true, null, null)
                    readers += HfsItem(null, ByteArray(0))
                    continue
                }
                val id = u32(file, 8)
                if (file === record && !listedIds.add(id)) fail("catalog lists file $id twice")
                val attrs = attributeMap[id]
                val mode = u16(file, 42)
                val (data, resource) = forksById.getOrPut(id) { fork(file, 88, id, 0, true) to fork(file, 168, id, 0xFF, true) }
                val compressed = (file[41].toInt() and UF_COMPRESSED) != 0
                val decmpfs = if (compressed) attrs?.firstOrNull { it.first == DECMPFS }?.second else null
                when {
                    mode and 0xF000 == 0xA000 || (fileType == SLNK && creator == RHAP) -> {
                        if (data.size > MAX_LINK) fail("symbolic link '$path' has a target of ${data.size} bytes")
                        val target = targetsById.getOrPut(id) { ByteArray(data.size.toInt()).also { readFork(data, 0, it) } }
                        // Kept as bytes and as text, per name.
                        targetBytes += 3L * target.size
                        if (targetBytes > limits.maxDecoderMemory) throw DecompressionBombException("DMG: HFS+ link targets exceed maxDecoderMemory", null, null, null)
                        list += entry(path, target.size.toLong(), file, false, target.decodeToString(), attrs)
                        readers += HfsItem(null, target)
                    }
                    decmpfs != null -> {
                        if (decmpfs.size < 16 || u32le(decmpfs, 0) != DECMPFS_MAGIC) fail("'$path' has a damaged decmpfs attribute")
                        val size = u64le(decmpfs, 8)
                        if (size < 0) fail("'$path' has a decmpfs size of $size")
                        list += entry(path, size, file, false, null, attrs, codecOf(u32le(decmpfs, 4)))
                        readers += HfsItem(null, null, decmpfs, resource)
                    }
                    else -> {
                        list += entry(path, if (mode and 0xF000 == 0x8000 || mode == 0) data.size else 0, file, false, null, attrs)
                        readers += HfsItem(if (mode and 0xF000 == 0x8000 || mode == 0) data else null, if (mode and 0xF000 == 0x8000 || mode == 0) null else ByteArray(0))
                        if (resource.size > 0) {
                            list += ArchiveEntry("$path:rsrc", resource.size, false) {
                                streamOf = path
                                compressedSize = resource.size
                            }.locatedAt(start + firstBlock(resource))
                            readers += HfsItem(resource, null)
                        }
                    }
                }
                limits.checkEntryCount(list.size)
            }
            for (child in pending.asReversed()) stack += child
        }
        entries = list
        items = readers
    }

    private fun firstBlock(fork: HfsFork): Long = (fork.extents.firstOrNull()?.get(0) ?: 0L) * blockSize

    private fun codecOf(type: Long): CodecId = when (type) {
        3L, 4L -> CodecId.ZLIB
        7L, 8L -> Lzfse.LZVN_ID
        11L, 12L -> Lzfse.ID
        else -> CodecId.STORE
    }

    private fun entry(
        name: String, size: Long, record: ByteArray, directory: Boolean, link: String?, attrs: List<Pair<String, ByteArray>>?,
        codec: CodecId = CodecId.STORE,
    ): ArchiveEntry {
        val mode = u16(record, 42)
        return ArchiveEntry(name, size, directory) {
            compressedSize = size
            this.codec = codec
            time(u32(record, 12))?.let { created = it }
            time(u32(record, 16))?.let { lastModified = it }
            time(u32(record, 20))?.let { statusChanged = it }
            time(u32(record, 24))?.let { lastAccessed = it }
            if (mode != 0) unixMode = mode
            uid = u32(record, 32)
            gid = u32(record, 36)
            if (mode and 0xF000 == 0x2000 || mode and 0xF000 == 0x6000) {
                val rdev = u32(record, 44)
                deviceMajor = (rdev ushr 24) and 0xFF
                deviceMinor = rdev and 0xFFFFFF
            }
            if (link != null) {
                isSymbolicLink = true
                linkTarget = link
            }
            val visible = attrs?.filter { it.first != DECMPFS }
            if (!visible.isNullOrEmpty()) xattrs = visible.associate { it.first to it.second }
        }.locatedAt(start + if (directory) 0 else u32(record, 88 + 16) * blockSize)
    }

    /** HFS+ dates count seconds from 1904-01-01 UTC; 0 is unset. */
    private fun time(value: Long): ArchiveTime? = if (value == 0L) null else ArchiveTime(value - MAC_EPOCH_OFFSET, 0)

    /** The fork at [at] in [record]: its size and its first eight extents, then any in the overflow tree. */
    private fun fork(record: ByteArray, at: Int, fileId: Long, forkType: Int, overflowing: Boolean): HfsFork {
        val size = u64(record, at)
        val blocks = u32(record, at + 12)
        if (size < 0 || size > blocks * blockSize) fail("fork of file $fileId is $size bytes in $blocks blocks")
        val extents = ArrayList<LongArray>()
        var covered = 0L
        for (i in 0 until 8) {
            val first = u32(record, at + 16 + 8 * i)
            val count = u32(record, at + 20 + 8 * i)
            if (count == 0L) continue
            extents += longArrayOf(first, count)
            covered += count
        }
        val fork = HfsFork(size, extents)
        return if (overflowing && covered < blocks) withOverflow(fork, fileId, forkType, blocks) else fork
    }

    private fun withOverflow(fork: HfsFork, fileId: Long, forkType: Int, blocks: Long = -1): HfsFork {
        val records = overflow[(fileId shl 8) or forkType.toLong()] ?: return fork
        val extents = ArrayList(fork.extents)
        var covered = extents.sumOf { it[1] }
        for (record in records) {
            if (record[0] != covered) continue
            for (i in 0 until 8) {
                val count = record[2 + 2 * i]
                if (count == 0L) continue
                extents += longArrayOf(record[1 + 2 * i], count)
                if (extents.size > limits.maxSegments) throw DecompressionBombException("DMG: HFS+ file $fileId has more than ${limits.maxSegments} extents", null, null, null)
                covered += count
            }
        }
        if (blocks >= 0 && covered < blocks) fail("fork of file $fileId has $covered of its $blocks blocks")
        return HfsFork(fork.size, extents)
    }

    /** Read [fork]'s bytes from [offset] into [into], which must lie within the fork. */
    private fun readFork(fork: HfsFork, offset: Long, into: ByteArray) {
        if (into.isEmpty()) return
        var done = 0
        var i = fork.index.find(offset / blockSize)
        while (i in fork.extents.indices && done < into.size) {
            val (first, count) = fork.extents[i]
            val within = offset + done - fork.index.start(i) * blockSize
            val n = minOf(count * blockSize - within, (into.size - done).toLong()).toInt()
            val at = start + first * blockSize + within
            if (first + count > totalBlocks || at + n > source.size) fail("extent of $count blocks at block $first lies outside the volume")
            source.readFullyInto(at, into, n, done)
            done += n
            i++
        }
        if (done < into.size) fail("fork ends before its ${fork.size} bytes")
    }

    /** Stream [fork]'s logical bytes to [sink]. */
    fun copyFork(fork: HfsFork, sink: ByteSink, limits: ArchiveLimits): Long {
        limits.checkOutputSize(fork.size)
        val piece = ByteArray(minOf(fork.size, 1L shl 20).toInt().coerceAtLeast(1))
        var offset = 0L
        while (offset < fork.size) {
            val n = minOf(piece.size.toLong(), fork.size - offset).toInt()
            val part = if (n == piece.size) piece else ByteArray(n)
            readFork(fork, offset, part)
            sink.write(part, 0, n)
            offset += n
        }
        return fork.size
    }

    /** Read a listed entry's bytes to [sink]. */
    fun read(item: HfsItem, size: Long, sink: ByteSink, limits: ArchiveLimits): Long {
        item.bytes?.let {
            if (it.isNotEmpty()) sink.write(it.copyOf(), 0, it.size)
            return it.size.toLong()
        }
        item.fork?.let { return copyFork(it, sink, limits) }
        val attribute = item.decmpfs ?: return 0
        limits.checkOutputSize(size)
        return Decmpfs(attribute, item.resource, size, sink, limits).run()
    }

    /** One compressed file: its `decmpfs` attribute and, for types 4, 8 and 12, its resource fork's blocks. */
    private inner class Decmpfs(
        private val attribute: ByteArray, private val resource: HfsFork?, private val size: Long,
        private val sink: ByteSink, private val limits: ArchiveLimits,
    ) {
        private var written = 0L

        fun run(): Long {
            val type = u32le(attribute, 4)
            val inline = attribute.copyOfRange(16, attribute.size)
            when (type) {
                1L -> emit(inline)
                3L -> emit(zlib(inline, size))
                7L -> emit(lzvn(inline, size))
                11L -> emit(lzfse(inline, size))
                4L -> zlibBlocks()
                8L, 12L -> offsetTableBlocks(type == 12L)
                else -> throw ArchiveUnsupportedException("DMG: HFS+ decmpfs compression type $type is not supported")
            }
            if (written != size) fail("compressed file decodes to $written bytes, not its $size")
            return written
        }

        private fun emit(bytes: ByteArray) {
            if (written + bytes.size > size) fail("compressed file decodes to more than its $size bytes")
            if (bytes.isNotEmpty()) sink.write(bytes, 0, bytes.size)
            written += bytes.size
        }

        /** A block's size is bounded by the file's, so its ratio is not checked. */
        private fun limitsFor(expected: Long): ArchiveLimits = limits.copy { maxUncompressedBytes = expected; maxCompressionRatio = Int.MAX_VALUE }

        private fun zlib(block: ByteArray, expected: Long): ByteArray = when {
            block.isEmpty() -> block
            block[0].toInt() and 0x0F == 0x0F -> block.copyOfRange(1, block.size)
            else -> FlateCodecs.ZLIB.decompress(block, limitsFor(expected))
        }

        private fun lzvn(block: ByteArray, expected: Long): ByteArray = when {
            block.isEmpty() -> block
            block[0].toInt() == 0x06 -> block.copyOfRange(1, block.size)
            else -> Lzfse.decompressLzvn(block, limitsFor(expected))
        }

        private fun lzfse(block: ByteArray, expected: Long): ByteArray = when {
            block.isEmpty() -> block
            block[0].toInt() == 0x06 -> block.copyOfRange(1, block.size)
            else -> Lzfse.decompress(block, limitsFor(expected))
        }

        private fun resourceFork(): HfsFork {
            val fork = resource ?: fail("compressed file has no resource fork")
            if (fork.size > MAX_RESOURCE) {
                throw DecompressionBombException("DMG: a ${fork.size} B compressed resource fork exceeds the reader's limits", null, null, null)
            }
            return fork
        }

        private fun piece(fork: HfsFork, offset: Long, length: Long): ByteArray {
            if (offset < 0 || length < 0 || offset > fork.size || length > fork.size - offset) fail("compressed block lies outside the resource fork")
            if (length > MAX_BLOCK_PACKED) fail("compressed block of $length bytes")
            return ByteArray(length.toInt()).also { readFork(fork, offset, it) }
        }

        /** Type 4: a resource fork whose first resource is a table of zlib blocks of 64 KiB each. */
        private fun zlibBlocks() {
            val fork = resourceFork()
            if (fork.size < 0x108) fail("compressed resource fork is too short")
            val head = piece(fork, 0, 4)
            val dataOffset = u32(head, 0)
            val base = dataOffset + 4
            val countBytes = piece(fork, base, 4)
            val count = u32le(countBytes, 0)
            if (count > (fork.size - base) / 8 || count > size / BLOCK + 1) fail("compressed resource fork lists $count blocks")
            val table = piece(fork, base + 4, count * 8)
            for (i in 0 until count.toInt()) {
                val offset = u32le(table, 8 * i)
                val length = u32le(table, 8 * i + 4)
                emit(zlib(piece(fork, base + offset, length), minOf(size - written, BLOCK)))
            }
        }

        /** Types 8 and 12: a resource fork that starts with a table of block offsets, LZVN or LZFSE blocks of 64 KiB each. */
        private fun offsetTableBlocks(lzfse: Boolean) {
            val fork = resourceFork()
            if (fork.size < 8) fail("compressed resource fork is too short")
            val first = u32le(piece(fork, 0, 4), 0)
            if (first < 8 || first % 4 != 0L || first > fork.size) fail("compressed resource fork has a table of $first bytes")
            val count = first / 4 - 1
            if (count > size / BLOCK + 1) fail("compressed resource fork lists $count blocks")
            val table = piece(fork, 0, first)
            for (i in 0 until count.toInt()) {
                val from = u32le(table, 4 * i)
                val to = u32le(table, 4 * i + 4)
                if (to < from) fail("compressed resource fork has a block that ends before it starts")
                val expected = minOf(size - written, BLOCK)
                val block = piece(fork, from, to - from)
                emit(if (lzfse) lzfse(block, expected) else lzvn(block, expected))
            }
        }
    }

    /**
     * Visit every record of the leaf nodes of the B-tree in [fork], in key order: [visit] hears
     * the node, the record's offset and its key length.
     */
    private fun leaves(fork: HfsFork, what: String, visit: (ByteArray, Int, Int) -> Unit) {
        if (fork.size == 0L) return
        if (fork.size < 512) fail("$what B-tree is ${fork.size} bytes")
        val first = ByteArray(512).also { readFork(fork, 0, it) }
        if (first[8].toInt() != 1) fail("$what B-tree has no header node")
        val nodeSize = u16(first, 32)
        if (nodeSize < 512 || nodeSize > 32768 || nodeSize and (nodeSize - 1) != 0) fail("$what B-tree node size is $nodeSize")
        val totalNodes = u32(first, 36)
        if (totalNodes * nodeSize > fork.size) fail("$what B-tree has $totalNodes nodes in ${fork.size} bytes")
        var next = u32(first, 24)
        // totalNodes comes from the header and is checked only against the fork's declared
        // size: a chain that loops is caught by the nodes it has visited instead.
        val seen = HashSet<Long>()
        val node = ByteArray(nodeSize)
        while (next != 0L) {
            if (next >= totalNodes) fail("$what B-tree links to node $next of $totalNodes")
            if (!seen.add(next)) fail("$what B-tree leaf chain loops")
            readFork(fork, next * nodeSize, node)
            if (node[8].toInt() != -1) fail("$what B-tree node $next is not a leaf")
            val records = u16(node, 10)
            if (14 + 2 * (records + 1) > nodeSize) fail("$what B-tree node $next has $records records")
            for (i in 0 until records) {
                val offset = u16(node, nodeSize - 2 * (i + 1))
                val end = u16(node, nodeSize - 2 * (i + 2))
                if (offset < 14 || end > nodeSize - 2 * (records + 1) || end <= offset) fail("$what B-tree node $next has a record outside it")
                val keyLength = u16(node, offset)
                if (offset + 2 + keyLength > end) fail("$what B-tree node $next has a key longer than its record")
                visit(node, offset, keyLength)
            }
            next = u32(node, 0)
        }
    }

    private fun utf16(b: ByteArray, at: Int, count: Int): String {
        if (at + 2 * count > b.size) fail("name runs past its node")
        return CharArray(count) { (((b[at + 2 * it].toInt() and 0xFF) shl 8) or (b[at + 2 * it + 1].toInt() and 0xFF)).toChar() }.concatToString()
    }

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("DMG: HFS+ $message", offset)

    companion object {
        const val SIG_HFS = 0x4244
        const val SIG_HFS_PLUS = 0x482B
        const val SIG_HFSX = 0x4858
        private const val ROOT_ID = 2L
        private const val EXTENTS_ID = 3L
        private const val CATALOG_ID = 4L
        private const val ATTRIBUTES_ID = 8L
        private const val FOLDER = 1
        private const val FILE = 2
        private const val ATTR_INLINE = 0x10L
        private const val UF_COMPRESSED = 0x20
        private const val HLNK = 0x686C6E6BL
        private const val HFS_PLUS_CREATOR = 0x6866732BL
        private const val SLNK = 0x736C6E6BL
        private const val RHAP = 0x72686170L
        private const val FDRP = 0x66647270L
        private const val MACS = 0x4D414353L
        private const val DECMPFS = "com.apple.decmpfs"
        private const val DECMPFS_MAGIC = 0x636D7066L
        private const val BLOCK = 65536L
        private const val MAX_LINK = 1L shl 16
        private const val MAX_RESOURCE = 1L shl 31
        private const val MAX_BLOCK_PACKED = 1L shl 20
        private const val MAC_EPOCH_OFFSET = 2_082_844_800L
        private val PRIVATE_FILES = "\u0000\u0000\u0000\u0000HFS+ Private Data"
        private const val PRIVATE_FOLDERS = ".HFS+ Private Directory Data\r"

        /** True if [source] holds an HFS+ or HFSX volume, plain or in an HFS wrapper. */
        fun detect(source: RandomAccessSource, at: Long = 0): Boolean {
            if (source.size - at < 1536) return false
            val header = source.readFully(at + 1024, 128)
            val signature = u16(header, 0)
            if (signature == SIG_HFS_PLUS || signature == SIG_HFSX) return u16(header, 2) in 4..5
            return signature == SIG_HFS && u16(header, 0x7C) == SIG_HFS_PLUS
        }

        fun u16(b: ByteArray, p: Int): Int = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
        fun u32(b: ByteArray, p: Int): Long = (u16(b, p).toLong() shl 16) or u16(b, p + 2).toLong()
        fun u64(b: ByteArray, p: Int): Long = (u32(b, p) shl 32) or u32(b, p + 4)
        fun u32le(b: ByteArray, p: Int): Long =
            (b[p].toLong() and 0xFF) or ((b[p + 1].toLong() and 0xFF) shl 8) or ((b[p + 2].toLong() and 0xFF) shl 16) or ((b[p + 3].toLong() and 0xFF) shl 24)
        fun u64le(b: ByteArray, p: Int): Long = u32le(b, p) or (u32le(b, p + 4) shl 32)
    }
}
