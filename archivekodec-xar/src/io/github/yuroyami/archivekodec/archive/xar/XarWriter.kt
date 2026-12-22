package io.github.yuroyami.archivekodec.archive.xar

import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveWriter
import io.github.yuroyami.archivekodec.archive.CollectingArchiveWriter
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.describeName
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * XAR writer, for `.xar` archives as Apple's `xar` writes them: the 28-byte header, the
 * zlib-compressed XML table of contents, then the heap: the table's checksum, then each member's
 * data in entry order, then the extended attributes'. [XarReader], bsdtar and 7-Zip read it.
 *
 * Member data is encoded with [XarWriteOptions.compression] or the entry's own [EntrySpec.method]:
 * [CodecId.STORE] (`application/octet-stream`), [CodecId.ZLIB] (`application/x-gzip`, a zlib
 * stream, as `xar` writes it; the default), [CodecId.BZIP2], [CodecId.XZ] (`application/x-xz`)
 * or LZFSE ([Lzfse.ID], `application/x-lzfse`, which bsdtar does not read). Each member and
 * attribute carries archived (encoded) and extracted checksums of [XarWriteOptions.checksum], and the
 * table of contents its own checksum in the heap.
 *
 * Kept: directories (missing parents are added), files, symbolic and hard links (the first of a
 * set carries the data, as `xar` writes it), character and block devices with their numbers,
 * FIFOs and sockets; the mode, uid, gid, owner and group names, the modification, access and
 * change times (to the second, in UTC), and extended attributes as `<ea>` entries. Dropped, and
 * refused when [XarWriteOptions.strict]: the creation time, Windows attributes, comments and
 * the archive comment. No signatures are written, and without a clock (no `<creation-time>`)
 * the output depends on the entries alone.
 *
 * The table of contents precedes the members and gives their encoded sizes. To a [ByteSink], the
 * writer therefore keeps the encoded members in memory. To a [RandomAccessSink], it leaves room for
 * the table, writes the members as it encodes them, and fills the table in last, so memory does not
 * grow with the data. That table is stored in zlib form but not compressed, since its size has to be known.
 */
public object XarWriter {

    /**
     * An [ArchiveWriter] of a XAR archive to [sink]: it keeps the entries, and [ArchiveWriter.finish]
     * writes them all as [write] does.
     */
    @JvmStatic
    @JvmOverloads
    public fun writer(sink: ByteSink, options: XarWriteOptions = XarWriteOptions.DEFAULT): ArchiveWriter =
        CollectingArchiveWriter { entries -> write(entries, sink, options) }

    /**
     * An [ArchiveWriter] of a XAR archive to [output]: it keeps the entries, and
     * [ArchiveWriter.finish] writes them all as [write] does.
     */
    @JvmStatic
    @JvmOverloads
    public fun writer(output: RandomAccessSink, options: XarWriteOptions = XarWriteOptions.DEFAULT): ArchiveWriter =
        CollectingArchiveWriter { entries -> write(entries, output, options) }

    /**
     * Write [entries] as a XAR archive and return its bytes.
     *
     * @throws ArchiveFormatException for an invalid or repeated name, a hard link whose target is
     *   not an earlier file, data that ends before or runs past its size, a time before year 1 or
     *   after 9999, or, when strict, metadata XAR drops.
     * @throws ArchiveUnsupportedException for an entry method XAR has no encoding for.
     * @throws ArchiveSizeException for an archive above 2 GiB, which a ByteArray cannot hold.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(entries: List<EntrySpec>, options: XarWriteOptions = XarWriteOptions.DEFAULT): ByteArray {
        val out = ByteArrayBuilder(4096)
        write(entries, { b, o, n -> out.append(b, o, n) }, options)
        return out.takeByteArray()
    }

    /**
     * Write [entries] as a XAR archive to [sink] and return its size.
     * @throws ArchiveFormatException as [write] throws it.
     * @throws ArchiveUnsupportedException as [write] throws it.
     * @throws ArchiveSizeException for a heap above 2 GiB.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(
        entries: List<EntrySpec>, sink: ByteSink, options: XarWriteOptions = XarWriteOptions.DEFAULT,
    ): Long {
        val heap = ByteArrayBuilder(64 * 1024)
        val writing = Writing(Tree(entries, options.strict), options) { b, o, n ->
            if (heap.size.toLong() + n > Int.MAX_VALUE - 8) throw ArchiveSizeException("XAR: the heap is larger than 2 GiB")
            heap.append(b, o, n)
        }
        writing.members()
        val toc = writing.toc().encodeToByteArray()
        val compressed = writing.encoder(CodecId.ZLIB).compress(toc)
        val bytes = heap.takeByteArray()
        writing.checksum(compressed).copyInto(bytes, 0)
        val header = writing.header(compressed.size, toc.size)
        for (part in listOf(header, compressed, bytes)) sink.write(part, 0, part.size)
        return header.size.toLong() + compressed.size + bytes.size
    }

    /**
     * Write [entries] as a XAR archive to [output], from its start, and return the archive's size.
     * Nothing is readable before this returns.
     * @throws ArchiveFormatException as [write] throws it.
     * @throws ArchiveUnsupportedException as [write] throws it.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(
        entries: List<EntrySpec>, output: RandomAccessSink, options: XarWriteOptions = XarWriteOptions.DEFAULT,
    ): Long {
        var at = 0L
        val writing = Writing(Tree(entries, options.strict), options) { b, o, n -> output.write(at, b, o, n); at += n }
        // The table is as long as with the largest numbers, and stored, so its place is known now.
        val length = writing.longestToc()
        val stored = FlateCodecs.ZLIB.compress(ByteArray(length), LevelOptions(0)).size
        val heap = HEADER.toLong() + stored
        at = heap
        writing.members()
        val text = writing.toc().encodeToByteArray()
        val toc = text.copyOf(length)
        toc.fill(' '.code.toByte(), text.size, length)
        val compressed = FlateCodecs.ZLIB.compress(toc, LevelOptions(0))
        check(compressed.size == stored) { "the table of contents took ${compressed.size} B, not $stored B" }
        output.write(0, writing.header(stored, length))
        output.write(HEADER.toLong(), compressed)
        output.write(heap, writing.checksum(compressed))
        return at
    }

    // ---- Planning ----

    private class Node(val name: String, val parent: Node?, var type: EntryType) {
        var spec: EntrySpec? = null
        val children = LinkedHashMap<String, Node>()
        var id = 0
        /** For a hard link: the node that carries the data. */
        var original: Node? = null
        /** Whether hard links point at this node. */
        var linked = false
        var data: Data? = null
        val attributes = ArrayList<Pair<String, Data>>()

        val path: String get() = if (parent == null || parent.parent == null) name else "${parent.path}/$name"
    }

    private class Data(val offset: Long, val length: Long, val size: Long, val style: String, val archived: ByteArray, val extracted: ByteArray)

    private class Tree(entries: List<EntrySpec>, strict: Boolean) {
        val root = Node("", null, EntryType.DIRECTORY)
        val order = ArrayList<Node>()

        init {
            for (spec in entries) {
                spec.knownSize("XAR")
                if (strict) checkDropped(spec)
                checkMethod(spec)
                val directory = spec.type == EntryType.DIRECTORY
                val parts = split(spec.name, directory)
                // The table of contents nests one <file> per component, and the writer walks it
                // recursively: refuse a tree deeper than readers handle.
                if (parts.size > MAX_DEPTH) fail("a path of ${parts.size} components is deeper than $MAX_DEPTH", spec.name)
                checkText(spec.name, spec.name, "name")
                spec.linkTarget?.let { checkText(it, spec.name, "link target") }
                spec.ownerName?.let { checkText(it, spec.name, "owner name") }
                spec.groupName?.let { checkText(it, spec.name, "group name") }
                for (key in spec.xattrs.keys) checkText(key, spec.name, "attribute name")
                var dir = root
                for (part in parts.dropLast(1)) {
                    val child = dir.children[part]
                    dir = when {
                        child == null -> Node(part, dir, EntryType.DIRECTORY).also { dir.children[part] = it; order += it }
                        child.type == EntryType.DIRECTORY -> child
                        else -> fail("\"${describeName(child.path)}\" is not a directory", spec.name)
                    }
                }
                val last = parts.last()
                val existing = dir.children[last]
                if (existing != null) {
                    if (existing.type == EntryType.DIRECTORY && existing.spec == null && directory) {
                        existing.spec = spec
                        continue
                    }
                    fail("\"${describeName(existing.path)}\" is written twice", spec.name)
                }
                val node = Node(last, dir, spec.type).also { it.spec = spec }
                dir.children[last] = node
                order += node
                if (spec.type == EntryType.HARD_LINK) {
                    val target = find(spec.linkTarget!!)
                    if (target == null || target.type != EntryType.FILE) {
                        fail("a hard link points at an earlier file, not at \"${describeName(spec.linkTarget!!)}\"", spec.name)
                    }
                    node.original = target
                    target.linked = true
                }
            }
            // Ids in the order the table lists them: depth first, each before its children.
            var id = 0
            fun number(dir: Node) {
                for (child in dir.children.values) {
                    child.id = ++id
                    number(child)
                }
            }
            number(root)
        }

        private fun find(path: String): Node? {
            var node = root
            for (part in path.trimEnd('/').split('/')) node = node.children[part] ?: return null
            return node
        }

        private fun split(name: String, directory: Boolean): List<String> {
            val trimmed = if (directory) name.removeSuffix("/") else name
            val parts = trimmed.split('/')
            if (trimmed.startsWith('/') || parts.any { it.isEmpty() || it == "." || it == ".." } || name.any { it.code == 0 }) {
                fail("expected a relative path without empty, . or .. components or NUL", name)
            }
            return parts
        }

        private fun checkMethod(spec: EntrySpec) {
            val method = spec.method ?: return
            if (method !in ENCODINGS) throw ArchiveUnsupportedException("XAR: no encoding for ${method.name}; it takes ${ENCODINGS.keys.joinToString { it.name }}", entryName = spec.name)
        }

        private fun checkDropped(entry: EntrySpec) {
            val dropped = listOfNotNull(
                "created".takeIf { entry.created != null }, "windowsAttributes".takeIf { entry.windowsAttributes != null },
                "comment".takeIf { entry.comment != null },
            )
            if (dropped.isNotEmpty()) {
                throw ArchiveFormatException("XAR cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
            }
        }
    }

    // ---- Writing ----

    /** The archive's parts: [members] goes first, [heap] taking its bytes, since [toc] tells where they went. */
    private class Writing(private val tree: Tree, private val options: XarWriteOptions, private val heap: ByteSink) {
        private val checksumSize = digestSize(options.checksum)
        private var heapSize = 0L

        /** Write the heap: room for the table's checksum, then every member's data. */
        fun members() {
            heap.write(ByteArray(checksumSize), 0, checksumSize)
            heapSize = checksumSize.toLong()
            for (node in tree.order) {
                val spec = node.spec ?: continue
                if (node.type == EntryType.FILE) {
                    // An empty file has no <data>, as xar and libarchive write it.
                    if (spec.size > 0) node.data = encode(spec.openData(), spec.size, spec, spec.name)
                    else if (spec.openData().read(ByteArray(1), 0, 1) >= 0) throw ArchiveFormatException("XAR: '${spec.name}' has more data than its size 0", entryName = spec.name)
                }
                node.attributes.clear()
                for ((name, value) in spec.xattrs) {
                    node.attributes += name to encode(ByteSource.of(value), value.size.toLong(), spec, spec.name)
                }
            }
        }

        /** The length of [toc] when every number takes the most digits. */
        fun longestToc(): Int {
            fun largest(size: Long, spec: EntrySpec) =
                Data(Long.MAX_VALUE, Long.MAX_VALUE, size, ENCODINGS.getValue(spec.method ?: options.compression), ByteArray(checksumSize), ByteArray(checksumSize))
            for (node in tree.order) {
                val spec = node.spec ?: continue
                if (node.type == EntryType.FILE && spec.size > 0) node.data = largest(spec.size, spec)
                for ((name, value) in spec.xattrs) node.attributes += name to largest(value.size.toLong(), spec)
            }
            return toc().encodeToByteArray().size
        }

        fun checksum(toc: ByteArray): ByteArray = digest(options.checksum).apply { update(toc, 0, toc.size) }.digest()

        fun header(compressed: Int, toc: Int): ByteArray {
            // SHA-256 is algorithm 3 and SHA-512 algorithm 4 in the plain header, as Apple's xar
            // numbers them today and 7-Zip reads them; xar 1.6's form, 3 with the name after a longer header, 7-Zip refuses.
            val algorithm = when (options.checksum) {
                "sha1" -> 1
                "md5" -> 2
                "sha512" -> 4
                else -> 3
            }
            val header = ByteArray(HEADER)
            put32(header, 0, 0x78617221)
            put16(header, 4, HEADER)
            put16(header, 6, 1)
            put64(header, 8, compressed.toLong())
            put64(header, 16, toc.toLong())
            put32(header, 24, algorithm)
            return header
        }

        /** Read [size] bytes from [source], encode them into the heap and return where they went. */
        private fun encode(source: ByteSource, size: Long, spec: EntrySpec, name: String): Data {
            val method = spec.method ?: options.compression
            val start = heapSize
            val archived = digest(options.checksum)
            val extracted = digest(options.checksum)
            val into = ByteSink { b, o, n ->
                archived.update(b, o, n)
                heap.write(b, o, n)
                heapSize += n
            }
            val session = if (method == CodecId.STORE) null else {
                val encoder = encoder(method)
                if (spec.options != null) encoder.encoder(into, spec.options!!) else encoder.encoder(into)
            }
            val piece = ByteArray(minOf(size, 64L * 1024).toInt().coerceAtLeast(1))
            var left = size
            while (left > 0) {
                val want = minOf(left, piece.size.toLong()).toInt()
                var filled = 0
                while (filled < want) {
                    val n = source.read(piece, filled, want - filled)
                    if (n < 0) throw ArchiveFormatException("XAR: '$name' ended after ${size - left + filled} of $size bytes", entryName = name)
                    FailStop.checkRead(n, want - filled, "XAR", name)
                    filled += n
                }
                extracted.update(piece, 0, want)
                if (session == null) into.write(piece, 0, want) else session.write(piece, 0, want)
                left -= want
            }
            if (source.read(ByteArray(1), 0, 1) >= 0) throw ArchiveFormatException("XAR: '$name' has more data than its size $size", entryName = name)
            session?.finish()
            return Data(start, heapSize - start, size, ENCODINGS.getValue(method), archived.digest(), extracted.digest())
        }

        fun encoder(id: CodecId): Encoder = options.codecs?.encoder(id) ?: when (id) {
            CodecId.ZLIB -> FlateCodecs.ZLIB
            CodecId.BZIP2 -> Bzip2Codecs.BZIP2
            CodecId.XZ -> LzmaCodecs.XZ
            else -> LzfseCodecs.LZFSE
        }

        fun toc(): String = buildString {
            val style = options.checksum
            eaId = 0
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<xar>\n <toc>\n")
            append("  <checksum style=\"").append(style).append("\">\n")
            append("   <offset>0</offset>\n   <size>").append(checksumSize).append("</size>\n  </checksum>\n")
            for (child in tree.root.children.values) file(child, "  ")
            append(" </toc>\n</xar>\n")
        }

        private var eaId = 0

        private fun StringBuilder.file(node: Node, indent: String) {
            val spec = node.spec
            append(indent).append("<file id=\"").append(node.id).append("\">\n")
            val inner = "$indent "
            node.data?.let { data(it, inner, "data") }
            for ((name, data) in node.attributes) {
                append(inner).append("<ea id=\"").append(eaId++).append("\">\n")
                fields(data, "$inner ")
                text("$inner ", "name", name)
                append(inner).append("</ea>\n")
            }
            if (spec != null) {
                spec.statusChanged?.let { text(inner, "ctime", time(it, spec.name)) }
                spec.lastModified?.let { text(inner, "mtime", time(it, spec.name)) }
                spec.lastAccessed?.let { text(inner, "atime", time(it, spec.name)) }
                spec.groupName?.let { text(inner, "group", it) }
                spec.gid?.let { text(inner, "gid", it.toString()) }
                spec.ownerName?.let { text(inner, "user", it) }
                spec.uid?.let { text(inner, "uid", it.toString()) }
                spec.mode?.let { text(inner, "mode", "0" + it.toString(8).padStart(3, '0')) }
                if (node.type == EntryType.CHARACTER_DEVICE || node.type == EntryType.BLOCK_DEVICE) {
                    append(inner).append("<device>\n")
                    text("$inner ", "major", (spec.deviceMajor ?: 0).toString())
                    text("$inner ", "minor", (spec.deviceMinor ?: 0).toString())
                    append(inner).append("</device>\n")
                }
            }
            when {
                node.original != null -> append(inner).append("<type link=\"").append(node.original!!.id).append("\">hardlink</type>\n")
                node.linked -> append(inner).append("<type link=\"original\">hardlink</type>\n")
                else -> text(inner, "type", TYPES.getValue(node.type))
            }
            if (node.type == EntryType.SYMBOLIC_LINK) {
                append(inner).append("<link type=\"broken\">")
                escape(spec!!.linkTarget!!)
                append("</link>\n")
            }
            name(inner, node.name)
            for (child in node.children.values) file(child, inner)
            append(indent).append("</file>\n")
        }

        private fun StringBuilder.data(data: Data, indent: String, element: String) {
            append(indent).append('<').append(element).append(">\n")
            fields(data, "$indent ")
            append(indent).append("</").append(element).append(">\n")
        }

        private fun StringBuilder.fields(data: Data, indent: String) {
            val style = options.checksum
            text(indent, "length", data.length.toString())
            append(indent).append("<encoding style=\"").append(data.style).append("\"/>\n")
            text(indent, "offset", data.offset.toString())
            text(indent, "size", data.size.toString())
            append(indent).append("<extracted-checksum style=\"").append(style).append("\">").append(hex(data.extracted)).append("</extracted-checksum>\n")
            append(indent).append("<archived-checksum style=\"").append(style).append("\">").append(hex(data.archived)).append("</archived-checksum>\n")
        }

        private fun StringBuilder.text(indent: String, element: String, value: String) {
            append(indent).append('<').append(element).append('>')
            escape(value)
            append("</").append(element).append(">\n")
        }

        /** A name as text, or base64 when it holds characters XML 1.0 cannot carry, as `xar` writes them. */
        private fun StringBuilder.name(indent: String, name: String) {
            if (name.all { it == '\t' || it == '\n' || it == '\r' || it.code >= 0x20 && it.code != 0xFFFE && it.code != 0xFFFF }) {
                text(indent, "name", name)
            } else {
                append(indent).append("<name enctype=\"base64\">").append(base64(name.encodeToByteArray())).append("</name>\n")
            }
        }

        private fun StringBuilder.escape(value: String) {
            for (c in value) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\r' -> append("&#13;")
                    else -> append(c)
                }
            }
        }
    }

    private const val HEADER = 28
    internal val CHECKSUMS = listOf("sha1", "sha256", "sha512", "md5")
    private val ENCODINGS = mapOf(
        CodecId.STORE to "application/octet-stream",
        CodecId.ZLIB to "application/x-gzip",
        CodecId.BZIP2 to "application/x-bzip2",
        CodecId.XZ to "application/x-xz",
        Lzfse.ID to "application/x-lzfse",
    )
    private val TYPES = mapOf(
        EntryType.FILE to "file", EntryType.DIRECTORY to "directory", EntryType.SYMBOLIC_LINK to "symlink",
        EntryType.CHARACTER_DEVICE to "character special", EntryType.BLOCK_DEVICE to "block special",
        EntryType.FIFO to "fifo", EntryType.SOCKET to "socket",
    )

    internal fun checkEncoding(id: CodecId) {
        require(id in ENCODINGS) { "XAR encodes data as ${ENCODINGS.keys.joinToString { it.name }}, not ${id.name}" }
    }

    private fun fail(message: String, name: String): Nothing = throw ArchiveFormatException("XAR: $message", entryName = name)

    /** The deepest path the writer takes, the depth the tree readers here allow. */
    private const val MAX_DEPTH = 255

    /**
     * Refuse text that XML 1.0 cannot carry, or that is not valid UTF-16: a control character
     * makes the whole table ill-formed for xar, bsdtar and 7-Zip, and a lone surrogate would be
     * replaced. Names alone have a base64 form, for control characters only.
     */
    private fun checkText(value: String, entry: String, what: String) {
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> i++
                c.isSurrogate() -> fail("the $what is not valid UTF-16", entry)
                what != "name" && (c.code < 0x20 && c != '\t' && c != '\n' && c != '\r' || c.code == 0xFFFE || c.code == 0xFFFF) ->
                    fail("the $what holds U+${c.code.toString(16).padStart(4, '0').uppercase()}, which XML cannot carry", entry)
            }
            i++
        }
    }

    private fun digest(style: String): XarDigest = XarDigest.of(style)!!

    private fun digestSize(style: String): Int = when (style) {
        "md5" -> 16
        "sha256" -> 32
        "sha512" -> 64
        else -> 20
    }

    /** `YYYY-MM-DDThh:mm:ssZ` in UTC; the fraction is dropped, as `xar` and libarchive read none. */
    private fun time(time: ArchiveTime, name: String): String {
        val seconds = time.epochSeconds
        val days = floorDiv(seconds, 86_400)
        val rest = seconds - days * 86_400
        // Civil date from days since 1970-01-01 (Howard Hinnant's algorithm).
        val z = days + 719_468
        val era = floorDiv(z, 146_097)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = doy - (153 * mp + 2) / 5 + 1
        val month = if (mp < 10) mp + 3 else mp - 9
        val year = yoe + era * 400 + if (month <= 2) 1 else 0
        if (year !in 1..9999) fail("a time in year $year is outside the years 1 to 9999 XAR writes", name)
        fun two(v: Long) = v.toString().padStart(2, '0')
        return "${year.toString().padStart(4, '0')}-${two(month)}-${two(day)}T${two(rest / 3600)}:${two(rest / 60 % 60)}:${two(rest % 60)}Z"
    }

    private fun floorDiv(a: Long, b: Long): Long = if (a >= 0) a / b else -((-a + b - 1) / b)

    private fun hex(bytes: ByteArray): String = buildString {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX[v ushr 4]).append(HEX[v and 15])
        }
    }

    private const val HEX = "0123456789abcdef"
    private const val BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private fun base64(bytes: ByteArray): String = buildString {
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            append(BASE64[b0 ushr 2]).append(BASE64[((b0 and 3) shl 4) or (b1 ushr 4)])
            append(if (i + 1 < bytes.size) BASE64[((b1 and 15) shl 2) or (b2 ushr 6)] else '=')
            append(if (i + 2 < bytes.size) BASE64[b2 and 63] else '=')
            i += 3
        }
    }

    private fun put16(b: ByteArray, p: Int, v: Int) {
        b[p] = (v ushr 8).toByte()
        b[p + 1] = v.toByte()
    }

    private fun put32(b: ByteArray, p: Int, v: Int) {
        put16(b, p, v ushr 16)
        put16(b, p + 2, v)
    }

    private fun put64(b: ByteArray, p: Int, v: Long) {
        put32(b, p, (v ushr 32).toInt())
        put32(b, p + 4, v.toInt())
    }
}
