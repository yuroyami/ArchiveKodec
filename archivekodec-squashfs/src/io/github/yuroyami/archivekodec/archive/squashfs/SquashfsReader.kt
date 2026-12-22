package io.github.yuroyami.archivekodec.archive.squashfs

import io.github.yuroyami.archivekodec.archive.BlockCache
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.codec.deflate.DeflateMethods
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Methods
import io.github.yuroyami.archivekodec.codec.lzma.LzmaMethods
import io.github.yuroyami.archivekodec.codec.lzo.LzoMethods
import io.github.yuroyami.archivekodec.codec.zstd.ZstdMethods
import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le

/**
 * SquashFS 4.0 reader, the read-only filesystem of Linux live media, snaps and Android and
 * OpenWrt images. Blocks may be compressed with gzip, LZMA, LZO, xz (with any branch
 * filter but RISC-V), LZ4 or zstd, as the superblock says.
 *
 * Directories are listed with a trailing slash. A symbolic link is listed with its link
 * mode and reads as its target text; devices, FIFOs and sockets are listed with their modes
 * and read as empty. Hard links list each name with the shared contents. Sparse blocks read
 * as zeros; for the ratio limit, a file with sparse blocks is measured against the larger of
 * its stored bytes and the whole image's size. Names are decoded with [nameDecoder] (UTF-8 by default). Owners are listed
 * as numeric ids, and extended attributes in the `user.`, `trusted.` and `security.` namespaces
 * as [ArchiveEntry.xattrs] (a damaged xattr table lists none). [limits] caps the listing count
 * and supplies the default policy for each read.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class SquashfsReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8

    /** A listed member's data: a file's blocks and fragment, or a link target. */
    private class Item(
        val blocksStart: Long, val fragment: Long, val fragmentOffset: Long,
        val blockList: Long, val blockListOffset: Int, val target: ByteArray?,
    )

    private class Directory(val entries: List<ArchiveEntry>, val items: List<Item>)

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    override val format: ArchiveFormat = ArchiveFormat.SQUASHFS

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "SquashfsReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    private fun directory(): Directory = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close() {
        metadataCache.clear()
        xattrCache.clear()
        fragments.clear()
        ownedSource.close()
    }

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "SquashFS")
        val item = directory.items[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            when {
                item.target != null -> item.target.copyOf()
                listed.isDirectory || listed.size == 0L -> ByteArray(0)
                else -> fileBytes(item, listed.size, limits)
            }
        }
    }

    /** Stream a file to [sink] a block at a time, so memory is a block, not the file. */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "SquashFS")
        val item = directory.items[listed.slotIn(this)]
        if (item.target != null || listed.isDirectory || listed.size == 0L) return super.read(listed, sink, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            var written = 0L
            fileData(item, listed.size, limits) { bytes, offset, length ->
                sink.write(bytes, offset, length)
                written += length
            }
            written
        }
    }

    // ---- Superblock ----

    private var compression = 0
    private var blockSize = 0
    private var bytesUsed = 0L
    private var inodeTable = 0L
    private var directoryTable = 0L
    private var fragmentTable = 0L
    private var fragmentCount = 0L
    private var idCount = 0
    private var idTable = 0L
    private var xattrTable = NONE
    private var ids: LongArray? = null
    private lateinit var blockLimits: ArchiveLimits
    private lateinit var metadataLimits: ArchiveLimits

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("SquashFS: $message", offset)

    private fun parse(): Directory {
        // A failed parse may be retried: read the id and xattr tables afresh.
        ids = null
        xattrCache.clear()
        if (source.size < SUPERBLOCK) fail("file is shorter than the superblock", 0)
        val sb = source.readFully(0, SUPERBLOCK)
        if (readU32Le(sb, 0) != MAGIC) fail("missing hsqs signature", 0)
        val major = readU16Le(sb, 28)
        val minor = readU16Le(sb, 30)
        if (major != 4 || minor != 0) throw ArchiveUnsupportedException("SquashFS: version $major.$minor is not supported; only 4.0 is", 28)
        compression = readU16Le(sb, 20)
        if (compression !in GZIP..ZSTD) throw ArchiveUnsupportedException("SquashFS: unknown compression id $compression", 20)
        blockSize = readU32Le(sb, 12).let { if (it > MAX_BLOCK) fail("block size $it is above $MAX_BLOCK", 12) else it.toInt() }
        if (blockSize < MIN_BLOCK || blockSize and (blockSize - 1) != 0 || 1 shl readU16Le(sb, 22) != blockSize) {
            fail("block size $blockSize does not match its log ${readU16Le(sb, 22)}", 12)
        }
        fragmentCount = readU32Le(sb, 16)
        bytesUsed = readI64(sb, 40)
        if (bytesUsed < SUPERBLOCK || bytesUsed > source.size) fail("image claims $bytesUsed bytes but the file has ${source.size}", 40)
        inodeTable = readI64(sb, 64)
        directoryTable = readI64(sb, 72)
        fragmentTable = readI64(sb, 80)
        idCount = readU16Le(sb, 26)
        idTable = readI64(sb, 48)
        xattrTable = readI64(sb, 56)
        if (inodeTable !in SUPERBLOCK until bytesUsed || directoryTable !in inodeTable until bytesUsed) fail("metadata tables lie outside the image", 64)
        val outer = limits
        blockLimits = ArchiveLimits {
            maxUncompressedBytes = blockSize.toLong(); maxCompressionRatio = Int.MAX_VALUE; maxDecoderMemory = outer.maxDecoderMemory
        }
        metadataLimits = ArchiveLimits {
            maxUncompressedBytes = METADATA_BLOCK.toLong(); maxCompressionRatio = Int.MAX_VALUE; maxDecoderMemory = outer.maxDecoderMemory
        }

        val entries = ArrayList<ArchiveEntry>()
        val items = ArrayList<Item>()
        val rootRef = readI64(sb, 32)
        val root = inode(rootRef ushr 16, (rootRef and 0xFFFF).toInt())
        if (root.type != DIRECTORY) fail("root inode is not a directory", 32)
        Walker(entries, items).directory(root, "", 0)
        return Directory(entries.issuedBy(this, options), items)
    }

    // ---- Blocks ----

    private fun decompress(data: ByteArray, maximum: Int, offset: Long): ByteArray {
        val limits = if (maximum == METADATA_BLOCK) metadataLimits else blockLimits
        val out = try {
            val method = METHODS.method("squashfs", compression.toString())
                ?: throw ArchiveUnsupportedException("SquashFS: no decoder for compression id $compression", 20)
            method.decodeToArray(MethodInput("squashfs", compression.toString(), ByteArray(0), -1, limits, ByteSource.of(data)))
        } catch (error: ArchiveUnsupportedException) {
            throw ArchiveUnsupportedException("SquashFS: block at $offset: ${error.message}", offset, cause = error)
        } catch (error: ArchiveException) {
            throw ArchiveFormatException("SquashFS: block at $offset: ${error.message}", offset, cause = error)
        }
        if (out.size > maximum) fail("block at $offset expands past $maximum bytes", offset)
        return out
    }

    private class MetadataBlock(val bytes: ByteArray, val next: Long)

    private val metadataCache = HashMap<Long, MetadataBlock>()

    /** The metadata block at absolute [position]: a 16-bit header, then up to 8 KiB of data. */
    private fun metadataBlock(position: Long): MetadataBlock = metadataCache.getOrPut(position) {
        if (position < SUPERBLOCK || position + 2 > bytesUsed) fail("metadata block at $position lies outside the image", position)
        val header = readU16Le(source.readFully(position, 2), 0)
        val length = header and 0x7FFF
        if (length == 0 || length > METADATA_BLOCK || position + 2 + length > bytesUsed) fail("metadata block at $position has length $length", position)
        val raw = source.readFully(position + 2, length)
        val bytes = if (header and 0x8000 != 0) raw else decompress(raw, METADATA_BLOCK, position)
        if (metadataCache.size >= MAX_CACHED_BLOCKS) metadataCache.clear()
        MetadataBlock(bytes, position + 2 + length)
    }

    /** Bytes read across consecutive metadata blocks, starting [offset] bytes into the block at [position]. */
    private inner class MetadataStream(private var position: Long, private var offset: Int) {
        private var block = metadataBlock(position)

        init {
            if (offset > block.bytes.size) fail("metadata offset $offset is past its block", position)
        }

        /** Where the next byte comes from: its block and the offset in it. */
        val here: Pair<Long, Int> get() = if (offset == block.bytes.size) block.next to 0 else position to offset

        fun bytes(count: Int): ByteArray {
            val out = ByteArray(count)
            var done = 0
            while (done < count) {
                if (offset == block.bytes.size) {
                    position = block.next
                    block = metadataBlock(position)
                    offset = 0
                }
                val n = minOf(count - done, block.bytes.size - offset)
                block.bytes.copyInto(out, done, offset, offset + n)
                offset += n
                done += n
            }
            return out
        }

        fun skip(count: Long) {
            var left = count
            while (left > 0) {
                if (offset == block.bytes.size) {
                    position = block.next
                    block = metadataBlock(position)
                    offset = 0
                }
                val n = minOf(left, (block.bytes.size - offset).toLong()).toInt()
                offset += n
                left -= n
            }
        }
    }

    // ---- Inodes ----

    private class Inode(
        val type: Int, val mode: Int, val modified: Long, val uidIndex: Int, val gidIndex: Int,
        val size: Long = 0, val blocksStart: Long = 0, val fragment: Long = NO_FRAGMENT, val fragmentOffset: Long = 0,
        val blockList: Long = 0, val blockListOffset: Int = 0,
        val listing: Long = 0, val listingOffset: Int = 0, val target: ByteArray? = null, val rdev: Long? = null,
        val xattr: Long = NO_XATTR,
    )

    /** The inode at [block] (relative to the inode table) and [offset] within it. */
    private fun inode(block: Long, offset: Int): Inode {
        val stream = MetadataStream(inodeTable + block, offset)
        val header = stream.bytes(16)
        val type = readU16Le(header, 0)
        val permissions = readU16Le(header, 2) and 0xFFF
        val uidIndex = readU16Le(header, 4)
        val gidIndex = readU16Le(header, 6)
        val modified = readU32Le(header, 8)
        return when (type) {
            BASIC_DIRECTORY -> {
                val b = stream.bytes(16)
                Inode(DIRECTORY, S_IFDIR or permissions, modified, uidIndex, gidIndex,
                    size = readU16Le(b, 8).toLong(), listing = readU32Le(b, 0), listingOffset = readU16Le(b, 10))
            }
            EXTENDED_DIRECTORY -> {
                val b = stream.bytes(24)
                Inode(DIRECTORY, S_IFDIR or permissions, modified, uidIndex, gidIndex,
                    size = readU32Le(b, 4), listing = readU32Le(b, 8), listingOffset = readU16Le(b, 18), xattr = readU32Le(b, 20))
            }
            BASIC_FILE, EXTENDED_FILE -> {
                val extended = type == EXTENDED_FILE
                val b = stream.bytes(if (extended) 40 else 16)
                val start = if (extended) readI64(b, 0) else readU32Le(b, 0)
                val size = if (extended) readI64(b, 8) else readU32Le(b, 12)
                val fragment = if (extended) readU32Le(b, 28) else readU32Le(b, 4)
                val fragmentOffset = if (extended) readU32Le(b, 32) else readU32Le(b, 8)
                if (size < 0 || start < 0) fail("file inode has a negative size or start", inodeTable + block)
                val (listBlock, listOffset) = stream.here
                Inode(FILE, S_IFREG or permissions, modified, uidIndex, gidIndex, size, start, fragment, fragmentOffset, listBlock, listOffset,
                    xattr = if (extended) readU32Le(b, 36) else NO_XATTR)
            }
            BASIC_SYMLINK, EXTENDED_SYMLINK -> {
                val b = stream.bytes(8)
                val length = readU32Le(b, 4)
                if (length > MAX_TARGET) fail("symbolic link target of $length bytes", inodeTable + block)
                val target = stream.bytes(length.toInt())
                Inode(SYMLINK, S_IFLNK or permissions, modified, uidIndex, gidIndex, target = target,
                    xattr = if (type == EXTENDED_SYMLINK) xattrIndex(stream) else NO_XATTR)
            }
            // A link count, then the device number, encoded as Linux's new_encode_dev does.
            BASIC_BLOCK_DEVICE, EXTENDED_BLOCK_DEVICE ->
                Inode(OTHER, S_IFBLK or permissions, modified, uidIndex, gidIndex, rdev = deviceNumber(stream),
                    xattr = if (type == EXTENDED_BLOCK_DEVICE) xattrIndex(stream) else NO_XATTR)
            BASIC_CHAR_DEVICE, EXTENDED_CHAR_DEVICE ->
                Inode(OTHER, S_IFCHR or permissions, modified, uidIndex, gidIndex, rdev = deviceNumber(stream),
                    xattr = if (type == EXTENDED_CHAR_DEVICE) xattrIndex(stream) else NO_XATTR)
            // A link count, then for the extended types the xattr index.
            BASIC_FIFO, EXTENDED_FIFO -> Inode(OTHER, S_IFIFO or permissions, modified, uidIndex, gidIndex,
                xattr = if (type == EXTENDED_FIFO) { stream.skip(4); xattrIndex(stream) } else NO_XATTR)
            BASIC_SOCKET, EXTENDED_SOCKET -> Inode(OTHER, S_IFSOCK or permissions, modified, uidIndex, gidIndex,
                xattr = if (type == EXTENDED_SOCKET) { stream.skip(4); xattrIndex(stream) } else NO_XATTR)
            else -> fail("unknown inode type $type", inodeTable + block)
        }
    }

    /**
     * The user or group id at [index] of the id table, or null when the table cannot give it.
     * The table holds at most 65,536 ids (256 KiB), read once per listing. Ids are
     * informational, so a damaged table reads as absent ids rather than failing the listing;
     * a failure of the source does fail it, and is not remembered for a retry.
     */
    private fun id(index: Int): Long? {
        val table = ids ?: try {
            val blocks = (idCount * 4 + METADATA_BLOCK - 1) / METADATA_BLOCK
            if (idTable < SUPERBLOCK || idTable > bytesUsed - 8L * blocks) LongArray(0) else {
                val pointers = source.readFully(idTable, 8 * blocks)
                val out = LongArray(idCount)
                for (b in 0 until blocks) {
                    val count = minOf(METADATA_BLOCK / 4, idCount - b * (METADATA_BLOCK / 4))
                    val values = MetadataStream(readI64(pointers, 8 * b), 0).bytes(4 * count)
                    for (i in 0 until count) out[b * (METADATA_BLOCK / 4) + i] = readU32Le(values, 4 * i)
                }
                out
            }
        } catch (error: ArchiveException) {
            if (error.isSourceFailure()) throw error
            LongArray(0)
        }.also { ids = it }
        return table.getOrNull(index)
    }

    /**
     * A device inode's number, after its link count; informational, so malformed data reads as
     * absent. A failure of the source itself still fails the listing.
     */
    private fun deviceNumber(stream: MetadataStream): Long? = try {
        readU32Le(stream.bytes(8), 4)
    } catch (error: ArchiveException) {
        if (error.isSourceFailure()) throw error
        null
    }

    /** An extended inode's xattr index, the field after the rest; informational, so malformed data reads as none. */
    private fun xattrIndex(stream: MetadataStream): Long = try {
        readU32Le(stream.bytes(4), 0)
    } catch (error: ArchiveException) {
        if (error.isSourceFailure()) throw error
        NO_XATTR
    }

    private val xattrCache = HashMap<Long, Map<String, ByteArray>>()

    /**
     * The extended attributes of xattr id [index]: its key and value pairs in the xattr table,
     * read once per id. Informational, so a damaged table reads as none; a failure of the
     * source itself still fails the listing. Values are at most 64 KiB, as Linux allows.
     */
    private fun xattrs(index: Long): Map<String, ByteArray> {
        if (index == NO_XATTR || xattrTable == NONE) return emptyMap()
        xattrCache[index]?.let { return it }
        val found = try {
            readXattrs(index)
        } catch (error: ArchiveException) {
            if (error.isSourceFailure() || error is DecompressionBombException) throw error
            emptyMap()
        }
        if (xattrCache.size >= MAX_CACHED_BLOCKS) xattrCache.clear()
        xattrCache[index] = found
        return found
    }

    private fun readXattrs(index: Long): Map<String, ByteArray> {
        if (xattrTable < SUPERBLOCK || xattrTable > bytesUsed - 16) return emptyMap()
        val header = source.readFully(xattrTable, 16)
        val values = readI64(header, 0)
        if (index >= readU32Le(header, 8)) return emptyMap()
        val pointer = xattrTable + 16 + 8 * (index / XATTR_IDS_PER_BLOCK)
        if (pointer + 8 > bytesUsed) return emptyMap()
        val block = metadataBlock(readI64(source.readFully(pointer, 8), 0)).bytes
        val at = ((index % XATTR_IDS_PER_BLOCK) * 16).toInt()
        if (at + 16 > block.size) return emptyMap()
        val ref = readI64(block, at)
        val count = readU32Le(block, at + 8)
        if (count > MAX_XATTRS) return emptyMap()
        val stream = MetadataStream(values + (ref ushr 16), (ref and 0xFFFF).toInt())
        val out = LinkedHashMap<String, ByteArray>()
        // Out-of-line values that several names share are read once; names are capped as Linux
        // caps a listing (XATTR_LIST_MAX), and the bytes one id holds count against the limit.
        val shared = HashMap<Long, ByteArray>()
        var names = 0L
        var held = 0L
        repeat(count.toInt()) {
            val key = stream.bytes(4)
            val type = readU16Le(key, 0)
            val name = stream.bytes(readU16Le(key, 2))
            val size = readU32Le(stream.bytes(4), 0)
            val value = if (type and XATTR_OUT_OF_LINE != 0) {
                // The value lives elsewhere in the table: a reference to its size and bytes.
                if (size != 8L) return emptyMap()
                val where = readI64(stream.bytes(8), 0)
                shared[where] ?: run {
                    val elsewhere = MetadataStream(values + (where ushr 16), (where and 0xFFFF).toInt())
                    val length = readU32Le(elsewhere.bytes(4), 0)
                    if (length > MAX_XATTR_VALUE) return emptyMap()
                    held += length
                    checkHeld(held)
                    elsewhere.bytes(length.toInt()).also { shared[where] = it }
                }
            } else {
                if (size > MAX_XATTR_VALUE) return emptyMap()
                held += size
                checkHeld(held)
                stream.bytes(size.toInt())
            }
            names += name.size + 1
            if (names > XATTR_LIST_MAX) return emptyMap()
            val prefix = when (type and 0xFF) {
                0 -> "user."
                1 -> "trusted."
                2 -> "security."
                else -> null
            }
            if (prefix != null) out[prefix + name.decodeToString()] = value
        }
        return out
    }

    private fun checkHeld(bytes: Long) {
        if (bytes > limits.maxDecoderMemory) {
            throw DecompressionBombException("SquashFS: one xattr id holds more than the decoder memory limit ${limits.maxDecoderMemory} B")
        }
    }

    /** A failed or closed source, as opposed to malformed data: never read as an absent value. */
    private fun ArchiveException.isSourceFailure(): Boolean = this is ArchiveIOException || this is ArchiveClosedException

    // ---- Directories ----

    private inner class Walker(private val entries: MutableList<ArchiveEntry>, private val items: MutableList<Item>) {
        private val visited = HashSet<Long>()

        /** Link targets and attributes the listing keeps, each entry its own copy, charged to maxDecoderMemory. */
        private var retained = 0L

        /** A directory listing being read: what is left of it, and of its current header. */
        private inner class Listing(val inode: Inode, val prefix: String, val prefixBytes: ByteArray, val depth: Int) {
            val stream = MetadataStream(directoryTable + inode.listing, inode.listingOffset)
            var left = inode.size - 3
            var inHeader = 0L
            var inodeBlock = 0L
        }

        // Directories are walked with a stack, not by recursion, so a deep tree fails with the
        // depth limit's error and never runs out of the thread's stack.
        private val open = ArrayList<Listing>()

        fun directory(inode: Inode, prefix: String, depth: Int) {
            enter(inode, prefix, prefix.encodeToByteArray(), depth)
            while (open.isNotEmpty()) {
                val listing = open.last()
                if (listing.inHeader == 0L) {
                    if (listing.left == 0L) {
                        open.removeAt(open.size - 1)
                        continue
                    }
                    if (listing.left < 12) fail("directory header runs past its listing")
                    val header = listing.stream.bytes(12)
                    listing.left -= 12
                    val count = readU32Le(header, 0) + 1
                    if (count > 256) fail("directory header counts $count entries")
                    listing.inodeBlock = readU32Le(header, 4)
                    listing.inHeader = count
                    continue
                }
                listing.inHeader--
                if (listing.left < 8) fail("directory entry runs past its listing")
                val e = listing.stream.bytes(8)
                val nameLength = readU16Le(e, 6) + 1
                listing.left -= 8 + nameLength
                if (listing.left < 0) fail("directory entry name runs past its listing")
                val raw = listing.stream.bytes(nameLength)
                if (raw.any { it == '/'.code.toByte() || it.toInt() == 0 }) fail("directory entry name contains '/' or NUL")
                val name = nameDecoder.decodeStoredName(raw, directoryTable + listing.inode.listing)
                val child = inode(listing.inodeBlock, readU16Le(e, 0))
                add(child, listing.prefix + name, listing.prefixBytes + raw, listing.depth)
            }
        }

        /** Start reading [inode]'s listing; its entries come before the rest of its parent's. */
        private fun enter(inode: Inode, prefix: String, prefixBytes: ByteArray, depth: Int) {
            if (depth > MAX_DEPTH) fail("directories nest more than $MAX_DEPTH deep")
            if (inode.size < 3) fail("directory listing size ${inode.size} is below 3")
            if (inode.size == 3L) return
            // Empty directories share a listing position; others never do.
            if (!visited.add((inode.listing shl 16) or inode.listingOffset.toLong())) fail("a directory is reached twice")
            open.add(Listing(inode, prefix, prefixBytes, depth))
        }

        private fun add(inode: Inode, path: String, pathBytes: ByteArray, depth: Int) {
            limits.checkEntryCount(entries.size + 1)
            val isDirectory = inode.type == DIRECTORY
            val size = when (inode.type) {
                FILE -> inode.size
                SYMLINK -> inode.target!!.size.toLong()
                else -> 0
            }
            val storedPath = if (isDirectory) pathBytes + '/'.code.toByte() else pathBytes
            entries.add(ArchiveEntry(if (isDirectory) "$path/" else path, size, isDirectory) {
                lastModifiedEpochSeconds = inode.modified
                unixMode = inode.mode
                uid = id(inode.uidIndex)
                gid = id(inode.gidIndex)
                inode.rdev?.let {
                    deviceMajor = (it ushr 8) and 0xFFF
                    deviceMinor = (it and 0xFF) or ((it ushr 12) and 0xFFF00)
                }
                compressedSize = size
                codec = if (inode.type == FILE) CODECS[compression] else CodecId.STORE
                linkTarget = inode.target?.let { nameDecoder.decodeStoredName(it, inode.blocksStart) }
                xattrs = xattrs(inode.xattr).also { kept ->
                    // A target is kept as bytes and as text; an entry copies each attribute value.
                    retained += storedPath.size + 3L * (inode.target?.size ?: 0) + kept.entries.sumOf { it.value.size + 2L * it.key.length }
                    if (retained > this@SquashfsReader.limits.maxDecoderMemory) {
                        throw DecompressionBombException("SquashFS: the listing's link targets and attributes exceed the decoder memory limit ${this@SquashfsReader.limits.maxDecoderMemory} B")
                    }
                }
            }.withNameBytes(storedPath).let { if (inode.type == FILE) it.locatedAt(inode.blocksStart) else it })
            items.add(Item(inode.blocksStart, inode.fragment, inode.fragmentOffset, inode.blockList, inode.blockListOffset, inode.target))
            if (isDirectory) enter(inode, "$path/", storedPath, depth + 1)
        }
    }

    // ---- File data ----

    private fun fileBytes(item: Item, size: Long, limits: ArchiveLimits): ByteArray {
        requireByteArraySize(size)
        // Allocated at the first output, once fileData has checked every block against the image.
        var out: ByteArray? = null
        var at = 0
        fileData(item, size, limits) { bytes, offset, length ->
            val into = out ?: ByteArray(size.toInt()).also { out = it }
            bytes.copyInto(into, at, offset, offset + length)
            at += length
        }
        return out ?: ByteArray(size.toInt())
    }

    /** Pass a file's bytes to [emit] a block at a time: its blocks, holes as zeros, then its fragment tail. */
    private fun fileData(item: Item, size: Long, limits: ArchiveLimits, emit: (ByteArray, Int, Int) -> Unit) {
        val hasFragment = item.fragment != NO_FRAGMENT
        val blocks = if (hasFragment) size / blockSize else (size + blockSize - 1) / blockSize
        if (blocks * 4 > Int.MAX_VALUE) throw ArchiveUnsupportedException("SquashFS: a file of $blocks blocks is not supported")
        val sizes = MetadataStream(item.blockList, item.blockListOffset).bytes((blocks * 4).toInt())
        // Every block must lie inside the image before any output: the lengths are only claims,
        // and a few bytes of block list can otherwise reserve 2 GiB.
        var stored = 0L
        var sparse = false
        var extent = item.blocksStart
        for (i in 0 until blocks.toInt()) {
            val length = readU32Le(sizes, 4 * i) and BLOCK_SIZE_MASK
            if (length != 0L && (extent < 0 || extent + length > bytesUsed)) fail("data block lies outside the image", extent)
            if (length == 0L) sparse = true
            extent += length
            stored += length
        }
        // Holes cost no input, so a file with holes is measured against the whole image instead:
        // a small image cannot claim gigabytes of zeros under the ratio limit.
        limits.checkRatio(if (sparse) maxOf(stored, bytesUsed) else stored, size)
        var zeros: ByteArray? = null
        var position = item.blocksStart
        for (i in 0 until blocks.toInt()) {
            val word = readU32Le(sizes, 4 * i)
            val length = (word and BLOCK_SIZE_MASK).toInt()
            val expected = minOf(blockSize.toLong(), size - i.toLong() * blockSize).toInt()
            if (length == 0) { // a sparse block of zeros
                emit(zeros ?: ByteArray(blockSize).also { zeros = it }, 0, expected)
                continue
            }
            if (position < 0 || position + length > bytesUsed) fail("data block lies outside the image", position)
            val raw = source.readFully(position, length)
            val block = if (word and BLOCK_UNCOMPRESSED != 0L) raw else decompress(raw, blockSize, position)
            if (block.size != expected) fail("data block at $position holds ${block.size} bytes, not $expected", position)
            emit(block, 0, expected)
            position += length
        }
        if (hasFragment) {
            val tail = (size - blocks * blockSize).toInt()
            val fragment = fragmentBytes(item.fragment)
            if (item.fragmentOffset < 0 || item.fragmentOffset + tail > fragment.size) fail("file tail lies outside its fragment")
            if (tail > 0) emit(fragment, item.fragmentOffset.toInt(), tail)
        }
    }

    private val fragments = BlockCache<Long>(minOf(FRAGMENT_CACHE, limits.maxDecoderMemory))

    private fun fragmentBytes(index: Long): ByteArray {
        fragments[index]?.let { return it }
        val (start, word) = fragmentEntry(index)
        val length = (word and BLOCK_SIZE_MASK).toInt()
        if (start < 0 || start + length > bytesUsed) fail("fragment $index lies outside the image", start)
        val raw = source.readFully(start, length)
        val bytes = if (word and BLOCK_UNCOMPRESSED != 0L) raw else decompress(raw, blockSize, start)
        fragments[index] = bytes
        return bytes
    }

    /**
     * Fragment [index]'s start and size words. The table is 16-byte entries in metadata blocks
     * whose positions are listed at the table start; only the one block that holds the entry is
     * read, since the superblock's u32 count can claim far more entries than the image holds.
     */
    private fun fragmentEntry(index: Long): Pair<Long, Long> {
        if (index < 0 || index >= fragmentCount) fail("fragment $index of $fragmentCount")
        val pointer = fragmentTable + 8L * (index / ENTRIES_PER_BLOCK)
        if (fragmentTable < SUPERBLOCK || pointer < fragmentTable || pointer + 8 > bytesUsed) {
            fail("fragment table lies outside the image", fragmentTable)
        }
        val block = metadataBlock(readI64(source.readFully(pointer, 8), 0)).bytes
        val at = ((index % ENTRIES_PER_BLOCK) * 16).toInt()
        if (at + 16 > block.size) fail("fragment table block holds no entry $index", pointer)
        return readI64(block, at) to readU32Le(block, at + 8)
    }

    public companion object {
        /** The six SquashFS compressors: gzip (1), LZMA (2), LZO (3), xz (4), LZ4 (5) and zstd (6). */
        private val METHODS: CodecRegistry = CodecRegistry.EMPTY
            .withMethod("squashfs", "1", DeflateMethods.SQUASHFS_ZLIB)
            .withMethod("squashfs", "2", LzmaMethods.SQUASHFS_LZMA)
            .withMethod("squashfs", "3", LzoMethods.SQUASHFS_LZO)
            .withMethod("squashfs", "4", LzmaMethods.SQUASHFS_XZ)
            .withMethod("squashfs", "5", Lz4Methods.SQUASHFS_LZ4)
            .withMethod("squashfs", "6", ZstdMethods.SQUASHFS_ZSTD)

        /** SquashFS's descriptor: the little-endian 4.0 superblock magic, `hsqs`. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.SQUASHFS, { header, _ ->
            header.hasPrefix(0x68, 0x73, 0x71, 0x73)
        }) { source, options -> SquashfsReader(source, options) }
        private const val MAGIC = 0x73717368L // "hsqs"
        private const val SUPERBLOCK = 96
        private const val METADATA_BLOCK = 8192
        private const val MIN_BLOCK = 4096
        private const val MAX_BLOCK = 1L shl 20
        private const val MAX_DEPTH = 1024
        private const val MAX_TARGET = 65536L
        private const val MAX_CACHED_BLOCKS = 4096
        private const val ENTRIES_PER_BLOCK = 512
        private const val NO_FRAGMENT = 0xFFFFFFFFL
        private const val NO_XATTR = 0xFFFFFFFFL
        private const val NONE = -1L
        private const val XATTR_IDS_PER_BLOCK = 512
        private const val XATTR_OUT_OF_LINE = 0x100
        private const val MAX_XATTRS = 65_536L
        /** Linux's XATTR_LIST_MAX: the most name bytes one inode lists. */
        private const val XATTR_LIST_MAX = 65_536L
        private const val MAX_XATTR_VALUE = 65_536L
        private const val FRAGMENT_CACHE = 4L shl 20
        private const val BLOCK_SIZE_MASK = 0x00FFFFFFL
        private const val BLOCK_UNCOMPRESSED = 0x01000000L

        private const val GZIP = 1
        private const val LZMA = 2
        private const val LZO = 3
        private const val XZ = 4
        private const val LZ4 = 5
        private const val ZSTD = 6
        private val CODECS = mapOf(
            GZIP to CodecId.ZLIB, LZMA to CodecId.LZMA, LZO to CodecId("lzo"), XZ to CodecId.XZ,
            LZ4 to CodecId("lz4-block"), ZSTD to CodecId.ZSTD,
        ).let { map -> Array(7) { map[it] ?: CodecId.STORE } }

        private const val BASIC_DIRECTORY = 1
        private const val BASIC_FILE = 2
        private const val BASIC_SYMLINK = 3
        private const val BASIC_BLOCK_DEVICE = 4
        private const val BASIC_CHAR_DEVICE = 5
        private const val BASIC_FIFO = 6
        private const val BASIC_SOCKET = 7
        private const val EXTENDED_DIRECTORY = 8
        private const val EXTENDED_FILE = 9
        private const val EXTENDED_SYMLINK = 10
        private const val EXTENDED_BLOCK_DEVICE = 11
        private const val EXTENDED_CHAR_DEVICE = 12
        private const val EXTENDED_FIFO = 13
        private const val EXTENDED_SOCKET = 14

        private const val DIRECTORY = 1
        private const val FILE = 2
        private const val SYMLINK = 3
        private const val OTHER = 4

        private const val S_IFDIR = 0x4000
        private const val S_IFREG = 0x8000
        private const val S_IFLNK = 0xA000
        private const val S_IFBLK = 0x6000
        private const val S_IFCHR = 0x2000
        private const val S_IFIFO = 0x1000
        private const val S_IFSOCK = 0xC000

        private fun readI64(bytes: ByteArray, at: Int): Long = readU32Le(bytes, at) or (readU32Le(bytes, at + 4) shl 32)
    }
}
