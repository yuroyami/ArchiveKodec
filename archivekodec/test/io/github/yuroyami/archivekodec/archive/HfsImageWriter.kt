package io.github.yuroyami.archivekodec.archive

/**
 * A test-only writer of HFS+ and HFSX volumes, since no installed tool fills one without
 * mounting it. It follows Apple's Technical Note TN1150: a volume header and its alternate, the
 * allocation bitmap, a catalog B-tree with thread records, folder valences and one level of index
 * nodes, an extents overflow B-tree for files given more than eight extents, and an attributes
 * B-tree for inline extended attributes and `com.apple.decmpfs`. Hard links go through the
 * private `iNode` folder as macOS makes them. `fsck.hfsplus -n` accepts what it writes, and
 * `7z x` extracts the same files.
 *
 * Names sort by UTF-16 code unit (HFSX), or with ASCII letters folded (HFS+); tests keep other
 * characters to ones whose folding is themselves.
 */
internal class HfsImageWriter(
    private val blockSize: Int = 4096,
    private val nodeSize: Int = 4096,
    private val hfsx: Boolean = false,
    private val wrapper: Boolean = false,
) {
    private class Node(
        val id: Long, val parent: Long, val name: String, val folder: Boolean,
        val mode: Int, val data: ByteArray, val resource: ByteArray?, val fragments: Int,
        val fileType: Long, val creator: Long, val special: Long, val ownerFlags: Int,
        val times: Long, val uid: Long, val gid: Long,
        val xattrs: Map<String, ByteArray>,
    )

    private val nodes = ArrayList<Node>()
    private val folderIds = HashMap<String, Long>().apply { put("", 2L) }
    private var nextId = 16L
    private var privateFolder: Long? = null

    /** Seconds since 1904, the HFS+ epoch, for 2020-01-02T03:04:05Z. */
    val time: Long = 1_577_934_245L + 2_082_844_800L

    private fun parentOf(path: String): Pair<Long, String> {
        val slash = path.lastIndexOf('/')
        val parent = if (slash < 0) "" else path.substring(0, slash)
        return (folderIds[parent] ?: error("no folder $parent")) to path.substring(slash + 1)
    }

    fun folder(path: String, mode: Int = 0x41ED, xattrs: Map<String, ByteArray> = emptyMap()) {
        val (parent, name) = parentOf(path)
        val id = nextId++
        folderIds[path] = id
        nodes += Node(id, parent, name, true, mode, ByteArray(0), null, 1, 0, 0, 0, 0, time, 501, 20, xattrs)
    }

    fun file(
        path: String, data: ByteArray, mode: Int = 0x81A4, resource: ByteArray? = null, fragments: Int = 1,
        xattrs: Map<String, ByteArray> = emptyMap(), fileType: Long = 0, creator: Long = 0, special: Long = 0, ownerFlags: Int = 0,
    ): Long {
        val (parent, name) = parentOf(path)
        val id = nextId++
        nodes += Node(id, parent, name, false, mode, data, resource, fragments, fileType, creator, special, ownerFlags, time, 501, 20, xattrs)
        return id
    }

    fun symlink(path: String, target: String) {
        file(path, target.encodeToByteArray(), mode = 0xA1ED, fileType = 0x736C6E6B, creator = 0x72686170)
    }

    /** A file stored compressed: its `decmpfs` attribute and, for resource-fork types, the fork. */
    fun compressed(path: String, decmpfs: ByteArray, resource: ByteArray?) {
        file(path, ByteArray(0), resource = resource, xattrs = mapOf("com.apple.decmpfs" to decmpfs), ownerFlags = 0x20)
    }

    /** Hard links [paths] to one file of [data], as macOS makes them: an iNode file in the private folder. */
    fun hardLinks(data: ByteArray, vararg paths: String) {
        val private = privateFolder ?: run {
            val id = nextId++
            nodes += Node(id, 2, PRIVATE, true, 0x416D, ByteArray(0), null, 1, 0, 0, 0, 0x02, time, 0, 0, emptyMap())
            privateFolder = id
            id
        }
        val inode = nextId++
        nodes += Node(inode, private, "iNode$inode", false, 0x81A4, data, null, 1, 0, 0, paths.size.toLong(), 0, time, 501, 20, emptyMap())
        val links = paths.map { file(it, ByteArray(0), fileType = 0x686C6E6B, creator = 0x6866732B, special = inode) }
        // macOS 10.5 link chains: the iNode names its first link, each link its neighbours.
        chains[inode] = 0L to links.first()
        for ((i, id) in links.withIndex()) chains[id] = (if (i > 0) links[i - 1] else 0L) to (if (i + 1 < links.size) links[i + 1] else 0L)
    }

    private val chains = HashMap<Long, Pair<Long, Long>>()

    // ---- Writing ----

    private class Extent(val start: Long, val count: Long)

    private var nextBlock = 0L
    private fun allocate(bytes: Long, pieces: Int = 1): List<Extent> {
        val blocks = (bytes + blockSize - 1) / blockSize
        if (blocks == 0L) return emptyList()
        val result = ArrayList<Extent>()
        val per = maxOf(1L, blocks / pieces)
        var left = blocks
        while (left > 0) {
            val n = if (result.size == pieces - 1) left else minOf(per, left)
            result += Extent(nextBlock, n)
            nextBlock += n + if (pieces > 1) 1 else 0 // a gap keeps fragments apart
            left -= n
        }
        return result
    }

    private fun keyCompare(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        for (i in 0 until n) {
            var x = a[i].code
            var y = b[i].code
            if (!hfsx) {
                if (x in 'A'.code..'Z'.code) x += 32
                if (y in 'A'.code..'Z'.code) y += 32
                if (x == 0) x = 0xFFFF
                if (y == 0) y = 0xFFFF
            }
            if (x != y) return x - y
        }
        return a.length - b.length
    }

    private fun be16(out: ByteArray, at: Int, v: Int) { out[at] = (v shr 8).toByte(); out[at + 1] = v.toByte() }
    private fun be32(out: ByteArray, at: Int, v: Long) { be16(out, at, (v shr 16).toInt()); be16(out, at + 2, v.toInt()) }
    private fun be64(out: ByteArray, at: Int, v: Long) { be32(out, at, v ushr 32); be32(out, at + 4, v) }

    private fun uni(name: String): ByteArray = ByteArray(2 + 2 * name.length).also { b ->
        be16(b, 0, name.length)
        for (i in name.indices) be16(b, 2 + 2 * i, name[i].code)
    }

    private fun forkData(out: ByteArray, at: Int, size: Long, extents: List<Extent>, clump: Long = 0) {
        be64(out, at, size)
        be32(out, at + 8, clump)
        be32(out, at + 12, extents.sumOf { it.count })
        for ((i, e) in extents.take(8).withIndex()) {
            be32(out, at + 16 + 8 * i, e.start)
            be32(out, at + 20 + 8 * i, e.count)
        }
    }

    /** A B-tree record: its key bytes (with the key length), its data, and the key for sorting. */
    private class Record(val key: ByteArray, val data: ByteArray, val sort: Comparable<Any>?)

    /** Lay out a B-tree of [records] (sorted) as header, leaves and one index level; return its nodes. */
    private fun btree(records: List<Record>, maxKey: Int, variableIndex: Boolean, type: Int, compare: Int, totalNodesWanted: Int): ByteArray {
        val leaves = ArrayList<MutableList<Record>>()
        var current = ArrayList<Record>()
        var used = 14
        for (r in records) {
            val size = r.key.size + r.data.size + 2
            if (used + size + 2 > nodeSize && current.isNotEmpty()) {
                leaves += current
                current = ArrayList()
                used = 14
            }
            current += r
            used += size
        }
        if (current.isNotEmpty()) leaves += current
        val index = if (leaves.size > 1) leaves.map { leaf ->
            val key = leaf.first().key
            if (variableIndex) key else key.copyOf(maxKey + 2).also { be16(it, 0, maxKey) }
        } else emptyList()
        val total = maxOf(totalNodesWanted, 1 + leaves.size + (if (index.isNotEmpty()) 1 else 0))
        val out = ByteArray(total * nodeSize)
        // Leaves are nodes 1..n, the index node n+1.
        for ((i, leaf) in leaves.withIndex()) {
            val node = i + 1
            val base = node * nodeSize
            be32(out, base, if (i + 1 < leaves.size) node + 1L else 0L)
            be32(out, base + 4, if (i > 0) node - 1L else 0L)
            out[base + 8] = -1
            out[base + 9] = 1
            be16(out, base + 10, leaf.size)
            var at = 14
            for ((k, r) in leaf.withIndex()) {
                be16(out, base + nodeSize - 2 * (k + 1), at)
                r.key.copyInto(out, base + at)
                r.data.copyInto(out, base + at + r.key.size)
                at += r.key.size + r.data.size
                if (at % 2 != 0) at++
            }
            be16(out, base + nodeSize - 2 * (leaf.size + 1), at)
        }
        if (index.isNotEmpty()) {
            val node = leaves.size + 1
            val base = node * nodeSize
            out[base + 8] = 0
            out[base + 9] = 2
            be16(out, base + 10, index.size)
            var at = 14
            for ((k, key) in index.withIndex()) {
                be16(out, base + nodeSize - 2 * (k + 1), at)
                key.copyInto(out, base + at)
                be32(out, base + at + key.size, k + 1L)
                at += key.size + 4
            }
            be16(out, base + nodeSize - 2 * (index.size + 1), at)
            require(at < nodeSize - 2 * (index.size + 1)) { "index node overflows" }
        }
        // The header node: header record, user data record, map record.
        out[8] = 1
        be16(out, 10, 3)
        be16(out, 14, if (leaves.isEmpty()) 0 else if (index.isNotEmpty()) 2 else 1)
        be32(out, 16, if (leaves.isEmpty()) 0 else if (index.isNotEmpty()) leaves.size + 1L else 1L)
        be32(out, 20, records.size.toLong())
        be32(out, 24, if (leaves.isEmpty()) 0 else 1)
        be32(out, 28, leaves.size.toLong())
        be16(out, 32, nodeSize)
        be16(out, 34, maxKey)
        be32(out, 36, total.toLong())
        val usedNodes = 1 + leaves.size + (if (index.isNotEmpty()) 1 else 0)
        be32(out, 40, (total - usedNodes).toLong())
        be32(out, 46, nodeSize.toLong())
        out[50] = type.toByte()
        out[51] = compare.toByte()
        be32(out, 52, if (variableIndex) 6 else 2)
        be16(out, nodeSize - 2, 14)
        be16(out, nodeSize - 4, 14 + 106)
        be16(out, nodeSize - 6, 14 + 106 + 128)
        val mapStart = 14 + 106 + 128
        be16(out, nodeSize - 8, nodeSize - 8)
        for (n in 0 until usedNodes) out[mapStart + n / 8] = (out[mapStart + n / 8].toInt() or (0x80 ushr (n % 8))).toByte()
        return out
    }

    fun build(): ByteArray {
        // Folder valences and counts.
        val valence = HashMap<Long, Int>()
        for (n in nodes) valence[n.parent] = (valence[n.parent] ?: 0) + 1

        // Blocks: 0 holds the header (and the boot blocks); then bitmap, extents, catalog, attributes.
        nextBlock = (1024L + 512 + blockSize - 1) / blockSize
        val dataBytes = nodes.sumOf { (it.data.size + blockSize) .toLong() + (it.resource?.size ?: 0) + blockSize * (it.fragments + 1L) }
        val estimate = nextBlock + 64 + dataBytes / blockSize + 16L * nodeSize / blockSize * 3 + 8
        val totalBlocks = estimate
        val bitmapBytes = (totalBlocks + 7) / 8
        val bitmap = allocate(bitmapBytes)
        val treeNodes = 16
        val extentsFile = allocate(treeNodes.toLong() * nodeSize)
        val catalogFile = allocate(treeNodes.toLong() * nodeSize)
        val attributesFile = allocate(treeNodes.toLong() * nodeSize)
        val forks = HashMap<Long, Pair<List<Extent>, List<Extent>>>()
        for (n in nodes) {
            if (n.folder) continue
            forks[n.id] = allocate(n.data.size.toLong(), n.fragments) to allocate((n.resource?.size ?: 0).toLong())
        }
        val used = nextBlock
        require(used < totalBlocks - 1) { "volume estimate too small" }
        val image = ByteArray((totalBlocks * blockSize).toInt())

        // Catalog records: the root, every node, and a thread for each.
        val catalog = ArrayList<Pair<Pair<Long, String>, Record>>()
        fun key(parent: Long, name: String): ByteArray {
            val u = uni(name)
            return ByteArray(6 + u.size).also { be16(it, 0, 4 + u.size); be32(it, 2, parent); u.copyInto(it, 6) }
        }
        fun thread(type: Int, parent: Long, name: String): ByteArray {
            val u = uni(name)
            return ByteArray(8 + u.size).also { be16(it, 0, type); be32(it, 4, parent); u.copyInto(it, 8) }
        }
        fun bsd(out: ByteArray, n: Node?) {
            be32(out, 32, n?.uid ?: 501)
            be32(out, 36, n?.gid ?: 20)
            out[40] = 0
            out[41] = (n?.ownerFlags ?: 0).toByte()
            be16(out, 42, n?.mode ?: 0x41ED)
            be32(out, 44, n?.special ?: 0)
        }
        fun folderRecord(id: Long, n: Node?): ByteArray = ByteArray(88).also { r ->
            be16(r, 0, 1)
            if (n != null && n.xattrs.isNotEmpty()) be16(r, 2, 0x0004)
            be32(r, 4, (valence[id] ?: 0).toLong())
            be32(r, 8, id)
            for (k in 0 until 5) be32(r, 12 + 4 * k, time)
            bsd(r, n)
            if (n?.name == PRIVATE) be16(r, 56, 0x5000) // invisible, name locked
        }
        val rootName = "Test Volume"
        catalog += (1L to rootName) to Record(key(1, rootName), folderRecord(2, null), null)
        catalog += (2L to "") to Record(key(2, ""), thread(3, 1, rootName), null)
        for (n in nodes) {
            val data = if (n.folder) folderRecord(n.id, n) else ByteArray(248).also { r ->
                be16(r, 0, 2)
                var flags = 0x0002 // thread exists
                if (n.xattrs.isNotEmpty()) flags = flags or 0x0004
                be16(r, 2, flags)
                be32(r, 8, n.id)
                for (k in 0 until 5) be32(r, 12 + 4 * k, time)
                bsd(r, n)
                // A link's owner and group fields hold its previous and next links; the iNode names the first.
                chains[n.id]?.let { (first, second) ->
                    be16(r, 2, flags or 0x0020)
                    if (n.fileType == 0x686C6E6BL) { be32(r, 32, first); be32(r, 36, second) } else be32(r, 4, second)
                }
                be32(r, 48, n.fileType)
                be32(r, 52, n.creator)
                val (d, rs) = forks.getValue(n.id)
                forkData(r, 88, n.data.size.toLong(), d)
                forkData(r, 168, (n.resource?.size ?: 0).toLong(), rs)
            }
            catalog += (n.parent to n.name) to Record(key(n.parent, n.name), data, null)
            catalog += (n.id to "") to Record(key(n.id, ""), thread(if (n.folder) 3 else 4, n.parent, n.name), null)
        }
        catalog.sortWith { a, b -> if (a.first.first != b.first.first) a.first.first.compareTo(b.first.first) else keyCompare(a.first.second, b.first.second) }

        // Extents overflow records for fragmented forks.
        val extents = ArrayList<Record>()
        for (n in nodes) {
            if (n.folder) continue
            val (d, _) = forks.getValue(n.id)
            var startBlock = d.take(8).sumOf { it.count }
            for (group in d.drop(8).chunked(8)) {
                val k = ByteArray(12).also { be16(it, 0, 10); it[2] = 0; be32(it, 4, n.id); be32(it, 8, startBlock) }
                val v = ByteArray(64)
                for ((i, e) in group.withIndex()) { be32(v, 8 * i, e.start); be32(v, 8 * i + 4, e.count) }
                extents += Record(k, v, null)
                startBlock += group.sumOf { it.count }
            }
        }

        // Inline attributes.
        val attributes = ArrayList<Pair<Pair<Long, String>, Record>>()
        for (n in nodes) for ((name, value) in n.xattrs) {
            val u = uni(name)
            val k = ByteArray(12 + u.size).also { be16(it, 0, 10 + u.size); be32(it, 4, n.id); u.copyInto(it, 12) }
            val v = ByteArray(16 + value.size + (value.size and 1)).also { be32(it, 0, 0x10); be32(it, 12, value.size.toLong()); value.copyInto(it, 16) }
            attributes += (n.id to name) to Record(k, v, null)
        }
        attributes.sortWith { a, b -> if (a.first.first != b.first.first) a.first.first.compareTo(b.first.first) else a.first.second.compareTo(b.first.second) }

        fun place(tree: ByteArray, at: List<Extent>) = tree.copyInto(image, (at.first().start * blockSize).toInt())
        place(btree(extents, 10, false, 0, 0, treeNodes), extentsFile)
        place(btree(catalog.map { it.second }, 516, true, 0, if (hfsx) 0xBC else 0xCF, treeNodes), catalogFile)
        place(btree(attributes.map { it.second }, 266, true, 0xFF, 0, treeNodes), attributesFile)
        for (n in nodes) {
            if (n.folder) continue
            val (d, rs) = forks.getValue(n.id)
            var at = 0
            for (e in d) {
                val len = minOf(n.data.size - at, (e.count * blockSize).toInt())
                n.data.copyInto(image, (e.start * blockSize).toInt(), at, at + len)
                at += len
            }
            n.resource?.let { r -> if (rs.isNotEmpty()) r.copyInto(image, (rs.first().start * blockSize).toInt()) }
        }
        // The allocation bitmap: every block allocated, the gaps between fragments included, and the last.
        val usedSet = BooleanArray(totalBlocks.toInt())
        for (b in 0 until (1024L + 512 + blockSize - 1) / blockSize) usedSet[b.toInt()] = true
        fun mark(list: List<Extent>) = list.forEach { e -> for (b in e.start until e.start + e.count) usedSet[b.toInt()] = true }
        mark(bitmap); mark(extentsFile); mark(catalogFile); mark(attributesFile)
        forks.values.forEach { mark(it.first); mark(it.second) }
        for (b in (totalBlocks * blockSize - 1024) / blockSize until totalBlocks) usedSet[b.toInt()] = true
        val bitmapAt = (bitmap.first().start * blockSize).toInt()
        for (b in usedSet.indices) if (usedSet[b]) image[bitmapAt + b / 8] = (image[bitmapAt + b / 8].toInt() or (0x80 ushr (b % 8))).toByte()
        val free = usedSet.count { !it }.toLong()

        // The volume header and its alternate.
        val h = ByteArray(512)
        be16(h, 0, if (hfsx) 0x4858 else 0x482B)
        be16(h, 2, if (hfsx) 5 else 4)
        be32(h, 4, 1L shl 8) // unmounted cleanly
        be32(h, 8, 0x31302E30) // '10.0'
        be32(h, 16, time); be32(h, 20, time); be32(h, 28, time)
        be32(h, 32, nodes.count { !it.folder }.toLong())
        be32(h, 36, nodes.count { it.folder }.toLong())
        be32(h, 40, blockSize.toLong())
        be32(h, 44, totalBlocks)
        be32(h, 48, free)
        be32(h, 52, used)
        be32(h, 56, blockSize.toLong()); be32(h, 60, blockSize.toLong())
        be32(h, 64, nextId)
        be64(h, 72, 1)
        forkData(h, 112, bitmapBytes, bitmap, blockSize.toLong())
        forkData(h, 192, treeNodes.toLong() * nodeSize, extentsFile, treeNodes.toLong() * nodeSize)
        forkData(h, 272, treeNodes.toLong() * nodeSize, catalogFile, treeNodes.toLong() * nodeSize)
        forkData(h, 352, treeNodes.toLong() * nodeSize, attributesFile, treeNodes.toLong() * nodeSize)
        h.copyInto(image, 1024)
        h.copyInto(image, image.size - 1024)
        if (!wrapper) return image
        // An HFS wrapper: a 512-byte-block HFS volume header whose embedded extent is the volume.
        val lead = 2 * blockSize
        val wrapped = ByteArray(lead + image.size + blockSize)
        image.copyInto(wrapped, lead)
        val m = ByteArray(162)
        be16(m, 0, 0x4244)
        be32(m, 0x14, blockSize.toLong())
        be16(m, 0x1C, (blockSize / 512))
        be16(m, 0x7C, 0x482B)
        be16(m, 0x7E, 1)
        be16(m, 0x80, totalBlocks.toInt())
        m.copyInto(wrapped, 1024)
        return wrapped
    }

    companion object {
        const val PRIVATE = "\u0000\u0000\u0000\u0000HFS+ Private Data"
    }
}
