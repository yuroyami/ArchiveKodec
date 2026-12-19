package io.github.yuroyami.archivekodec.archive.squashfs

import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSink
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodModules
import io.github.yuroyami.archivekodec.codec.deflate.DeflateMethods
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Methods
import io.github.yuroyami.archivekodec.codec.lzma.LzmaMethods
import io.github.yuroyami.archivekodec.codec.lzo.LzoMethods
import io.github.yuroyami.archivekodec.codec.zstd.ZstdMethods
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.text.CharacterCodingException

/**
 * SquashFS 4.0 writer: the image `mksquashfs` makes, from [EntrySpec]s, which [SquashfsReader],
 * `unsquashfs` and the Linux kernel read.
 *
 * Every block, fragment and metadata block is compressed with one compressor of [Compression]
 * (gzip by default), resolved through a codec registry ([METHODS] unless
 * [ArchiveWriteOptions.codecs] gives one), with its [Settings.compressorOptions]; what does not
 * shrink is stored. The compressor options block is written when the options are not the
 * defaults (always for LZ4 and LZO). Files are cut into [Settings.blockSize] blocks; blocks of
 * zeros are stored as holes, and the tail of a file smaller than a block (of every file with
 * [Settings.alwaysFragments]) is packed with others into a fragment block. A file whose content
 * equals an earlier one's shares its blocks and fragment ([Settings.deduplicate]).
 *
 * Directories are written sorted by name, as SquashFS requires, with a directory index for
 * those that span metadata blocks; symbolic links, character and block devices, FIFOs, sockets
 * and hard links (one inode, its link count the number of names) are written as their inodes,
 * owners through the id table, extended attributes in the `user.`, `trusted.` and `security.`
 * namespaces through the xattr table, and inodes through the export table, as `mksquashfs`
 * writes for NFS.
 *
 * Output is a function of the entries and settings (design/stage-6-symmetry.md, D4), as
 * `mksquashfs -reproducible`: the image time is [Settings.modificationTime], a missing time
 * is 0, directories are sorted, inodes are numbered in a fixed order, and the data is written
 * in the order of the entries. Parent directories that no entry names are made with mode 0755,
 * owner 0 and time 0; the root takes the metadata of an entry named `.` or `./`.
 *
 * Dropped, and refused when [ArchiveWriteOptions.strict]: access, change and creation times,
 * owner and group names, Windows attributes, comments, a per-entry method or options (one
 * compressor serves the image), extended attributes outside the three namespaces, times before
 * 1970 or after 2106 (clamped), and a hard link's own metadata where it differs from its
 * target's. Times are rounded down to seconds.
 *
 * Data is streamed to the [RandomAccessSink] a block at a time; memory holds a block, the
 * fragment being filled and the metadata tables. A file found to duplicate an earlier one after
 * its blocks were written is rewound over; bytes it left past the end of the image are zeroed.
 */
public object SquashfsWriter {
    /** The six SquashFS compressors, by the id the superblock stores. */
    public enum class Compression(
        /** The superblock's compression id. */
        public val id: Int,
        /** The codec of its blocks, as [SquashfsReader] lists it. */
        public val codec: CodecId,
        /** A codec of the module that implements it, to name that module when an encoder is missing. */
        private val module: CodecId,
    ) {
        /** zlib streams (1), what `mksquashfs` writes by default. */
        GZIP(1, CodecId.ZLIB, CodecId.ZLIB),
        /** `.lzma` streams (2), which only squashfs-tools reads, not the kernel. */
        LZMA(2, CodecId.LZMA, CodecId.LZMA),
        /** LZO1X blocks (3). */
        LZO(3, CodecId("lzo"), CodecId.LZOP),
        /** `.xz` streams (4) with CRC-32 checks. */
        XZ(4, CodecId.XZ, CodecId.XZ),
        /** LZ4 blocks (5). */
        LZ4(5, CodecId("lz4-block"), CodecId.LZ4),
        /** zstd frames (6). */
        ZSTD(6, CodecId.ZSTD, CodecId.ZSTD);

        internal fun missing(): String = MethodModules.missingEncoder("SquashFS compressor $id, ${name.lowercase()},", module)
    }

    /** The image settings; immutable. Build with `SquashfsWriter.Settings { blockSize = 65536 }`. */
    public class Settings private constructor(builder: Builder) {
        /** The compressor; [Compression.GZIP] by default. */
        public val compression: Compression = builder.compression

        /**
         * The compressor's encoder options, or null for `mksquashfs`'s defaults: `DeflateOptions`
         * (gzip, level 9), `LzmaOptions` (LZMA and xz; for xz its filters are the branch filters
         * to try on each block), `Lz4Options` (level 1; 3 and up are LZ4HC), `ZstdOptions` (level
         * 15), or `LevelOptions`. LZO takes none.
         */
        public val compressorOptions: CodecOptions? = builder.compressorOptions

        /** The data block size, a power of two from 4 KiB to 1 MiB; 128 KiB by default. */
        public val blockSize: Int = builder.blockSize

        /** The image time in the superblock, in seconds since 1970 (`-mkfs-time`); 0 by default. */
        public val modificationTime: Long = builder.modificationTime

        /** Pack small files and tails into fragment blocks; true by default (false is `-no-fragments`). */
        public val fragments: Boolean = builder.fragments

        /** Pack the tail of every file, not only of files smaller than a block (`-always-use-fragments`); false by default. */
        public val alwaysFragments: Boolean = builder.alwaysFragments

        /** Store a file that repeats an earlier one's content once (`-no-duplicates` turns this off); true by default. */
        public val deduplicate: Boolean = builder.deduplicate

        /** Write the export table that NFS needs (`-no-exports` turns this off); true by default. */
        public val exportTable: Boolean = builder.exportTable

        /** Store blocks of zeros as holes (`-no-sparse` turns this off); true by default. */
        public val sparse: Boolean = builder.sparse

        /** Compress the inode, directory, id, xattr and lookup tables (`-noI` turns this off); true by default. */
        public val compressMetadata: Boolean = builder.compressMetadata

        /** Compress data blocks (`-noD` turns this off); true by default. */
        public val compressData: Boolean = builder.compressData

        /** Compress fragment blocks (`-noF` turns this off); true by default. */
        public val compressFragments: Boolean = builder.compressFragments

        /** Pad the image with zeros to a multiple of 4 KiB, as `mksquashfs` does unless `-nopad`; true by default. */
        public val padding: Boolean = builder.padding

        init {
            require(blockSize in MIN_BLOCK..MAX_BLOCK && blockSize and (blockSize - 1) == 0) {
                "SquashFS block size must be a power of two from 4 KiB to 1 MiB, not $blockSize"
            }
            require(modificationTime in 0..0xFFFFFFFFL) { "SquashFS image time must be within 0..4294967295 seconds, not $modificationTime" }
        }

        /** Mutable settings; [build] takes a snapshot. */
        public class Builder public constructor() {
            /** See [Settings.compression]. */
            public var compression: Compression = Compression.GZIP
            /** See [Settings.compressorOptions]. */
            public var compressorOptions: CodecOptions? = null
            /** See [Settings.blockSize]. */
            public var blockSize: Int = 131_072
            /** See [Settings.modificationTime]. */
            public var modificationTime: Long = 0
            /** See [Settings.fragments]. */
            public var fragments: Boolean = true
            /** See [Settings.alwaysFragments]. */
            public var alwaysFragments: Boolean = false
            /** See [Settings.deduplicate]. */
            public var deduplicate: Boolean = true
            /** See [Settings.exportTable]. */
            public var exportTable: Boolean = true
            /** See [Settings.sparse]. */
            public var sparse: Boolean = true
            /** See [Settings.compressMetadata]. */
            public var compressMetadata: Boolean = true
            /** See [Settings.compressData]. */
            public var compressData: Boolean = true
            /** See [Settings.compressFragments]. */
            public var compressFragments: Boolean = true
            /** See [Settings.padding]. */
            public var padding: Boolean = true

            /**
             * Snapshot the settings.
             * @throws IllegalArgumentException for a block size that is not a power of two from
             *   4 KiB to 1 MiB, or an image time outside 32 unsigned bits.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Settings = Settings(this)
        }

        override fun toString(): String = "SquashfsWriter.Settings(compression=$compression, options=$compressorOptions, blockSize=$blockSize, " +
            "modificationTime=$modificationTime, fragments=$fragments, alwaysFragments=$alwaysFragments, deduplicate=$deduplicate, " +
            "exportTable=$exportTable, sparse=$sparse, compressMetadata=$compressMetadata, compressData=$compressData, " +
            "compressFragments=$compressFragments, padding=$padding)"

        /** The defaults and builder-based construction. */
        public companion object {
            /** gzip at level 9, 128 KiB blocks, fragments, deduplication, the export table, padding. */
            @JvmField
            public val DEFAULT: Settings = Builder().build()

            /**
             * Configure settings, for example `SquashfsWriter.Settings { compression = Compression.XZ }`.
             * @throws IllegalArgumentException as [Builder.build] does.
             */
            @JvmStatic
            @Throws(IllegalArgumentException::class)
            public operator fun invoke(configure: Builder.() -> Unit): Settings = Builder().apply(configure).build()
        }
    }

    /**
     * The compressors this writer finds without being given a registry: all six, from the
     * modules it depends on. A registry passed as [ArchiveWriteOptions.codecs] is searched for
     * `squashfs` method encoders instead, so an encoder bound there (such as the umbrella's
     * `Codecs.REGISTRY`) takes their place.
     */
    @JvmField
    public val METHODS: CodecRegistry = CodecRegistry.EMPTY
        .withMethodEncoder("squashfs", "1", DeflateMethods.SQUASHFS_ZLIB_ENCODER)
        .withMethodEncoder("squashfs", "2", LzmaMethods.SQUASHFS_LZMA_ENCODER)
        .withMethodEncoder("squashfs", "3", LzoMethods.SQUASHFS_LZO_ENCODER)
        .withMethodEncoder("squashfs", "4", LzmaMethods.SQUASHFS_XZ_ENCODER)
        .withMethodEncoder("squashfs", "5", Lz4Methods.SQUASHFS_LZ4_ENCODER)
        .withMethodEncoder("squashfs", "6", ZstdMethods.SQUASHFS_ZSTD_ENCODER)

    /**
     * Write [entries] as one image in memory (see the class description). Data given as a
     * source is read once.
     *
     * @throws ArchiveFormatException for an invalid or repeated name, a hard link to no earlier
     *   file, data that ends before or runs past its size, a value SquashFS cannot hold, or, when
     *   strict, metadata SquashFS drops.
     * @throws ArchiveUnsupportedException if the registry has no encoder for the compressor.
     * @throws IllegalArgumentException if the compressor does not take [settings]' options.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the image cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        entries: List<EntrySpec>,
        settings: Settings = Settings.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): ByteArray {
        val sink = ByteArrayRandomAccessSink(64 * 1024)
        writeEntries(entries, sink, settings, options)
        return sink.toByteArray()
    }

    /**
     * Write [entries] as one image to [sink] from offset 0 and return the image's size with its
     * padding. The sink is not closed. Data goes to the sink a block at a time; the tables and
     * the superblock follow at the end.
     *
     * @throws ArchiveFormatException as the in-memory overload does.
     * @throws ArchiveUnsupportedException if the registry has no encoder for the compressor.
     * @throws IllegalArgumentException if the compressor does not take [settings]' options.
     * @throws ArchiveException if the sink fails.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        entries: List<EntrySpec>,
        sink: RandomAccessSink,
        settings: Settings = Settings.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): Long {
        val codecs = options.codecs ?: METHODS
        val encoder = codecs.methodEncoder("squashfs", settings.compression.id.toString())
            ?: throw ArchiveUnsupportedException(settings.compression.missing())
        encoder.check(settings.compressorOptions)
        val tree = Tree(options.strict)
        for (entry in entries) tree.add(entry)
        return Image(tree, encoder, settings, sink).write()
    }

    // ---- The tree ----

    /** One inode: shared by the names of a hard link. */
    private class Inode(val type: EntryType, val spec: EntrySpec?) {
        var links = 0
        var number = 0L
        /** Where it was written: (block start relative to the inode table) shl 16 or offset; -1 before. */
        var ref = -1L
        var xattrs: List<Pair<ByteArray, ByteArray>> = emptyList()
        var xattrIndex = NO_XATTR

        // File data, once written.
        var blocksStart = 0L
        var blockSizes = IntArray(0)
        var fragment = NO_FRAGMENT
        var fragmentOffset = 0

        val basicType: Int get() = when (type) {
            EntryType.DIRECTORY -> 1
            EntryType.FILE -> 2
            EntryType.SYMBOLIC_LINK -> 3
            EntryType.BLOCK_DEVICE -> 4
            EntryType.CHARACTER_DEVICE -> 5
            EntryType.FIFO -> 6
            EntryType.SOCKET -> 7
            EntryType.HARD_LINK -> error("a hard link has no inode of its own")
        }
    }

    private class Node(val name: ByteArray, var inode: Inode, val parent: Node?) {
        val children = HashMap<String, Node>()
        var sorted: List<Node> = emptyList()
        val isDirectory: Boolean get() = inode.type == EntryType.DIRECTORY
    }

    private class Tree(val strict: Boolean) {
        val root = Node(ByteArray(0), Inode(EntryType.DIRECTORY, null), null)
        private var rootNamed = false
        /** Every named node by its path without a trailing slash, for hard links. */
        private val byPath = HashMap<String, Node>()
        /** Directories made for a path before an entry named them. */
        private val implicit = HashSet<Node>()
        /** The file inodes in entry order, whose data is written in that order. */
        val files = ArrayList<Inode>()

        fun fail(message: String, entry: EntrySpec): Nothing = throw ArchiveFormatException("SquashFS: $message", entryName = entry.name)

        fun add(entry: EntrySpec) {
            val isDirectory = entry.type == EntryType.DIRECTORY
            if (entry.name == "." || entry.name == "./") {
                if (!isDirectory) fail("'${entry.name}' names the root, which is a directory", entry)
                if (rootNamed) fail("the root is named twice", entry)
                rootNamed = true
                root.inode = Inode(EntryType.DIRECTORY, entry).also { checkMetadata(entry, it) }
                return
            }
            var path = entry.name
            if (path.endsWith('/')) {
                if (!isDirectory) fail("'${entry.name}' ends with a slash but is a ${entry.type}", entry)
                path = path.dropLast(1)
            }
            val parts = path.split('/')
            for (part in parts) {
                if (part.isEmpty() || part == "." || part == ".." || '\u0000' in part) {
                    fail("'${entry.name}' is not a relative path of names (empty, '.', '..' or NUL)", entry)
                }
            }
            var parent = root
            for ((index, part) in parts.withIndex()) {
                val last = index == parts.lastIndex
                val existing = parent.children[part]
                if (!last) {
                    parent = when {
                        existing == null -> Node(encodeName(part, entry), Inode(EntryType.DIRECTORY, null), parent).also {
                            parent.children[part] = it
                            implicit += it
                            byPath[parts.subList(0, index + 1).joinToString("/")] = it
                        }
                        existing.isDirectory -> existing
                        else -> fail("'${entry.name}' lies under '${parts.subList(0, index + 1).joinToString("/")}', which is not a directory", entry)
                    }
                    continue
                }
                if (existing != null) {
                    if (isDirectory && existing in implicit) {
                        implicit -= existing
                        existing.inode = Inode(EntryType.DIRECTORY, entry).also { checkMetadata(entry, it) }
                        return
                    }
                    fail("'${entry.name}' is named twice", entry)
                }
                val inode = if (entry.type == EntryType.HARD_LINK) linked(entry) else Inode(entry.type, entry).also { checkMetadata(entry, it) }
                val node = Node(encodeName(part, entry), inode, parent)
                parent.children[part] = node
                byPath[path] = node
                if (inode.type == EntryType.FILE && entry.type != EntryType.HARD_LINK) files += inode
            }
        }

        private fun linked(entry: EntrySpec): Inode {
            val target = byPath[entry.linkTarget!!.trimEnd('/')]
                ?: fail("hard link to '${entry.linkTarget}', which no earlier entry names", entry)
            if (target.isDirectory) fail("hard link to the directory '${entry.linkTarget}'", entry)
            val spec = target.inode.spec!!
            if (strict) {
                val differs = listOfNotNull(
                    "mode".takeIf { entry.mode != null && entry.mode != spec.mode },
                    "uid".takeIf { entry.uid != null && entry.uid != spec.uid },
                    "gid".takeIf { entry.gid != null && entry.gid != spec.gid },
                    "lastModified".takeIf { entry.lastModified != null && entry.lastModified?.epochSeconds != spec.lastModified?.epochSeconds },
                    "xattrs".takeIf { entry.xattrs.isNotEmpty() },
                )
                if (differs.isNotEmpty()) {
                    fail("a hard link shares its target's inode, so its own ${differs.joinToString()} would be dropped; strict writing refuses", entry)
                }
            }
            return target.inode
        }

        private fun encodeName(part: String, entry: EntrySpec): ByteArray {
            val bytes = try {
                part.encodeToByteArray(throwOnInvalidSequence = true)
            } catch (error: CharacterCodingException) {
                throw ArchiveFormatException("SquashFS: '${entry.name}' is not valid Unicode", entryName = entry.name, cause = error)
            }
            if (bytes.size > MAX_NAME) fail("a name in '${entry.name}' is ${bytes.size} bytes, above SquashFS's $MAX_NAME", entry)
            return bytes
        }

        /** Check what the inode can hold, refusing what strict writing would drop. */
        private fun checkMetadata(entry: EntrySpec, inode: Inode) {
            if ((entry.uid ?: 0) > 0xFFFFFFFFL || (entry.gid ?: 0) > 0xFFFFFFFFL) fail("uid and gid must fit 32 bits", entry)
            if (entry.type == EntryType.CHARACTER_DEVICE || entry.type == EntryType.BLOCK_DEVICE) {
                if ((entry.deviceMajor ?: 0) > 0xFFF || (entry.deviceMinor ?: 0) > 0xFFFFF) {
                    fail("device ${entry.deviceMajor}:${entry.deviceMinor} passes Linux's 12-bit major and 20-bit minor", entry)
                }
            }
            if (entry.type == EntryType.SYMBOLIC_LINK && entry.linkTarget!!.encodeToByteArray().size > MAX_TARGET) {
                fail("a symbolic link target above $MAX_TARGET bytes", entry)
            }
            val kept = ArrayList<Pair<ByteArray, ByteArray>>()
            val dropped = ArrayList<String>()
            for ((key, value) in entry.xattrs) {
                if (XATTR_PREFIXES.any { key.startsWith(it) && key.length > it.length }) kept += key.encodeToByteArray() to value
                else dropped += "xattr $key"
            }
            inode.xattrs = kept.sortedWith { a, b -> compareBytes(a.first, b.first) }
            if (strict) {
                val seconds = entry.lastModified?.epochSeconds
                dropped += listOfNotNull(
                    "lastAccessed".takeIf { entry.lastAccessed != null },
                    "statusChanged".takeIf { entry.statusChanged != null },
                    "created".takeIf { entry.created != null },
                    "ownerName".takeIf { entry.ownerName != null },
                    "groupName".takeIf { entry.groupName != null },
                    "windowsAttributes".takeIf { entry.windowsAttributes != null },
                    "comment".takeIf { entry.comment != null },
                    "method".takeIf { entry.method != null },
                    "lastModified outside 1970 to 2106".takeIf { seconds != null && seconds !in 0..0xFFFFFFFFL },
                )
                if (dropped.isNotEmpty()) {
                    fail("SquashFS cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entry)
                }
            }
        }
    }

    // ---- Metadata blocks ----

    /** A table of metadata blocks: 8 KiB of data each, compressed when that shrinks them. */
    private class MetadataWriter(private val compress: ((ByteArray) -> ByteArray)?) {
        val out = ByteArrayBuilder(8192)
        private val block = ByteArray(METADATA_BLOCK)
        private var fill = 0
        /** The relative start of each block written, for the lookup tables' indexes. */
        val starts = ArrayList<Long>()

        /** The relative start of the block being filled. */
        val blockStart: Long get() = out.size.toLong()

        /** The offset in the block being filled. */
        val offset: Int get() = fill

        /** Bytes written so far, uncompressed. */
        var written = 0L
            private set

        /** A reference to the next byte: block start shl 16 or offset. */
        val ref: Long get() = (blockStart shl 16) or fill.toLong()

        fun write(bytes: ByteArray, from: Int = 0, length: Int = bytes.size) {
            var at = from
            var left = length
            while (left > 0) {
                val n = minOf(left, METADATA_BLOCK - fill)
                bytes.copyInto(block, fill, at, at + n)
                fill += n; at += n; left -= n; written += n
                if (fill == METADATA_BLOCK) flush()
            }
        }

        fun flush() {
            if (fill == 0) return
            starts += out.size.toLong()
            val data = block.copyOf(fill)
            val packed = compress?.invoke(data)
            if (packed != null && packed.size < fill) {
                out.append(packed.size.toByte()); out.append((packed.size ushr 8).toByte())
                out.append(packed)
            } else {
                val header = fill or 0x8000
                out.append(header.toByte()); out.append((header ushr 8).toByte())
                out.append(data)
            }
            fill = 0
        }

        fun finish(): ByteArray {
            flush()
            return out.toByteArray()
        }
    }

    /** Little-endian fields for one inode or record. */
    private class Fields(capacity: Int) {
        val out = ByteArrayBuilder(capacity)
        fun u16(v: Int) { out.append(v.toByte()); out.append((v ushr 8).toByte()) }
        fun u32(v: Long) { for (i in 0 until 4) out.append((v ushr (8 * i)).toByte()) }
        fun u64(v: Long) { for (i in 0 until 8) out.append((v ushr (8 * i)).toByte()) }
        fun bytes(b: ByteArray) { out.append(b) }
        fun take(): ByteArray = out.takeByteArray()
    }

    // ---- The image ----

    private class Image(val tree: Tree, val encoder: MethodEncoder, val settings: Settings, val sink: RandomAccessSink) {
        private val blockSize = settings.blockSize
        private val options = settings.compressorOptions
        private val compress: (ByteArray) -> ByteArray = { encoder.encodeToArray(it, options) }
        private var position = 0L

        private fun put(bytes: ByteArray, from: Int = 0, length: Int = bytes.size) {
            sink.write(position, bytes, from, length)
            position += length
        }

        fun write(): Long {
            // The compressor options, as an image of blocks this size needs them.
            val properties = encoder.encode(ByteArray(blockSize), options, ByteSink { _, _, _ -> })
            position = SUPERBLOCK.toLong()
            if (properties.isNotEmpty()) {
                val header = properties.size or 0x8000
                put(byteArrayOf(header.toByte(), (header ushr 8).toByte()))
                put(properties)
            }
            for (inode in tree.files) writeData(inode)
            flushFragment()
            return writeTables(properties.isNotEmpty())
        }

        // ---- Data ----

        private val fragmentBuffer = ByteArray(blockSize)
        private var fragmentFill = 0
        private val fragmentEntries = ArrayList<Long>() // start, size word pairs
        private val written = HashMap<String, Inode>()
        private val block = ByteArray(blockSize)

        private fun writeData(inode: Inode) {
            val spec = inode.spec!!
            val size = spec.size
            if (size == 0L) {
                spec.openData().let { checkEnd(it, spec) }
                return
            }
            val tail = settings.fragments && size % blockSize != 0L && (size < blockSize || settings.alwaysFragments)
            val blocks = if (tail) size / blockSize else (size + blockSize - 1) / blockSize
            if (blocks > Int.MAX_VALUE / 4) throw ArchiveUnsupportedException("SquashFS: a file of $blocks blocks is not supported", entryName = spec.name)
            val source = spec.openData()
            val sha = if (settings.deduplicate) Sha256() else null
            val start = position
            val sizes = IntArray(blocks.toInt())
            for (i in sizes.indices) {
                val n = minOf(blockSize.toLong(), size - i.toLong() * blockSize).toInt()
                readFully(source, block, n, spec)
                sha?.update(block, 0, n)
                sizes[i] = writeBlock(block, n)
            }
            var tailBytes: ByteArray? = null
            if (tail) {
                val n = (size - blocks * blockSize).toInt()
                tailBytes = ByteArray(n).also { readFully(source, it, n, spec); sha?.update(it, 0, n) }
            }
            checkEnd(source, spec)
            if (sha != null) {
                val key = sha.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } + ":" + size
                val earlier = written[key]
                if (earlier != null) {
                    position = start // the blocks just written are written over
                    inode.blocksStart = earlier.blocksStart
                    inode.blockSizes = earlier.blockSizes
                    inode.fragment = earlier.fragment
                    inode.fragmentOffset = earlier.fragmentOffset
                    return
                }
                written[key] = inode
            }
            inode.blocksStart = start
            inode.blockSizes = sizes
            if (tailBytes != null) {
                if (fragmentFill + tailBytes.size > blockSize) flushFragment()
                inode.fragment = fragmentEntries.size / 2L
                inode.fragmentOffset = fragmentFill
                tailBytes.copyInto(fragmentBuffer, fragmentFill)
                fragmentFill += tailBytes.size
            }
        }

        /** Write one data block of [n] bytes; its size word (0 for a hole). */
        private fun writeBlock(bytes: ByteArray, n: Int): Int {
            if (settings.sparse && isZero(bytes, n)) return 0
            val data = if (n == bytes.size) bytes else bytes.copyOf(n)
            if (settings.compressData) {
                val packed = compress(data)
                if (packed.size < n) {
                    put(packed)
                    return packed.size
                }
            }
            put(bytes, 0, n)
            return n or UNCOMPRESSED_BLOCK
        }

        private fun flushFragment() {
            if (fragmentFill == 0) return
            val data = fragmentBuffer.copyOf(fragmentFill)
            val start = position
            val packed = if (settings.compressFragments) compress(data) else null
            val word = if (packed != null && packed.size < fragmentFill) {
                put(packed)
                packed.size
            } else {
                put(data)
                fragmentFill or UNCOMPRESSED_BLOCK
            }
            fragmentEntries += start
            fragmentEntries += word.toLong()
            fragmentFill = 0
        }

        private fun readFully(source: ByteSource, into: ByteArray, n: Int, spec: EntrySpec) {
            var at = 0
            while (at < n) {
                val read = source.read(into, at, n - at)
                if (read < 0) throw ArchiveFormatException("SquashFS: '${spec.name}' ended before its size ${spec.size}", entryName = spec.name)
                FailStop.checkRead(read, n - at, "SquashFS", spec.name)
                at += read
            }
        }

        private fun checkEnd(source: ByteSource, spec: EntrySpec) {
            if (source.read(ByteArray(1), 0, 1) >= 0) throw ArchiveFormatException("SquashFS: '${spec.name}' has more data than its size ${spec.size}", entryName = spec.name)
        }

        // ---- Tables ----

        private val metadataCompress = if (settings.compressMetadata) compress else null
        private val inodes = MetadataWriter(metadataCompress)
        private val directories = MetadataWriter(metadataCompress)
        private val ids = ArrayList<Long>()
        private val idIndex = HashMap<Long, Int>()
        private val xattrValues = MetadataWriter(metadataCompress)
        private val xattrIds = ArrayList<LongArray>() // ref, count, size
        private val xattrIndex = HashMap<String, Int>()
        private var inodeCount = 0L
        private val byNumber = ArrayList<Long>()

        private fun id(value: Long): Int = idIndex.getOrPut(value) {
            if (ids.size == 65_536) throw ArchiveFormatException("SquashFS: more than 65536 distinct uids and gids")
            ids += value
            ids.size - 1
        }

        /** A directory being walked, and the index of its next child. */
        private class Visit(val dir: Node, val parent: Long) {
            var next = 0
        }

        // The tree is walked with a stack, not by recursion, so a deep tree cannot run out of the
        // thread's stack; on Windows a thread's stack is 1 MiB.

        /** Sort every directory's children and number the inodes, a directory's children before its subtrees'. */
        private fun number(root: Node) {
            fun sort(dir: Node) {
                dir.sorted = dir.children.values.sortedWith { a, b -> compareBytes(a.name, b.name) }
            }
            sort(root)
            val stack = arrayListOf(Visit(root, 0))
            while (stack.isNotEmpty()) {
                val visit = stack.last()
                if (visit.next == visit.dir.sorted.size) {
                    stack.removeAt(stack.lastIndex)
                    continue
                }
                val child = visit.dir.sorted[visit.next++]
                child.inode.links++
                if (child.inode.number == 0L) child.inode.number = ++inodeCount
                if (child.isDirectory) {
                    sort(child)
                    stack += Visit(child, 0)
                }
            }
        }

        private fun writeTables(compressorOptions: Boolean): Long {
            val root = tree.root
            root.inode.links = 1
            number(root)
            root.inode.number = ++inodeCount
            writeDirectory(root, inodeCount + 1)

            val inodeTable = position
            put(inodes.finish())
            val directoryTable = position
            put(directories.finish())
            val fragmentTable = lookupTable(fragmentEntries.size / 2, 16) { i, f -> f.u64(fragmentEntries[2 * i]); f.u32(fragmentEntries[2 * i + 1]); f.u32(0) }
            val exportTable = if (settings.exportTable) {
                lookupTable(inodeCount.toInt(), 8) { i, f -> f.u64(byNumber[i]) }
            } else NONE
            val idTable = lookupTable(ids.size, 4) { i, f -> f.u32(ids[i]) }
            val xattrTable = if (xattrIds.isEmpty()) NONE else {
                val values = position
                put(xattrValues.finish())
                val table = MetadataWriter(metadataCompress)
                for (record in xattrIds) {
                    val f = Fields(16)
                    f.u64(record[0]); f.u32(record[1]); f.u32(record[2])
                    table.write(f.take())
                }
                val blocks = position
                put(table.finish())
                val header = position
                val f = Fields(16 + 8 * table.starts.size)
                f.u64(values); f.u32(xattrIds.size.toLong()); f.u32(0)
                for (start in table.starts) f.u64(blocks + start)
                put(f.take())
                header
            }
            val end = position

            var flags = DUPLICATES.takeIf { settings.deduplicate } ?: 0
            if (!settings.compressMetadata) flags = flags or UNCOMPRESSED_INODES or UNCOMPRESSED_XATTRS or UNCOMPRESSED_IDS
            if (!settings.compressData) flags = flags or UNCOMPRESSED_DATA
            if (!settings.compressFragments) flags = flags or UNCOMPRESSED_FRAGMENTS
            if (!settings.fragments) flags = flags or NO_FRAGMENTS
            if (settings.alwaysFragments) flags = flags or ALWAYS_FRAGMENTS
            if (settings.exportTable) flags = flags or EXPORTABLE
            if (compressorOptions) flags = flags or COMPRESSOR_OPTIONS

            val sb = Fields(SUPERBLOCK)
            sb.u32(MAGIC); sb.u32(inodeCount); sb.u32(settings.modificationTime); sb.u32(blockSize.toLong())
            sb.u32(fragmentEntries.size / 2L); sb.u16(settings.compression.id); sb.u16(blockSize.countTrailingZeroBits())
            sb.u16(flags); sb.u16(ids.size); sb.u16(4); sb.u16(0)
            sb.u64(root.inode.ref); sb.u64(end); sb.u64(idTable); sb.u64(xattrTable)
            sb.u64(inodeTable); sb.u64(directoryTable); sb.u64(fragmentTable); sb.u64(exportTable)
            sink.write(0, sb.take())

            // Padding, and zeros over what a rewound duplicate left past the end.
            val padded = if (settings.padding) (end + PAD - 1) / PAD * PAD else end
            val total = maxOf(padded, sink.size)
            val zeros = ByteArray(PAD)
            var at = end
            while (at < total) {
                val n = minOf(PAD.toLong(), total - at).toInt()
                sink.write(at, zeros, 0, n)
                at += n
            }
            return total
        }

        /** A lookup table of [count] records of [size] bytes: its metadata blocks, then their positions; the latter's position. */
        private fun lookupTable(count: Int, size: Int, record: (Int, Fields) -> Unit): Long {
            val table = MetadataWriter(metadataCompress)
            for (i in 0 until count) {
                val f = Fields(size)
                record(i, f)
                table.write(f.take())
            }
            val blocks = position
            put(table.finish())
            val index = position
            val f = Fields(8 * table.starts.size)
            for (start in table.starts) f.u64(blocks + start)
            put(f.take())
            return index
        }

        /** Write [root]'s subtree: for each directory, its children's subtrees and inodes, then its listing and inode. */
        private fun writeDirectory(root: Node, parent: Long) {
            val stack = arrayListOf(Visit(root, parent))
            while (stack.isNotEmpty()) {
                val visit = stack.last()
                val dir = visit.dir
                if (visit.next == dir.sorted.size) {
                    stack.removeAt(stack.lastIndex)
                    writeListing(dir, visit.parent)
                    continue
                }
                val child = dir.sorted[visit.next++]
                when {
                    child.isDirectory -> stack += Visit(child, dir.inode.number)
                    child.inode.ref < 0 -> writeInode(child.inode, null)
                }
            }
        }

        /** Write [dir]'s listing, then its inode; its children's inodes are written. */
        private fun writeListing(dir: Node, parent: Long) {
            // The listing: runs of entries under headers that share an inode block.
            val listingStart = directories.ref
            val listingWritten = directories.written
            val indexes = ArrayList<Triple<Long, Long, ByteArray>>() // offset in the listing, block, first name
            var count = 0
            var headerBlock = 0L
            var headerBase = 0L
            val pending = ArrayList<Node>()
            fun flushRun() {
                if (pending.isEmpty()) return
                val f = Fields(12 + pending.size * 16)
                f.u32(pending.size - 1L); f.u32(headerBlock); f.u32(headerBase)
                for (node in pending) {
                    f.u16((node.inode.ref and 0xFFFF).toInt())
                    f.u16((node.inode.number - headerBase).toInt() and 0xFFFF)
                    f.u16(node.inode.basicType)
                    f.u16(node.name.size - 1)
                    f.bytes(node.name)
                }
                directories.write(f.take())
                pending.clear()
            }
            // A run is written when the next begins, so a header's position is known as it starts.
            var at = directories.written
            var first = true
            for (child in dir.sorted) {
                val block = child.inode.ref ushr 16
                val entrySize = 8 + child.name.size
                val crosses = (at % METADATA_BLOCK) + entrySize > METADATA_BLOCK
                val newHeader = first || count == 256 || block != headerBlock ||
                    child.inode.number - headerBase !in -32768L..32767L || crosses
                if (newHeader) {
                    flushRun()
                    if (!first && crosses) indexes += Triple(at - listingWritten, directories.blockStart, child.name)
                    headerBlock = block
                    headerBase = child.inode.number
                    count = 0
                    at += 12
                    first = false
                }
                pending += child
                count++
                at += entrySize
            }
            flushRun()
            val listingSize = directories.written - listingWritten
            writeInode(dir.inode, DirectoryListing(listingStart, listingSize, indexes, parent, dir.sorted.count { it.isDirectory }))
        }

        private class DirectoryListing(val ref: Long, val size: Long, val indexes: List<Triple<Long, Long, ByteArray>>, val parent: Long, val subdirectories: Int)

        private fun xattrIndexOf(inode: Inode): Long {
            if (inode.xattrs.isEmpty()) return NO_XATTR
            val key = inode.xattrs.joinToString("\u0000") { (k, v) -> k.decodeToString() + "=" + v.joinToString(",") }
            return xattrIndex.getOrPut(key) {
                val ref = xattrValues.ref
                var size = 0L
                for ((name, value) in inode.xattrs) {
                    val text = name.decodeToString()
                    val prefix = XATTR_PREFIXES.indexOfFirst { text.startsWith(it) }
                    val suffix = name.copyOfRange(XATTR_PREFIXES[prefix].length, name.size)
                    val f = Fields(8 + suffix.size + value.size)
                    f.u16(prefix); f.u16(suffix.size); f.bytes(suffix); f.u32(value.size.toLong()); f.bytes(value)
                    xattrValues.write(f.take())
                    size += name.size + 1 + value.size
                }
                xattrIds += longArrayOf(ref, inode.xattrs.size.toLong(), size)
                xattrIds.size - 1
            }.toLong()
        }

        private fun writeInode(inode: Inode, listing: DirectoryListing?) {
            val spec = inode.spec
            val xattr = xattrIndexOf(inode)
            val mode = spec?.mode ?: when (inode.type) {
                EntryType.DIRECTORY -> 0x1ED
                EntryType.SYMBOLIC_LINK -> 0x1FF
                else -> 0x1A4
            }
            val time = (spec?.lastModified?.epochSeconds ?: 0L).coerceIn(0L, 0xFFFFFFFFL)
            val uid = id(spec?.uid ?: 0)
            val gid = id(spec?.gid ?: 0)
            val extended = xattr != NO_XATTR
            val f = Fields(64)
            fun header(type: Int) {
                f.u16(type); f.u16(mode); f.u16(uid); f.u16(gid); f.u32(time); f.u32(inode.number)
            }
            when (inode.type) {
                EntryType.DIRECTORY -> {
                    val l = listing!!
                    val links = 2L + l.subdirectories
                    val start = l.ref ushr 16
                    val offset = (l.ref and 0xFFFF).toInt()
                    if (!extended && l.indexes.isEmpty() && l.size + 3 <= 0xFFFF) {
                        header(1)
                        f.u32(start); f.u32(links); f.u16((l.size + 3).toInt()); f.u16(offset); f.u32(l.parent)
                    } else {
                        header(8)
                        f.u32(links); f.u32(l.size + 3); f.u32(start); f.u32(l.parent)
                        f.u16(l.indexes.size); f.u16(offset); f.u32(xattr)
                        for ((index, block, name) in l.indexes) {
                            f.u32(index); f.u32(block); f.u32(name.size - 1L); f.bytes(name)
                        }
                    }
                }
                EntryType.FILE -> {
                    val size = spec!!.size
                    val fragment = inode.fragment
                    if (!extended && inode.links == 1 && inode.blocksStart <= 0xFFFFFFFFL && size <= 0xFFFFFFFFL) {
                        header(2)
                        f.u32(inode.blocksStart); f.u32(fragment); f.u32(inode.fragmentOffset.toLong()); f.u32(size)
                    } else {
                        header(9)
                        f.u64(inode.blocksStart); f.u64(size); f.u64(0); f.u32(inode.links.toLong())
                        f.u32(fragment); f.u32(inode.fragmentOffset.toLong()); f.u32(xattr)
                    }
                    for (word in inode.blockSizes) f.u32(word.toLong() and 0xFFFFFFFFL)
                }
                EntryType.SYMBOLIC_LINK -> {
                    val target = spec!!.linkTarget!!.encodeToByteArray()
                    header(if (extended) 10 else 3)
                    f.u32(inode.links.toLong()); f.u32(target.size.toLong()); f.bytes(target)
                    if (extended) f.u32(xattr)
                }
                EntryType.BLOCK_DEVICE, EntryType.CHARACTER_DEVICE -> {
                    val major = spec!!.deviceMajor ?: 0
                    val minor = spec.deviceMinor ?: 0
                    header(if (extended) inode.basicType + 7 else inode.basicType)
                    f.u32(inode.links.toLong())
                    f.u32((minor and 0xFF) or (major shl 8) or ((minor and 0xFFF00) shl 12))
                    if (extended) f.u32(xattr)
                }
                EntryType.FIFO, EntryType.SOCKET -> {
                    header(if (extended) inode.basicType + 7 else inode.basicType)
                    f.u32(inode.links.toLong())
                    if (extended) f.u32(xattr)
                }
                EntryType.HARD_LINK -> error("hard links share their target's inode")
            }
            inode.ref = inodes.ref
            while (byNumber.size < inode.number) byNumber += 0L
            byNumber[(inode.number - 1).toInt()] = inode.ref
            inodes.write(f.take())
        }
    }

    private fun isZero(bytes: ByteArray, n: Int): Boolean {
        for (i in 0 until n) if (bytes[i].toInt() != 0) return false
        return true
    }

    /** Unsigned byte order, as SquashFS sorts directory entries. */
    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    private val XATTR_PREFIXES = listOf("user.", "trusted.", "security.")

    private const val MAGIC = 0x73717368L
    private const val SUPERBLOCK = 96
    private const val METADATA_BLOCK = 8192
    private const val MIN_BLOCK = 4096
    private const val MAX_BLOCK = 1 shl 20
    private const val MAX_NAME = 256
    private const val MAX_TARGET = 65535
    private const val PAD = 4096
    private const val NONE = -1L
    private const val NO_FRAGMENT = 0xFFFFFFFFL
    private const val NO_XATTR = 0xFFFFFFFFL
    private const val UNCOMPRESSED_BLOCK = 1 shl 24

    private const val UNCOMPRESSED_INODES = 0x0001
    private const val UNCOMPRESSED_DATA = 0x0002
    private const val UNCOMPRESSED_FRAGMENTS = 0x0008
    private const val NO_FRAGMENTS = 0x0010
    private const val ALWAYS_FRAGMENTS = 0x0020
    private const val DUPLICATES = 0x0040
    private const val EXPORTABLE = 0x0080
    private const val UNCOMPRESSED_XATTRS = 0x0100
    private const val COMPRESSOR_OPTIONS = 0x0400
    private const val UNCOMPRESSED_IDS = 0x0800
}
