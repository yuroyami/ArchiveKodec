package io.github.yuroyami.archivekodec.archive.wim

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSink
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.lzx.LzxEncoder
import io.github.yuroyami.archivekodec.codec.xpress.XpressEncoder
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.describeName
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Windows Imaging (`.wim`) writer: one or more images of [EntrySpec]s, their file data stored once
 * per distinct SHA-1, uncompressed or in XPRESS Huffman or LZX chunks.
 *
 * The layout is wimlib's: the header, each file's data (a blob) in entry order, one metadata
 * resource per image (its directory tree), the resource table and the XML data. Blobs are keyed
 * by their SHA-1, so identical files, streams and hard links share one. A compressed WIM stores
 * each blob in chunks of [Options.chunkSize] compressed alone, a chunk that does not shrink stored
 * whole; an entry whose [EntrySpec.method] is [CodecId.STORE] has its blob stored uncompressed.
 * The WIM's one compression is [Options.compression]; an entry cannot choose another.
 *
 * Names split on `/` into a tree; missing parent directories are added, without times. An entry
 * whose last name component holds a `:` is an alternate data stream: `file:stream` adds the
 * stream `stream` to the file or directory `file`, which another entry of the same image names.
 * A [EntryType.HARD_LINK] shares its target's data, streams, attributes and times, as one
 * inode; its target is a file of the same image. Each entry keeps its creation, last-access and
 * last-write times (100 ns precision; a missing or pre-1601 time is written as 0) and its
 * read-only, hidden, system, archive, temporary, offline and not-indexed attributes
 * ([EntrySpec.windowsAttributes]; a file without them is `NORMAL`). A WIM drops the mode, owners,
 * the change time, extended attributes, comments and other attribute bits; a strict writer
 * refuses those instead. Symbolic links (reparse points) are not written yet; devices, FIFOs and
 * sockets have no WIM form. Both are refused.
 *
 * Data streams to the sink a chunk at a time, each chunk table filled in as its chunks land, so
 * memory is one chunk, the encoder's window and the directory trees. Data given as bytes is
 * hashed before it is written, so a duplicate is never written; a duplicate given as a
 * [ByteSource] is found once written and overwritten by what follows. When nothing follows far
 * enough, the sink is truncated to the WIM's size, which [RandomAccessSink.truncate] must allow.
 *
 * Output is a function of the entries and options alone: no clock (an image without a creation
 * time records 0) and, unless [Options.guid] is given, a GUID taken from the SHA-1 of the
 * metadata and XML. `wimlib-imagex verify` and `apply` read what this writes. No integrity
 * table, boot image, solid or LZMS resources, or split WIMs are written. This object has no
 * mutable state.
 */
public object WimWriter {
    /** The chunk size of a compressed WIM unless [Options.chunkSize] sets another: 32 KiB, as Windows uses. */
    public const val DEFAULT_CHUNK_SIZE: Int = 32768

    /** One image: its [entries], and the [name], [description] and creation time the XML data records. */
    public class Image @JvmOverloads public constructor(
        /** The image's entries, written in this order. */
        public val entries: List<EntrySpec>,
        /** The image's name, unique among the WIM's images, or null for none. */
        public val name: String? = null,
        /** The image's description, or null for none. */
        public val description: String? = null,
        /** When the image was made, or null to record 0. */
        public val created: ArchiveTime? = null,
    ) {
        init {
            require(name == null || name.isNotEmpty()) { "WIM: an image name is not empty" }
        }

        /** Describe the image. */
        override fun toString(): String = "WimWriter.Image(name=${name?.let { "\"${describeName(it)}\"" }}, entries=${entries.size})"
    }

    /** WIM settings. Instances are immutable. */
    public class Options private constructor(builder: Builder) {
        /** The WIM's compression: [CodecId.STORE], [CodecId.XPRESS_HUFFMAN] or [CodecId.LZX]. */
        public val compression: CodecId = builder.compression

        /** The compression level of every chunk, 1 to 100 as wimlib counts it; ignored when [compression] is STORE. */
        public val level: Int = builder.level

        /**
         * The uncompressed bytes of each chunk, a power of two: 2^12 to 2^16 for XPRESS, 2^15 to
         * 2^21 for LZX. Larger chunks compress better and cost more to reach one file's middle.
         */
        public val chunkSize: Int = builder.chunkSize

        private val guidBytes: ByteArray? = builder.guid?.copyOf()

        /** The WIM's 16-byte GUID, or null to derive it from the WIM's metadata. */
        public val guid: ByteArray? get() = guidBytes?.copyOf()

        init {
            require(compression == CodecId.STORE || compression == CodecId.XPRESS_HUFFMAN || compression == CodecId.LZX) {
                "WIM compression is STORE, XPRESS_HUFFMAN or LZX, not $compression"
            }
            require(level in 1..100) { "level must be 1 to 100, not $level" }
            require(chunkSize > 0 && chunkSize and (chunkSize - 1) == 0) { "chunkSize must be a power of two, not $chunkSize" }
            when (compression) {
                CodecId.XPRESS_HUFFMAN -> require(chunkSize in (1 shl 12)..(1 shl 16)) { "XPRESS chunks are 2^12 to 2^16 bytes, not $chunkSize" }
                CodecId.LZX -> require(chunkSize in (1 shl 15)..(1 shl 21)) { "LZX chunks are 2^15 to 2^21 bytes, not $chunkSize" }
                else -> Unit
            }
            require(guidBytes == null || guidBytes.size == 16) { "a GUID has 16 bytes, not ${guidBytes?.size}" }
        }

        internal fun guidOrNull(): ByteArray? = guidBytes

        /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
        public class Builder public constructor() {
            /** See [Options.compression]; initially [CodecId.LZX]. */
            public var compression: CodecId = CodecId.LZX

            /** See [Options.level]; initially 50. */
            public var level: Int = 50

            /** See [Options.chunkSize]; initially [DEFAULT_CHUNK_SIZE]. */
            public var chunkSize: Int = DEFAULT_CHUNK_SIZE

            /** See [Options.guid]; initially null. */
            public var guid: ByteArray? = null

            internal constructor(source: Options) : this() {
                compression = source.compression
                level = source.level
                chunkSize = source.chunkSize
                guid = source.guidBytes
            }

            /**
             * Snapshot the settings.
             * @throws IllegalArgumentException if a setting is out of range.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Options = Options(this)
        }

        /**
         * Configure an independent copy.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): Options = Builder(this).apply(configure).build()

        /** Describe the settings. */
        override fun toString(): String = "WimWriter.Options(compression=$compression, level=$level, chunkSize=$chunkSize, guid=${if (guidBytes == null) "derived" else "given"})"

        /** The defaults, and a factory with a builder action. */
        public companion object {
            /** LZX at level 50 in 32 KiB chunks, as `wimlib-imagex capture` writes. */
            @JvmField public val DEFAULT: Options = Builder().build()

            /**
             * Configure settings, for example `WimWriter.Options { compression = CodecId.XPRESS_HUFFMAN }`.
             * @throws IllegalArgumentException if a setting is out of range.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(configure: Builder.() -> Unit): Options = Builder().apply(configure).build()
        }
    }

    /**
     * Write [entries] as a WIM of one image and return its bytes.
     *
     * @throws ArchiveFormatException for an invalid or repeated name, a stream or hard link
     *   without its file, a device, FIFO or socket, data that ends before or runs past its size,
     *   or, when strict, metadata a WIM drops.
     * @throws ArchiveUnsupportedException for a symbolic link, or an entry method other than STORE or the WIM's.
     * @throws ArchiveSizeException for a WIM above 2 GiB, which a ByteArray cannot hold.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, wimOptions: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray =
        writeImages(listOf(Image(entries)), wimOptions, options)

    /**
     * Write [entries] as a WIM of one image to [sink] from offset 0 and return its size. The
     * sink is left open.
     *
     * @throws ArchiveFormatException as [writeEntries] throws it.
     * @throws ArchiveUnsupportedException as [writeEntries] throws it, or when the sink must be
     *   truncated and cannot be.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        entries: List<EntrySpec>, sink: RandomAccessSink, wimOptions: Options = Options.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): Long = writeImages(listOf(Image(entries)), sink, wimOptions, options)

    /**
     * Write [images] as one WIM and return its bytes. Image `i` of the list is image `i + 1`
     * of the WIM, which [WimReader] lists under `i + 1/` when there are several.
     *
     * @throws ArchiveFormatException as [writeEntries] throws it, for no images, or for two
     *   images of one name.
     * @throws ArchiveUnsupportedException as [writeEntries] throws it.
     * @throws ArchiveSizeException for a WIM above 2 GiB, which a ByteArray cannot hold.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeImages(images: List<Image>, wimOptions: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray {
        val sink = ByteArrayRandomAccessSink()
        writeImages(images, sink, wimOptions, options)
        return sink.toByteArray()
    }

    /**
     * Write [images] as one WIM to [sink] from offset 0 and return its size. The sink is left
     * open.
     *
     * @throws ArchiveFormatException as [writeImages] throws it.
     * @throws ArchiveUnsupportedException as [writeEntries] throws it.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeImages(
        images: List<Image>, sink: RandomAccessSink, wimOptions: Options = Options.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): Long {
        if (images.isEmpty()) throw ArchiveFormatException("WIM: there are no images to write")
        if (images.size > 0xFFFF) throw ArchiveSizeException("WIM: at most 65535 images, not ${images.size}")
        val names = HashSet<String>()
        for (image in images) {
            val name = image.name ?: continue
            if (!names.add(name)) throw ArchiveFormatException("WIM: two images are named \"${describeName(name)}\"")
        }
        if (options.strict && options.comment != null) throw ArchiveFormatException("WIM has no archive comment; strict writing refuses to drop it")
        val trees = images.map { Tree(it, wimOptions, options.strict) }
        return Writing(images, trees, wimOptions, sink).run()
    }

    // ---- Planning: each image's tree ----

    /** A file or directory of an image: one dentry, or several sharing an inode when hard-linked. */
    private class Node(val name: String, val parent: Node?, val directory: Boolean) {
        var spec: EntrySpec? = null
        val children = LinkedHashMap<String, Node>()
        /** Named streams by name, each with its entry; the entry's data becomes the stream. */
        val streams = LinkedHashMap<String, EntrySpec>()
        /** The node this hard link shares an inode with, or null. */
        var linkTo: Node? = null
        /** Nonzero when the inode has several dentries. */
        var group = 0L
        /** The unnamed stream's SHA-1, or null when it is empty. */
        var hash: ByteArray? = null
        val streamHashes = HashMap<String, ByteArray?>()
        var dentryOffset = 0L
        var subdirOffset = 0L

        val path: String get() = if (parent == null) "" else if (parent.parent == null) name else "${parent.path}/$name"

        /** The node whose spec, streams and data this dentry carries: its link target, or itself. */
        val inode: Node get() = linkTo ?: this
    }

    private class Tree(val image: Image, options: Options, private val strict: Boolean) {
        val root = Node("", null, true)
        /** Data to write, in entry order: a node's unnamed stream (name null) or one of its named streams. */
        val data = ArrayList<Pair<Node, String?>>()
        val nodes = ArrayList<Node>()
        private val compression = options.compression

        init {
            val pendingStreams = ArrayList<Triple<String, String, EntrySpec>>()
            val pendingLinks = ArrayList<Node>()
            for (spec in image.entries) {
                checkMethod(spec)
                val name = spec.name
                val parts = split(name, spec.type == EntryType.DIRECTORY)
                val last = parts.last()
                val colon = last.indexOf(':')
                if (colon >= 0) {
                    val stream = last.substring(colon + 1)
                    val owner = (parts.dropLast(1) + last.substring(0, colon)).joinToString("/")
                    if (colon == 0 || stream.isEmpty() || ':' in stream) fail("a stream entry is named file:stream, with neither part empty and one colon", name)
                    if (spec.type != EntryType.FILE) fail("an alternate data stream is a FILE entry, not a ${spec.type}", name)
                    if (strict) checkDropped(spec)
                    pendingStreams += Triple(owner, stream, spec)
                    continue
                }
                when (spec.type) {
                    EntryType.FILE, EntryType.DIRECTORY, EntryType.HARD_LINK -> Unit
                    EntryType.SYMBOLIC_LINK -> throw ArchiveUnsupportedException(
                        "WIM: symbolic links are reparse points, which this writer does not write yet", entryName = name,
                    )
                    else -> fail("a WIM holds files, directories and hard links, not a ${spec.type}", name)
                }
                if (strict) checkDropped(spec)
                val parent = directoryFor(parts, name)
                val existing = parent.children[last]
                if (existing != null) {
                    if (existing.directory && existing.spec == null && spec.type == EntryType.DIRECTORY) {
                        existing.spec = spec
                        continue
                    }
                    fail("\"${describeName(existing.path)}\" is written twice", name)
                }
                val node = Node(last, parent, spec.type == EntryType.DIRECTORY).also { it.spec = spec }
                parent.children[last] = node
                nodes += node
                when (spec.type) {
                    EntryType.FILE -> data += node to null
                    EntryType.HARD_LINK -> pendingLinks += node
                    else -> Unit
                }
            }
            for (link in pendingLinks) {
                val spec = link.spec!!
                val target = find(spec.linkTarget!!) ?: fail("the hard link target \"${describeName(spec.linkTarget!!)}\" is not a file of this image", spec.name)
                if (target.spec?.type != EntryType.FILE) fail("a hard link points at a file, not at \"${describeName(target.path)}\"", spec.name)
                link.linkTo = target
            }
            for ((owner, stream, spec) in pendingStreams) {
                val node = find(owner) ?: fail("the stream's file \"${describeName(owner)}\" is not in this image", spec.name)
                if (node.linkTo != null) fail("a hard link shares its target's streams; name the stream on \"${describeName(node.linkTo!!.path)}\"", spec.name)
                if (node.streams.put(stream, spec) != null) fail("the stream \"$stream\" of \"${describeName(owner)}\" is written twice", spec.name)
                data += node to stream
            }
            // Inodes with several dentries get a hard link group, numbered in entry order.
            var group = 0L
            val counted = HashSet<Node>()
            for (node in nodes) {
                val inode = node.linkTo ?: continue
                if (counted.add(inode)) inode.group = ++group
                node.group = inode.group
            }
        }

        /** The directory that holds [parts]' last component, adding missing ones. */
        private fun directoryFor(parts: List<String>, name: String): Node {
            var dir = root
            for (part in parts.dropLast(1)) {
                val child = dir.children[part]
                dir = when {
                    child == null -> Node(part, dir, true).also { dir.children[part] = it; nodes += it }
                    child.directory -> child
                    else -> fail("\"${describeName(child.path)}\" is not a directory", name)
                }
            }
            return dir
        }

        private fun find(path: String): Node? {
            var node = root
            for (part in path.trimEnd('/').split('/')) node = node.children[part] ?: return null
            return node
        }

        private fun split(name: String, directory: Boolean): List<String> {
            val trimmed = if (directory) name.removeSuffix("/") else name
            val parts = trimmed.split('/')
            if (trimmed.startsWith('/') || parts.any { it.isEmpty() || it == "." || it == ".." } || name.any { it == '\\' || it.code == 0 }) {
                fail("expected a relative path without empty, . or .. components, backslashes or NUL", name)
            }
            for (part in parts.dropLast(1)) if (':' in part) fail("only the last name component can name a stream", name)
            for (part in parts) if (2 * part.length > MAX_NAME_BYTES) throw ArchiveSizeException("WIM: a name component has ${part.length} UTF-16 units, more than ${MAX_NAME_BYTES / 2}", entryName = name)
            return parts
        }

        private fun checkMethod(spec: EntrySpec) {
            val method = spec.method ?: return
            if (method != CodecId.STORE && method != compression) {
                throw ArchiveUnsupportedException("WIM: the WIM is ${compression.name}, so an entry is ${compression.name} or STORE, not ${method.name}", entryName = spec.name)
            }
            val given = spec.options
            if (given != null && (method == CodecId.STORE || given !is LevelOptions || given.level !in 1..100)) {
                throw IllegalArgumentException("WIM: an entry takes LevelOptions of 1 to 100 for its method, not $given ('${spec.name}')")
            }
        }

        private fun checkDropped(entry: EntrySpec) {
            val dropped = listOfNotNull(
                "mode".takeIf { entry.mode != null }, "uid".takeIf { entry.uid != null }, "gid".takeIf { entry.gid != null },
                "ownerName".takeIf { entry.ownerName != null }, "groupName".takeIf { entry.groupName != null },
                "statusChanged".takeIf { entry.statusChanged != null }, "xattrs".takeIf { entry.xattrs.isNotEmpty() },
                "windowsAttributes".takeIf { (entry.windowsAttributes ?: 0) and (KEPT_ATTRIBUTES or DIRECTORY or NORMAL).inv() != 0 },
                "comment".takeIf { entry.comment != null },
            )
            if (dropped.isNotEmpty()) {
                throw ArchiveFormatException("WIM cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
            }
        }
    }

    // ---- Writing ----

    private class Blob(val offset: Long, val stored: Long, val size: Long, val flags: Int, val hash: ByteArray) {
        var references = 0
    }

    private class Writing(
        private val images: List<Image>,
        private val trees: List<Tree>,
        private val options: Options,
        private val sink: RandomAccessSink,
    ) {
        private val compression = options.compression
        private var at = HEADER_SIZE.toLong()
        private var highWater = at
        private val blobs = LinkedHashMap<String, Blob>()
        private val chunk = ByteArray(if (compression == CodecId.STORE) STORE_PIECE else options.chunkSize)
        private val windowBits = maxOf(15, 31 - options.chunkSize.countLeadingZeroBits())

        fun run(): Long {
            for (tree in trees) for ((node, stream) in tree.data) {
                val spec = if (stream == null) node.spec!! else node.streams.getValue(stream)
                val hash = blob(spec)
                if (stream == null) node.hash = hash else node.streamHashes[stream] = hash
            }
            for (tree in trees) countReferences(tree.root)
            val metadata = ArrayList<Blob>()
            for (tree in trees) {
                val bytes = metadata(tree)
                metadata += write(ByteSource.of(bytes), bytes.size.toLong(), "image metadata", compressed = compression != CodecId.STORE, level = options.level, flags = METADATA)
            }
            // The resource table: the images' metadata in order, then every blob.
            val tableOffset = at
            val table = ByteArrayBuilder(ENTRY_SIZE * (metadata.size + blobs.size))
            for (blob in metadata) tableEntry(table, blob, 1)
            for (blob in blobs.values) tableEntry(table, blob, blob.references)
            val tableBytes = table.takeByteArray()
            put(tableBytes)
            val xmlOffset = at
            val xml = xml(xmlOffset)
            put(xml)
            val end = at
            if (highWater > end) sink.truncate(end)
            sink.write(0, header(tableOffset, tableBytes.size.toLong(), xmlOffset, xml.size.toLong(), metadata, xml))
            return end
        }

        private fun put(bytes: ByteArray) {
            sink.write(at, bytes)
            at += bytes.size
            if (at > highWater) highWater = at
        }

        private fun countReferences(root: Node) = preorder(root, { it.children.values }) { node ->
            if (node !== root) {
                val inode = node.inode
                inode.hash?.let { blobs.getValue(it.toKey()).references++ }
                for (hash in inode.streamHashes.values) hash?.let { blobs.getValue(it.toKey()).references++ }
            }
        }

        /** Store [spec]'s data as a blob unless one has its SHA-1, and return the SHA-1, or null when empty. */
        private fun blob(spec: EntrySpec): ByteArray? {
            if (spec.size == 0L) {
                checkEmpty(spec.openData(), spec.name)
                return null
            }
            val compressed = compression != CodecId.STORE && spec.method != CodecId.STORE
            val level = (spec.options as? LevelOptions)?.level ?: options.level
            if (!spec.isStreamed) {
                // Hash first, so a duplicate is never written.
                val sha = Sha1()
                read(spec.openData(), spec.size, spec.name) { b, n -> sha.update(b, 0, n) }
                val hash = sha.digest()
                if (hash.toKey() in blobs) return hash
            }
            val start = at
            val blob = write(spec.openData(), spec.size, spec.name, compressed, level, 0)
            val key = blob.hash.toKey()
            if (key in blobs) {
                at = start // a streamed duplicate: what follows overwrites it
            } else {
                blobs[key] = blob
            }
            return blob.hash
        }

        /** Write [size] bytes of [source] as a resource at [at], chunked when [compressed]. */
        private fun write(source: ByteSource, size: Long, name: String, compressed: Boolean, level: Int, flags: Int): Blob {
            val offset = at
            val sha = Sha1()
            if (!compressed) {
                read(source, size, name) { b, n ->
                    sha.update(b, 0, n)
                    sink.write(at, b, 0, n)
                    at += n
                }
                if (at > highWater) highWater = at
                return Blob(offset, size, size, flags, sha.digest())
            }
            val chunkSize = options.chunkSize.toLong()
            val count = (size + chunkSize - 1) / chunkSize
            val entryBytes = if (size > 0xFFFFFFFFL) 8 else 4
            val tableSize = (count - 1) * entryBytes
            val dataStart = offset + tableSize
            var position = 0L
            var index = 0L
            val entry = ByteArray(entryBytes)
            read(source, size, name) { b, n ->
                sha.update(b, 0, n)
                val packed = encode(b, n, level)
                if (index > 0) {
                    for (i in 0 until entryBytes) entry[i] = (position ushr (8 * i)).toByte()
                    sink.write(offset + (index - 1) * entryBytes, entry)
                }
                if (packed == null) sink.write(dataStart + position, b, 0, n) else sink.write(dataStart + position, packed)
                position += packed?.size ?: n
                index++
            }
            at = dataStart + position
            if (at > highWater) highWater = at
            return Blob(offset, tableSize + position, size, flags or COMPRESSED, sha.digest())
        }

        /** One chunk's compressed bytes, or null when compressing does not shrink it. */
        private fun encode(bytes: ByteArray, length: Int, level: Int): ByteArray? {
            val data = if (length == bytes.size) bytes else bytes.copyOf(length)
            val packed = when (compression) {
                CodecId.XPRESS_HUFFMAN -> XpressEncoder.compress(data, level)
                else -> LzxEncoder.wimChunk(data, windowBits, level)
            }
            return if (packed.size < length) packed else null
        }

        /** Read exactly [size] bytes of [source] in chunks, passing each to [use]. */
        private inline fun read(source: ByteSource, size: Long, name: String, use: (ByteArray, Int) -> Unit) {
            var left = size
            while (left > 0) {
                val want = minOf(left, chunk.size.toLong()).toInt()
                var filled = 0
                while (filled < want) {
                    val n = source.read(chunk, filled, want - filled)
                    if (n < 0) throw ArchiveFormatException("WIM: '$name' ended after ${size - left + filled} of $size bytes", entryName = name)
                    FailStop.checkRead(n, want - filled, "WIM", name)
                    filled += n
                }
                use(chunk, want)
                left -= want
            }
            checkEmpty(source, name, size)
        }

        private fun checkEmpty(source: ByteSource, name: String, size: Long = 0) {
            if (source.read(ByteArray(1), 0, 1) >= 0) throw ArchiveFormatException("WIM: '$name' has more data than its size $size", entryName = name)
        }

        // ---- Metadata resources ----

        private fun metadata(tree: Tree): ByteArray {
            // Security data with no descriptors, then the root, an end marker, and each directory's run.
            val rootOffset = SECURITY_SIZE.toLong()
            var next = rootOffset + dentryLength(tree.root) + 8
            // Each directory's run, then its subdirectories' in order: a preorder walk, here and in the emit below.
            preorder(tree.root, { dir -> dir.children.values.filter { it.directory } }) { dir ->
                dir.subdirOffset = next
                for (child in dir.children.values) {
                    child.dentryOffset = next
                    next += dentryLength(child)
                }
                next += 8
            }
            if (next > Int.MAX_VALUE) throw ArchiveSizeException("WIM: image ${tree.image.name ?: ""} has a directory tree above 2 GiB")
            val out = Out(next.toInt())
            out.u32(SECURITY_SIZE.toLong()); out.u32(0)
            dentry(out, tree.root)
            out.u64(0)
            preorder(tree.root, { dir -> dir.children.values.filter { it.directory } }) { dir ->
                check(out.size.toLong() == dir.subdirOffset) { "WIM: directory run at ${out.size}, planned ${dir.subdirOffset}" }
                for (child in dir.children.values) dentry(out, child)
                out.u64(0)
            }
            return out.bytes()
        }

        /** The named streams a dentry lists: its inode's, plus the unnamed one first when there are any for a file. */
        private fun streamsOf(node: Node): List<Pair<String, ByteArray?>> {
            val inode = node.inode
            if (inode.streams.isEmpty()) return emptyList()
            val list = ArrayList<Pair<String, ByteArray?>>()
            if (!node.directory) list += "" to inode.hash
            for (name in inode.streams.keys) list += name to inode.streamHashes[name]
            return list
        }

        private fun dentryLength(node: Node): Long {
            var length = align8(DENTRY_SIZE + nameBytes(node.name)).toLong()
            for ((name, _) in streamsOf(node)) length += align8(STREAM_SIZE + nameBytes(name))
            return length
        }

        private fun dentry(out: Out, node: Node) {
            val inode = node.inode
            val spec = inode.spec
            val start = out.size
            val streams = streamsOf(node)
            val length = align8(DENTRY_SIZE + nameBytes(node.name))
            out.u64(length.toLong())
            out.u32(attributes(node).toLong())
            out.u32(0xFFFFFFFFL) // no security descriptor
            out.u64(if (node.directory) node.subdirOffset else 0)
            out.u64(0); out.u64(0)
            out.u64(fileTime(spec?.created)); out.u64(fileTime(spec?.lastAccessed)); out.u64(fileTime(spec?.lastModified))
            val defaultHash = if (streams.isEmpty() && !node.directory) inode.hash else null
            out.bytes(defaultHash ?: ZERO_HASH)
            out.u32(0)
            out.u64(node.group)
            out.u16(streams.size); out.u16(0); out.u16(2 * node.name.length)
            name(out, node.name)
            out.pad(start + length)
            for ((name, hash) in streams) {
                val from = out.size
                val streamLength = align8(STREAM_SIZE + nameBytes(name))
                out.u64(streamLength.toLong())
                out.u64(0)
                out.bytes(hash ?: ZERO_HASH)
                out.u16(2 * name.length)
                name(out, name)
                out.pad(from + streamLength)
            }
        }

        private fun nameBytes(name: String): Int = if (name.isEmpty()) 0 else 2 * name.length + 2

        private fun name(out: Out, name: String) {
            if (name.isEmpty()) return
            for (c in name) out.u16(c.code)
            out.u16(0)
        }

        private fun attributes(node: Node): Int {
            if (node.directory) return DIRECTORY or ((node.spec?.windowsAttributes ?: 0) and KEPT_ATTRIBUTES)
            val kept = (node.inode.spec?.windowsAttributes ?: 0) and KEPT_ATTRIBUTES
            return if (kept == 0) NORMAL else kept
        }

        // ---- Tables ----

        private fun tableEntry(out: ByteArrayBuilder, blob: Blob, references: Int) {
            val entry = Out(ENTRY_SIZE)
            resourceHeader(entry, blob.stored, blob.flags, blob.offset, blob.size)
            entry.u16(1)
            entry.u32(references.toLong())
            entry.bytes(blob.hash)
            out.append(entry.bytes())
        }

        private fun xml(xmlOffset: Long): ByteArray {
            val text = StringBuilder("<WIM><TOTALBYTES>$xmlOffset</TOTALBYTES>")
            for ((index, tree) in trees.withIndex()) {
                val image = images[index]
                var directories = 0L
                var files = 0L
                var bytes = 0L
                var linkBytes = 0L
                val seen = HashSet<Node>()
                preorder(tree.root, { it.children.values }) { node ->
                    if (node.directory) directories++ else files++
                    val inode = node.inode
                    val size = (if (node.directory) 0 else inode.spec?.size ?: 0) + inode.streams.values.sumOf { it.size }
                    bytes += size
                    if (!seen.add(inode)) linkBytes += size
                }
                val created = fileTime(image.created)
                text.append("<IMAGE INDEX=\"${index + 1}\"><DIRCOUNT>$directories</DIRCOUNT><FILECOUNT>$files</FILECOUNT>")
                text.append("<TOTALBYTES>$bytes</TOTALBYTES><HARDLINKBYTES>$linkBytes</HARDLINKBYTES>")
                for (tag in listOf("CREATIONTIME", "LASTMODIFICATIONTIME")) {
                    text.append("<$tag><HIGHPART>0x${hex(created ushr 32)}</HIGHPART><LOWPART>0x${hex(created and 0xFFFFFFFFL)}</LOWPART></$tag>")
                }
                image.name?.let { text.append("<NAME>${escape(it)}</NAME>") }
                image.description?.let { text.append("<DESCRIPTION>${escape(it)}</DESCRIPTION>") }
                text.append("</IMAGE>")
            }
            text.append("</WIM>")
            val out = Out(2 + 2 * text.length)
            out.u16(0xFEFF)
            for (c in text) out.u16(c.code)
            return out.bytes()
        }

        private fun header(tableOffset: Long, tableSize: Long, xmlOffset: Long, xmlSize: Long, metadata: List<Blob>, xml: ByteArray): ByteArray {
            val out = Out(HEADER_SIZE)
            out.bytes(MAGIC)
            out.u32(HEADER_SIZE.toLong())
            out.u32(VERSION)
            out.u32(when (compression) {
                CodecId.STORE -> 0L
                CodecId.XPRESS_HUFFMAN -> (FLAG_COMPRESSION or FLAG_XPRESS).toLong()
                else -> (FLAG_COMPRESSION or FLAG_LZX).toLong()
            })
            out.u32(if (compression == CodecId.STORE) 0 else options.chunkSize.toLong())
            out.bytes(options.guidOrNull() ?: derivedGuid(metadata, xml))
            out.u16(1); out.u16(1)
            out.u32(images.size.toLong())
            resourceHeader(out, tableSize, 0, tableOffset, tableSize)
            resourceHeader(out, xmlSize, 0, xmlOffset, xmlSize)
            resourceHeader(out, 0, 0, 0, 0) // boot metadata
            out.u32(0) // boot index
            resourceHeader(out, 0, 0, 0, 0) // integrity table
            out.pad(HEADER_SIZE)
            return out.bytes()
        }

        private fun derivedGuid(metadata: List<Blob>, xml: ByteArray): ByteArray {
            val sha = Sha1()
            for (blob in metadata) sha.update(blob.hash)
            sha.update(xml)
            return sha.digest().copyOf(16)
        }

        private fun resourceHeader(out: Out, stored: Long, flags: Int, offset: Long, size: Long) {
            for (i in 0 until 7) out.u8((stored ushr (8 * i)).toInt())
            out.u8(flags)
            out.u64(offset)
            out.u64(size)
        }
    }

    /** A fixed-size little-endian builder. */
    private class Out(capacity: Int) {
        private val data = ByteArray(capacity)
        var size = 0
            private set

        fun u8(v: Int) { data[size++] = v.toByte() }
        fun u16(v: Int) { u8(v); u8(v ushr 8) }
        fun u32(v: Long) { for (i in 0 until 4) u8((v ushr (8 * i)).toInt()) }
        fun u64(v: Long) { for (i in 0 until 8) u8((v ushr (8 * i)).toInt()) }
        fun bytes(b: ByteArray) { b.copyInto(data, size); size += b.size }
        fun pad(to: Int) { while (size < to) u8(0) }
        fun bytes(): ByteArray {
            check(size == data.size) { "WIM: built $size bytes of ${data.size}" }
            return data
        }
    }

    private fun fail(message: String, name: String): Nothing = throw ArchiveFormatException("WIM: $message", entryName = name)

    /** A FILETIME, or 0 for a missing time or one outside 1601 to 30828. */
    private fun fileTime(time: ArchiveTime?): Long {
        if (time == null) return 0
        val seconds = time.epochSeconds
        if (seconds < -FILETIME_EPOCH_SECONDS || seconds > (Long.MAX_VALUE / 10_000_000L) - FILETIME_EPOCH_SECONDS - 1) return 0
        return (seconds + FILETIME_EPOCH_SECONDS) * 10_000_000L + time.nanoseconds / 100
    }

    private fun hex(v: Long): String = v.toString(16).uppercase().padStart(8, '0')

    private fun escape(text: String): String = buildString {
        for (c in text) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(c)
        }
    }

    private fun align8(value: Int): Int = (value + 7) and 7.inv()

    /**
     * Visit [root] and every node under it in the order a recursive walk would, with [children]
     * giving the nodes to walk into. It keeps its own stack: a tree 1024 directories deep overflows
     * a 1 MiB thread stack when walked by recursion.
     */
    private inline fun <N> preorder(root: N, children: (N) -> Iterable<N>, visit: (N) -> Unit) {
        val stack = ArrayList<N>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeAt(stack.size - 1)
            visit(node)
            stack.addAll(children(node).reversed())
        }
    }

    private fun ByteArray.toKey(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private val MAGIC = byteArrayOf(0x4D, 0x53, 0x57, 0x49, 0x4D, 0, 0, 0)
    private val ZERO_HASH = ByteArray(20)
    private const val HEADER_SIZE = 208
    private const val VERSION = 0x10D00L
    private const val ENTRY_SIZE = 50
    private const val DENTRY_SIZE = 102
    private const val STREAM_SIZE = 38
    private const val SECURITY_SIZE = 8
    private const val MAX_NAME_BYTES = 0xFFFC
    private const val STORE_PIECE = 1 shl 20
    private const val FILETIME_EPOCH_SECONDS = 11_644_473_600L

    private const val FLAG_COMPRESSION = 0x00000002
    private const val FLAG_XPRESS = 0x00020000
    private const val FLAG_LZX = 0x00040000

    private const val METADATA = 0x02
    private const val COMPRESSED = 0x04

    private const val DIRECTORY = 0x10
    private const val NORMAL = 0x80
    /** Read-only, hidden, system, archive, temporary, offline and not content-indexed. */
    private const val KEPT_ATTRIBUTES = 0x01 or 0x02 or 0x04 or 0x20 or 0x100 or 0x1000 or 0x2000
}
