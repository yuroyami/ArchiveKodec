package io.github.yuroyami.archivekodec.archive.wim

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.archive.readSharing
import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.VolumeResolver
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.lzms.Lzms
import io.github.yuroyami.archivekodec.codec.lzx.Lzx
import io.github.yuroyami.archivekodec.codec.xpress.XpressHuffman
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.archive.copyRangeTo
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le

/**
 * Windows Imaging (`.wim`) reader. File data lives in resources found by their SHA-1, so
 * identical files share one resource; each image's directory tree is a metadata resource.
 * Resources are stored whole or in independently compressed chunks of XPRESS Huffman, LZX or
 * LZMS, as the header says. Solid resources (`.esd` files, `wimlib-imagex --solid`) compress
 * many files together in chunks of up to 64 MiB or more, LZMS by default; a file inside one
 * is read by expanding the chunks that hold it, and the last chunk expanded is kept for the
 * next read. Everything read is checked against its SHA-1. An LZMS or solid chunk needs about
 * twice the chunk size of memory, checked against [ArchiveLimits.maxDecoderMemory].
 *
 * A WIM with one image lists its files by path; with several, each image's files sit under
 * its 1-based index (`1/Windows/...`, `2/...`), with a directory entry per image. Times are
 * the last-write times. Each named (alternate) data stream is listed after its file or
 * directory as a file entry of its own, `name:stream`, with [ArchiveEntry.streamOf] naming
 * its owner. A symbolic link or junction is listed as a symbolic link, never a directory, of
 * size 0, with [ArchiveEntry.linkTarget] from its reparse data: '\' becomes '/', and an absolute
 * target loses its `\??\` prefix and drive letter, as `wimlib-imagex apply` gives it. Listing
 * reads that data under [limits], so a link in a solid resource needs its chunk expanded. Other
 * reparse points list their unnamed data, usually empty; their reparse data is not exposed.
 * [limits] caps the listing count and supplies the default
 * policy for each read.
 *
 * A split WIM (`wimlib-imagex split`, `Dism /Split-Image`: `name.swm`, `name2.swm`, ...) is
 * read from its first part, which holds the image metadata, with [ArchiveOpenOptions.volumes]:
 * volume `i` is part `i + 1`. Every part must carry the first part's GUID and part count, and
 * each part's resource table is read when the listing is made. Without a resolver, or with a
 * part missing, a split WIM whose files lie in other parts fails to list, naming the part.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class WimReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader, DecodeGroups {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits

    /** The other parts of a split WIM; null reads one part. */
    private val volumes: VolumeResolver? = options.volumes

    /**
     * A stored resource: where it is, how big it is stored and expanded, and how. A file inside
     * a [solid] resource has [offset] within the solid resource's expanded data and [stored]
     * equal to [size].
     */
    private class Resource(
        val offset: Long, val stored: Long, val size: Long, val flags: Int, val part: Int, val hash: ByteArray,
        val solid: Solid? = null,
    )

    /** A solid resource: its part and place in it, expanded size, chunk size and compression. */
    private class Solid(val part: Int, val offset: Long, val stored: Long, val size: Long, val chunkSize: Int, val compression: Int) {
        /** Start of each chunk's stored bytes, relative to the data after the chunk table; read once. */
        var chunkStarts: LongArray? = null
    }

    /** A listed file's data: its resource (null when empty) and its expected hash. */
    private class Item(val resource: Resource?, val hash: ByteArray?)

    private class Directory(val entries: List<ArchiveEntry>, val items: List<Item>) {
        /** A number for each solid resource that holds a listed file. */
        val solids: Map<Solid, Int> by lazy {
            HashMap<Solid, Int>().also { m -> for (item in items) item.resource?.solid?.let { m.getOrPut(it) { m.size } } }
        }
    }

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    /** The parts of a split WIM open now besides the first, by part number, oldest first. */
    private val opened = HashMap<Int, RandomAccessSource>()
    private val recent = ArrayList<Int>()
    /** The parts the resolver did not find, by number. */
    private val missing = HashSet<Int>()

    override val format: ArchiveFormat = ArchiveFormat.WIM

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "WimReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    private fun directory(): Directory = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close() {
        cachedSolid = null
        cachedBytes = null
        var failure: ArchiveException? = null
        for (part in recent) {
            try {
                opened[part]?.close()
            } catch (error: ArchiveException) {
                if (failure == null) failure = error
            }
        }
        opened.clear()
        recent.clear()
        try {
            ownedSource.close()
        } catch (error: ArchiveException) {
            if (failure == null) failure = error
        }
        failure?.let { throw it }
    }

    /**
     * Read [entries] in the order their data lies in the file, so each chunk of a solid
     * resource is expanded once rather than once per file.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks) {
        val directory = directory()
        val inOrder = directory.entries.inArchiveOrder(entries)
        // Archive order, as the contract says, unless an entry sits in a solid resource: then the
        // order its data is stored in, so each solid chunk is decoded once.
        if (inOrder.none { e -> directory.items[e.slotIn(this)].resource?.solid != null }) {
            return super.readEach(entries, limits, sinks)
        }
        val ordered = inOrder.sortedWith(
            compareBy<ArchiveEntry>({ e -> directory.items[e.slotIn(this)].resource?.part ?: 0 },
                { e -> directory.items[e.slotIn(this)].resource?.let { locationOf(it) } ?: -1L },
                { e -> directory.items[e.slotIn(this)].resource?.takeIf { it.solid != null }?.offset ?: 0L }),
        )
        readSharing(ordered, limits, sinks) { a, b ->
            directory.items[a.slotIn(this)].resource.let { it != null && it === directory.items[b.slotIn(this)].resource }
        }
    }

    /** The solid resource holding [entry]'s data, or -1 for an entry stored on its own. */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    override fun decodeGroup(entry: ArchiveEntry): Int {
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "WIM")
        return directory.items[listed.slotIn(this)].resource?.solid?.let { directory.solids[it] } ?: -1
    }

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "WIM")
        val item = directory.items[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            val resource = item.resource ?: return@withEntryContext ByteArray(0)
            resourceBytes(resource, limits)
        }
    }

    /** Stream a file's resource to [sink] a chunk at a time, so memory is a chunk, not the file. */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "WIM")
        val item = directory.items[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            val resource = item.resource ?: return@withEntryContext 0L
            resourceTo(resource, sink, limits)
        }
    }

    // ---- Header and resources ----

    private var compression = NONE
    private var chunkSize = DEFAULT_CHUNK
    private var partNumber = 1
    private var partCount = 1
    private var lzms: Lzms? = null

    /** The solid chunk expanded last, kept since neighbouring files usually share it. */
    private var cachedSolid: Solid? = null

    /** Bytes expanded to read link targets while listing, bounded by maxUnaskedBytes. */
    private var linkExpansion = 0L
    private val reparseCache = HashMap<HashKey, ByteArray>()
    private var cachedChunk = -1
    private var cachedBytes: ByteArray? = null

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("WIM: $message", offset)

    private fun parse(): Directory {
        // A listing that failed may have left parts open and counts behind.
        for (part in opened.values) part.close()
        opened.clear()
        recent.clear()
        missing.clear()
        reparseCache.clear()
        linkExpansion = 0
        val header = header(source, partName(1))
        val flags = readU32Le(header, 16).toInt()
        compression = when {
            flags and FLAG_COMPRESSION == 0 -> NONE
            flags and FLAG_XPRESS != 0 -> XPRESS
            flags and FLAG_LZX != 0 -> LZX
            flags and FLAG_LZMS != 0 -> LZMS
            else -> throw ArchiveUnsupportedException("WIM: unknown compression in header flags 0x${flags.toString(16)}", 16)
        }
        val declaredChunk = readU32Le(header, 20)
        chunkSize = if (declaredChunk == 0L) DEFAULT_CHUNK else declaredChunk.toInt()
        val maxChunk = if (compression == LZMS) Lzms.MAX_BLOCK.toLong() else MAX_CHUNK
        if (declaredChunk > maxChunk || chunkSize and (chunkSize - 1) != 0) fail("chunk size $declaredChunk is not a power of two up to $maxChunk", 20)
        // Version 0x10D00 WIMs predate solid resources, and their readers ignore the flag.
        val solidAllowed = readU32Le(header, 12) != VERSION_DEFAULT
        partNumber = readU16Le(header, 40)
        partCount = maxOf(1, readU16Le(header, 42))
        val imageCount = readU32Le(header, 44)
        if (partCount > 1 && partNumber != 1) {
            throw ArchiveUnsupportedException(
                "WIM: this is part $partNumber of $partCount of a split WIM; open the first part (name.swm), with a VolumeResolver (ArchiveOpenOptions.volumes) for the others", 40,
            )
        }

        val tables = ArrayList<Pair<Resource, ByteArray>>()
        tables += table(header, partNumber)
        if (partCount > 1) {
            if (partCount > limits.maxSegments) {
                throw DecompressionBombException("WIM: split WIM has $partCount parts, above the limit of ${limits.maxSegments}", 42, null, null)
            }
            val resolver = volumes
            for (part in 2..partCount) {
                val other = resolver?.volume(part - 1)
                if (other == null) {
                    missing += part
                    continue
                }
                keepOpen(part, other)
                try {
                    val otherHeader = header(other, partName(part))
                    for (i in 24 until 40) if (otherHeader[i] != header[i]) fail("${partName(part)} belongs to another split WIM: its GUID differs", 24)
                    if (readU16Le(otherHeader, 40) != part || readU16Le(otherHeader, 42) != partCount) {
                        fail("${partName(part)} is part ${readU16Le(otherHeader, 40)} of ${readU16Le(otherHeader, 42)}, not part $part of $partCount", 40)
                    }
                    if (readU32Le(otherHeader, 16).toInt() and COMPRESSION_FLAGS != flags and COMPRESSION_FLAGS || readU32Le(otherHeader, 20) != declaredChunk) {
                        fail("${partName(part)} has another compression or chunk size than the first part", 16)
                    }
                    tables += table(otherHeader, part)
                } catch (error: ArchiveException) {
                    if (error.message?.contains(partName(part)) == true) throw error
                    throw ArchiveFormatException("WIM: ${partName(part)}: ${error.message?.removePrefix("WIM: ")}", error.offset, cause = error)
                }
            }
        }

        val byHash = HashMap<HashKey, Resource>()
        val metadata = ArrayList<Resource>()
        for ((index, table) in tables.withIndex()) {
            // Only the first part's metadata are images; a later part's copies would repeat them.
            readTable(table.first, table.second, solidAllowed, byHash, if (index == 0) metadata else null)
        }
        if (metadata.size.toLong() != imageCount) fail("header names $imageCount images but the resource table has ${metadata.size}", 44)

        val entries = ArrayList<ArchiveEntry>()
        val items = ArrayList<Item>()
        metadata.forEachIndexed { index, resource ->
            val prefix = if (metadata.size > 1) "${index + 1}/" else ""
            if (prefix.isNotEmpty()) {
                limits.checkEntryCount(entries.size + 1)
                entries.add(ArchiveEntry(prefix, 0, true))
                items.add(Item(null, null))
            }
            Tree(resourceBytes(resource, limits), prefix, byHash, entries, items).walk()
        }
        return Directory(entries.issuedBy(this, options), items)
    }

    /** The WIM header of [from], checked for its signature and size. */
    private fun header(from: RandomAccessSource, name: String): ByteArray {
        if (from.size < HEADER_SIZE) fail("$name is shorter than the WIM header", 0)
        val header = from.readFully(0, HEADER_SIZE)
        for (i in MAGIC.indices) if (header[i] != MAGIC[i]) fail("$name lacks the MSWIM signature", 0)
        if (readU32Le(header, 8) < HEADER_SIZE) fail("header size ${readU32Le(header, 8)} is below $HEADER_SIZE", 8)
        return header
    }

    /** The resource table of part [part], whose [header] was read: its resource and its bytes. */
    private fun table(header: ByteArray, part: Int): Pair<Resource, ByteArray> {
        val table = resource(header, 48, part)
        if (table.flags and FLAG_COMPRESSED == 0 && table.stored % ENTRY_SIZE != 0L) fail("resource table size is not a multiple of $ENTRY_SIZE", 48)
        val tableBytes = resourceBytes(table, limits, verify = false)
        if (tableBytes.size % ENTRY_SIZE != 0) fail("resource table size is not a multiple of $ENTRY_SIZE", table.offset)
        return table to tableBytes
    }

    /**
     * Add the resources of one part's resource table to [byHash] (the first entry for a hash
     * wins) and its image metadata to [metadata], when given.
     */
    private fun readTable(table: Resource, tableBytes: ByteArray, solidAllowed: Boolean, byHash: HashMap<HashKey, Resource>, metadata: MutableList<Resource>?) {
        // A run of consecutive solid entries lists solid resources (expanded size 2^32 in the
        // entry, the real one in the resource's own header) and the files in them, whose
        // offsets count through the run's resources in order.
        val runSolids = ArrayList<Solid>()
        val runFiles = ArrayList<Resource>()
        var runForeignPart = 0
        fun endRun() {
            // Where each solid starts in the run, and the next solid that holds any bytes: a file
            // is placed by a binary search rather than a walk over every solid before it.
            val count = runSolids.size
            val starts = LongArray(count + 1)
            for (k in 0 until count) {
                starts[k + 1] = starts[k] + runSolids[k].size
                if (starts[k + 1] < 0) fail("solid resources in a run add up past 2^63 bytes", table.offset)
            }
            val nextFull = IntArray(count + 1).also { it[count] = count }
            for (k in count - 1 downTo 0) nextFull[k] = if (runSolids[k].size > 0) k else nextFull[k + 1]
            for (file in runFiles) {
                if (runForeignPart != 0) {
                    // Its resources are in a part that is not read: reading it is refused.
                    byHash.getOrPut(HashKey(file.hash)) { Resource(file.offset, file.size, file.size, file.flags, runForeignPart, file.hash) }
                    continue
                }
                // The first solid the file's offset does not pass; then, as a walk would, past an
                // end that the file starts on, and past solids of no bytes when it has some.
                var lo = 0
                var hi = count
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (file.offset <= starts[mid + 1]) hi = mid else lo = mid + 1
                }
                var k = lo
                var home: Solid? = null
                var offset = 0L
                while (k < count && file.offset >= 0) {
                    val solid = runSolids[k]
                    offset = file.offset - starts[k]
                    if (offset <= solid.size && file.size <= solid.size - offset) { home = solid; break }
                    if (offset < solid.size) break
                    k = if (offset == 0L) nextFull[k + 1] else k + 1
                }
                home ?: fail("a file in a solid run lies outside its resources", table.offset)
                byHash.getOrPut(HashKey(file.hash)) { Resource(offset, file.size, file.size, file.flags, home.part, file.hash, home) }
            }
            runSolids.clear()
            runFiles.clear()
            runForeignPart = 0
        }
        for (at in 0 until tableBytes.size step ENTRY_SIZE) {
            val hash = tableBytes.copyOfRange(at + 30, at + 50)
            val resource = resource(tableBytes, at, readU16Le(tableBytes, at + 24), hash)
            if (resource.flags and FLAG_FREE != 0) continue
            if (solidAllowed && resource.flags and FLAG_SOLID != 0) {
                if (resource.flags and FLAG_METADATA != 0) throw ArchiveUnsupportedException("WIM: image metadata in a solid resource", resource.offset)
                if (resource.size == SOLID_MARKER) {
                    if (readable(resource.part)) runSolids.add(solid(resource)) else if (runForeignPart == 0) runForeignPart = resource.part
                } else if (!hash.isZero() && resource.stored != 0L) {
                    // A solid entry's stored size is the file's size; its offset is within the run.
                    runFiles.add(Resource(resource.offset, resource.stored, resource.stored, resource.flags, resource.part, hash))
                }
                continue
            }
            if (runSolids.isNotEmpty() || runFiles.isNotEmpty()) endRun()
            if (resource.flags and FLAG_METADATA != 0) metadata?.add(resource) else byHash.getOrPut(HashKey(hash)) { resource }
        }
        endRun()
    }

    /** Whether part [part]'s data can be read: the part opened, or one the resolver found. */
    private fun readable(part: Int): Boolean = part == partNumber || (part in 2..partCount && volumes != null && part !in missing)

    /** A name for part [part] in messages: the resolver's, such as its file name. */
    private fun partName(part: Int): String = if (part == partNumber) "the WIM" else volumes?.name(part - 1) ?: "part $part"

    private fun keepOpen(part: Int, from: RandomAccessSource) {
        opened.put(part, from)?.close()
        recent.remove(part)
        recent += part
        while (recent.size > MAX_OPEN) {
            val oldest = recent.removeAt(0)
            opened.remove(oldest)?.close()
        }
    }

    /** The source holding part [part]'s data: the one opened, or another part through the resolver. */
    private fun partSource(part: Int, at: Long): RandomAccessSource {
        val own = source
        if (part == partNumber) return own
        opened[part]?.let {
            recent.remove(part)
            recent += part
            return it
        }
        if (part < 1 || part > partCount) fail("data is in part $part of a WIM of $partCount", at)
        val resolver = volumes ?: throw ArchiveUnsupportedException(
            "WIM: data is in part $part of $partCount of a split WIM; give a VolumeResolver (ArchiveOpenOptions.volumes) to read it", at,
        )
        if (part in missing) fail("data is in ${partName(part)}, part $part of $partCount, which was not found", at)
        val again = resolver.volume(part - 1) ?: fail("${partName(part)}, part $part of $partCount, can no longer be opened", at)
        keepOpen(part, again)
        return again
    }

    /** Why a file's hash has no resource: a part not read, or a damaged WIM. */
    private fun noResource(what: String): Nothing = when {
        partCount > 1 && volumes == null -> throw ArchiveUnsupportedException(
            "WIM: $what is in another part of a split WIM of $partCount parts; give a VolumeResolver (ArchiveOpenOptions.volumes) to read it",
        )
        missing.isNotEmpty() -> fail("$what is in a part that was not found: ${missing.sorted().joinToString { "${partName(it)} (part $it of $partCount)" }}")
        else -> fail("no resource has the SHA-1 of $what")
    }

    /** Read a solid resource's 16-byte header: expanded size, chunk size and compression. */
    private fun solid(entry: Resource): Solid {
        val from = partSource(entry.part, entry.offset)
        if (entry.offset > from.size || entry.stored < SOLID_HEADER || entry.stored > from.size - entry.offset) {
            fail("solid resource lies outside the file", entry.offset)
        }
        val header = from.readFully(entry.offset, SOLID_HEADER.toInt())
        val size = readI64(header, 0)
        val chunk = readU32Le(header, 8)
        val method = readU32Le(header, 12)
        if (size < 0) fail("solid resource has a negative size", entry.offset)
        if (chunk == 0L || chunk > Lzms.MAX_BLOCK || chunk and (chunk - 1) != 0L) fail("solid chunk size $chunk is not a power of two up to ${Lzms.MAX_BLOCK}", entry.offset + 8)
        if (method !in 0L..3L) throw ArchiveUnsupportedException("WIM: unknown solid compression $method", entry.offset + 12)
        return Solid(entry.part, entry.offset, entry.stored, size, chunk.toInt(), method.toInt())
    }

    /** Read a 24-byte resource header at [at] of [bytes]. */
    private fun resource(bytes: ByteArray, at: Int, part: Int = partNumber, hash: ByteArray = ByteArray(0)): Resource {
        var stored = 0L
        for (i in 6 downTo 0) stored = (stored shl 8) or (bytes[at + i].toLong() and 0xFF)
        val offset = readI64(bytes, at + 8)
        val size = readI64(bytes, at + 16)
        if (offset < 0 || size < 0) fail("resource header has a negative offset or size")
        return Resource(offset, stored, size, bytes[at + 7].toInt() and 0xFF, part, hash)
    }

    /** Expand a resource, checking its SHA-1 when [verify] and it has one. */
    private fun resourceBytes(resource: Resource, limits: ArchiveLimits, verify: Boolean = true): ByteArray {
        checkResource(resource, limits)
        requireByteArraySize(resource.size, resource.offset)
        // Allocated at the first output, once the chunks have been checked against the resource.
        var out: ByteArray? = null
        var at = 0
        emit(resource, limits) { bytes, offset, length ->
            val into = out ?: ByteArray(resource.size.toInt()).also { out = it }
            bytes.copyInto(into, at, offset, offset + length)
            at += length
        }
        val result = out ?: ByteArray(resource.size.toInt())
        if (verify && resource.hash.isNotEmpty() && !Sha1.of(result).contentEquals(resource.hash)) {
            fail("SHA-1 mismatch", resource.offset)
        }
        return result
    }

    /**
     * Stream a resource to [sink] a chunk at a time, or in pieces of a MiB when it is stored,
     * hashing the output on the way. Its SHA-1 is checked at the end, after the data was written.
     */
    private fun resourceTo(resource: Resource, sink: ByteSink, limits: ArchiveLimits): Long {
        checkResource(resource, limits)
        val hash = if (resource.hash.isNotEmpty()) Sha1() else null
        emit(resource, limits) { bytes, offset, length ->
            hash?.update(bytes, offset, length)
            sink.write(bytes, offset, length)
        }
        if (hash != null && !hash.digest().contentEquals(resource.hash)) fail("SHA-1 mismatch", resource.offset)
        return resource.size
    }

    private fun checkResource(resource: Resource, limits: ArchiveLimits) {
        val from = partSource(resource.part, resource.offset)
        limits.checkOutputSize(resource.size)
        val solid = resource.solid
        if (solid != null) {
            limits.checkRatio(solid.stored, solid.size)
            return
        }
        if (resource.flags and FLAG_SOLID != 0) throw ArchiveUnsupportedException("WIM: solid resource outside a solid WIM", resource.offset)
        limits.checkRatio(resource.stored, resource.size)
        if (resource.offset > from.size || resource.stored > from.size - resource.offset) fail("resource lies outside the file", resource.offset)
        if (resource.flags and FLAG_COMPRESSED == 0 && resource.stored != resource.size) {
            fail("uncompressed resource stores ${resource.stored} bytes for ${resource.size}", resource.offset)
        }
    }

    /** Pass a checked resource's expanded bytes to [emit] in order. */
    private fun emit(resource: Resource, limits: ArchiveLimits, emit: (ByteArray, Int, Int) -> Unit) {
        val solid = resource.solid
        when {
            solid != null -> solidData(solid, resource.offset, resource.size, limits, emit)
            resource.flags and FLAG_COMPRESSED == 0 -> partSource(resource.part, resource.offset).copyRangeTo(resource.offset, resource.size, ByteSink { b, o, l -> emit(b, o, l) }, null)
            else -> chunkData(resource, limits, emit)
        }
    }

    /** Fail before a chunk of [chunk] bytes with [method] needs more than the decoder memory limit. */
    private fun declareChunk(method: Int, chunk: Int, limits: ArchiveLimits, at: Long) {
        val bytes = 2L * chunk + if (method == LZMS) Lzms.MEMORY else 0L
        if (bytes > limits.maxDecoderMemory) {
            throw DecompressionBombException(
                "WIM: chunks of $chunk B need $bytes B, above the decoder memory limit ${limits.maxDecoderMemory} B", at, null, null,
            )
        }
    }

    /** Expand one chunk of [stored] bytes at [data] `[from]` into [expanded] bytes with [method]. */
    private fun expandChunk(method: Int, data: ByteArray, stored: Int, expanded: Int, chunk: Int, at: Long): ByteArray {
        if (stored == expanded) return if (stored == data.size) data else data.copyOf(stored)
        return try {
            when (method) {
                XPRESS -> XpressHuffman.decode(data, 0, stored, expanded)
                LZX -> Lzx.decodeWimChunk(data, 0, stored, expanded, 31 - chunk.countLeadingZeroBits())
                LZMS -> ByteArray(expanded).also { (lzms ?: Lzms().also { d -> lzms = d }).decode(data, 0, stored, it, 0, expanded) }
                else -> fail("compressed chunk in an uncompressed resource", at)
            }
        } catch (error: ArchiveFormatException) {
            throw ArchiveFormatException("WIM: chunk at $at: ${error.message}", at, cause = error)
        }
    }

    /** Pass a compressed resource's chunks to [emit] in order, reading and expanding one at a time. */
    private fun chunkData(resource: Resource, limits: ArchiveLimits, emit: (ByteArray, Int, Int) -> Unit) {
        if (compression == NONE) fail("compressed resource in an uncompressed WIM", resource.offset)
        declareChunk(compression, chunkSize, limits, resource.offset)
        val size = resource.size
        val countLong = (size + chunkSize - 1) / chunkSize
        if (countLong > Int.MAX_VALUE / 8) fail("resource of $size bytes has too many chunks", resource.offset)
        val count = countLong.toInt()
        val entryBytes = if (size > 0xFFFFFFFFL) 8 else 4
        val tableSize = (count - 1).coerceAtLeast(0).toLong() * entryBytes
        if (tableSize > resource.stored) fail("chunk table is larger than its resource", resource.offset)
        val from = partSource(resource.part, resource.offset)
        val table = from.readFullyChecked(resource.offset, tableSize)
        val dataStart = resource.offset + tableSize
        val dataSize = resource.stored - tableSize
        fun chunkStart(i: Int): Long = when {
            i == 0 -> 0
            i == count -> dataSize
            entryBytes == 4 -> readU32Le(table, 4 * (i - 1))
            else -> readI64(table, 8 * (i - 1))
        }
        // Every chunk must lie inside the resource before any output.
        for (i in 0 until count) {
            val start = chunkStart(i)
            val end = chunkStart(i + 1)
            if (start < 0 || end < start || end > dataSize) fail("chunk $i lies outside its resource", resource.offset)
            if (end - start > chunkSize) fail("chunk $i stores ${end - start} bytes for at most $chunkSize", dataStart + start)
        }
        for (i in 0 until count) {
            val start = chunkStart(i)
            val stored = (chunkStart(i + 1) - start).toInt()
            val expanded = minOf(chunkSize.toLong(), size - i.toLong() * chunkSize).toInt()
            if (stored > expanded) fail("chunk $i stores $stored bytes for $expanded", dataStart + start)
            val data = from.readFullyChecked(dataStart + start, stored.toLong())
            emit(expandChunk(compression, data, stored, expanded, chunkSize, dataStart + start), 0, expanded)
        }
    }

    /** Pass [size] bytes from [offset] of [solid]'s expanded data to [emit], a chunk at a time. */
    private fun solidData(solid: Solid, offset: Long, size: Long, limits: ArchiveLimits, emit: (ByteArray, Int, Int) -> Unit) {
        if (size == 0L) return
        val chunk = solid.chunkSize
        declareChunk(solid.compression, chunk, limits, solid.offset)
        val starts = chunkStarts(solid)
        val dataStart = solid.offset + SOLID_HEADER + 4L * (starts.size - 1)
        var position = offset
        val end = offset + size
        while (position < end) {
            val index = (position / chunk).toInt()
            val bytes = if (cachedSolid === solid && cachedChunk == index) cachedBytes!! else {
                cachedBytes = null // release the old chunk before expanding the next
                val stored = (starts[index + 1] - starts[index]).toInt()
                val expanded = minOf(chunk.toLong(), solid.size - index.toLong() * chunk).toInt()
                val at = dataStart + starts[index]
                if (stored > expanded) fail("solid chunk $index stores $stored bytes for $expanded", at)
                if (stored < expanded && solid.compression == NONE) fail("solid chunk $index is short in an uncompressed resource", at)
                val data = partSource(solid.part, at).readFullyChecked(at, stored.toLong())
                expandChunk(solid.compression, data, stored, expanded, chunk, at).also {
                    cachedSolid = solid
                    cachedChunk = index
                    cachedBytes = it
                }
            }
            val from = (position - index.toLong() * chunk).toInt()
            val length = minOf(bytes.size.toLong() - from, end - position).toInt()
            emit(bytes, from, length)
            position += length
        }
    }

    /** Read [solid]'s chunk table of stored sizes once, checking it against the resource. */
    private fun chunkStarts(solid: Solid): LongArray {
        solid.chunkStarts?.let { return it }
        val countLong = (solid.size + solid.chunkSize - 1) / solid.chunkSize
        val tableSize = countLong * 4
        if (tableSize > solid.stored - SOLID_HEADER || countLong >= Int.MAX_VALUE) fail("solid chunk table is larger than its resource", solid.offset)
        val count = countLong.toInt()
        val table = partSource(solid.part, solid.offset).readFullyChecked(solid.offset + SOLID_HEADER, tableSize)
        val starts = LongArray(count + 1)
        val dataSize = solid.stored - SOLID_HEADER - tableSize
        for (i in 0 until count) {
            val stored = readU32Le(table, 4 * i)
            if (stored > solid.chunkSize) fail("solid chunk $i stores $stored bytes for at most ${solid.chunkSize}", solid.offset)
            starts[i + 1] = starts[i] + stored
            if (starts[i + 1] > dataSize) fail("solid chunk $i lies outside its resource", solid.offset)
        }
        solid.chunkStarts = starts
        return starts
    }

    private fun codecOf(resource: Resource?): CodecId {
        val method = when {
            resource == null -> NONE
            resource.solid != null -> resource.solid.compression
            resource.flags and FLAG_COMPRESSED == 0 -> NONE
            else -> compression
        }
        return when (method) {
            XPRESS -> CodecId.XPRESS_HUFFMAN
            LZX -> CodecId.LZX
            LZMS -> CodecId("lzms")
            else -> CodecId.STORE
        }
    }

    /** Where a resource's data starts in the file; a solid resource's files share its offset. */
    private fun locationOf(resource: Resource): Long = resource.solid?.offset ?: resource.offset

    /** Stored bytes of a resource; a file in a solid resource gets its share of the whole. */
    private fun storedShare(resource: Resource): Long {
        val solid = resource.solid ?: return resource.stored
        if (solid.size == 0L) return 0
        var stored = solid.stored
        var whole = solid.size
        // Scale down both sides until the product fits, so large archives stay approximate.
        while (resource.size > 0 && stored > Long.MAX_VALUE / resource.size) { stored = stored ushr 1; whole = whole ushr 1 }
        return if (whole == 0L) 0 else stored * resource.size / whole
    }

    // ---- Directory trees ----

    /** One image's directory tree, from its metadata resource. */
    private inner class Tree(
        private val data: ByteArray,
        private val prefix: String,
        private val byHash: Map<HashKey, Resource>,
        private val entries: MutableList<ArchiveEntry>,
        private val items: MutableList<Item>,
    ) {
        private val visited = HashSet<Long>()

        fun walk() {
            if (data.size < 8) fail("metadata resource is too short")
            val security = readU32Le(data, 0)
            if (security < 8 || security > data.size) fail("security data length $security is outside the metadata")
            val root = (security + 7) and 7L.inv()
            val dentry = dentry(root) ?: fail("metadata has no root directory")
            if (dentry.subdirectory != 0L) children(dentry.subdirectory, prefix, 0)
        }

        private inner class Dentry(
            val next: Long, val attributes: Int, val subdirectory: Long,
            val created: ArchiveTime?, val accessed: ArchiveTime?, val modified: ArchiveTime?,
            val name: String, val dataHash: ByteArray?, val named: List<Pair<String, ByteArray?>>,
            val reparseTag: Long, val reparseHash: ByteArray?,
        )

        /** A directory run being read: where its next dentry is, its path and its depth. */
        private inner class Run(var at: Long, val path: String, val depth: Int)

        /**
         * The entries of the directory run at [start] and, depth first, of the runs under it. It keeps
         * its own stack of runs: 1024 nested directories overflow a 1 MiB thread stack by recursion.
         */
        private fun children(start: Long, path: String, depth: Int) {
            val runs = ArrayList<Run>()
            fun enter(run: Run) {
                if (run.depth > MAX_DEPTH) fail("directories nest more than $MAX_DEPTH deep")
                if (!visited.add(run.at)) fail("directory at metadata offset ${run.at} is reached twice")
                runs.add(run)
            }
            enter(Run(start, path, depth))
            while (runs.isNotEmpty()) {
                val run = runs[runs.size - 1]
                val dentry = dentry(run.at)
                if (dentry == null) {
                    runs.removeAt(runs.size - 1)
                    continue
                }
                run.at = dentry.next
                if (dentry.name.isEmpty()) fail("unnamed directory entry at metadata offset ${run.at}")
                if ('/' in dentry.name || dentry.name.any { it.code == 0 }) fail("directory entry name contains '/' or NUL")
                val isLink = dentry.reparseTag == TAG_SYMLINK || dentry.reparseTag == TAG_JUNCTION
                val isDirectory = dentry.attributes and ATTRIBUTE_DIRECTORY != 0 && !isLink
                val fullName = run.path + dentry.name + if (isDirectory) "/" else ""
                limits.checkEntryCount(entries.size + 1)
                val hash = if (isLink) null else dentry.dataHash
                val resource = hash?.let { byHash[HashKey(it)] }
                if (hash != null && resource == null && !isDirectory) noResource("'$fullName'")
                val target = if (isLink) linkTarget(dentry, fullName) else null
                val size = if (isDirectory) 0 else resource?.size ?: 0
                entries.add(ArchiveEntry(fullName, size, isDirectory) {
                    if (target != null) {
                        isSymbolicLink = true
                        linkTarget = target
                    }
                    lastModified = dentry.modified
                    lastAccessed = dentry.accessed
                    created = dentry.created
                    windowsAttributes = dentry.attributes
                    compressedSize = if (isDirectory) 0 else resource?.let { r -> storedShare(r) } ?: 0
                    codec = codecOf(resource)
                }.let { if (resource != null) it.locatedAt(locationOf(resource)) else it })
                items.add(Item(if (isDirectory) null else resource, hash))
                for ((streamName, streamHash) in dentry.named) {
                    limits.checkEntryCount(entries.size + 1)
                    val streamResource = streamHash?.let { byHash[HashKey(it)] ?: noResource("stream '$streamName' of '$fullName'") }
                    entries.add(ArchiveEntry(fullName.removeSuffix("/") + ":" + streamName, streamResource?.size ?: 0, false) {
                        lastModified = dentry.modified
                        lastAccessed = dentry.accessed
                        created = dentry.created
                        compressedSize = streamResource?.let { r -> storedShare(r) } ?: 0
                        codec = codecOf(streamResource)
                        streamOf = fullName
                    }.let { if (streamResource != null) it.locatedAt(locationOf(streamResource)) else it })
                    items.add(Item(streamResource, streamHash))
                }
                if (isDirectory && dentry.subdirectory != 0L) enter(Run(dentry.subdirectory, fullName, run.depth + 1))
            }
        }

        /**
         * The target of a symbolic link or junction, from its reparse data. wimlib stores the data
         * without the 8-byte reparse header: u16 substitute-name offset and length, u16 print-name
         * offset and length, then for a symbolic link u32 flags (bit 0: relative), then the names,
         * UTF-16LE. The target is the substitute name, else the print name, with '\' as '/'; an
         * absolute one loses its `\??\` prefix and drive letter, as wimlib's apply does.
         */
        private fun linkTarget(dentry: Dentry, fullName: String): String {
            val hash = dentry.reparseHash ?: fail("link '$fullName' has no reparse data")
            val resource = byHash[HashKey(hash)] ?: noResource("reparse data of '$fullName'")
            if (resource.size > MAX_REPARSE) fail("reparse data of '$fullName' is ${resource.size} bytes, over $MAX_REPARSE")
            // Links that share reparse data read it once. Each read of data in a solid resource
            // expands up to two whole chunks, so the listing charges that to maxUnaskedBytes.
            val bytes = reparseCache.getOrPut(HashKey(hash)) {
                linkExpansion += resource.solid?.let { 2L * it.chunkSize } ?: resource.stored
                if (linkExpansion > limits.maxUnaskedBytes) {
                    throw DecompressionBombException("WIM: link targets expand more than ${limits.maxUnaskedBytes} B while listing", resource.offset, null, null)
                }
                resourceBytes(resource, limits)
            }
            val symlink = dentry.reparseTag == TAG_SYMLINK
            val namesAt = if (symlink) 12 else 8
            if (bytes.size < namesAt) fail("reparse data of '$fullName' is too short")
            val relative = symlink && readU32Le(bytes, 8) and 1L != 0L
            fun name(offsetAt: Int): String? {
                val offset = readU16Le(bytes, offsetAt)
                val length = readU16Le(bytes, offsetAt + 2)
                if (offset and 1 != 0 || length and 1 != 0) fail("reparse data of '$fullName' has an odd name offset or length")
                if (namesAt + offset + length > bytes.size) fail("reparse data of '$fullName' names lie past its end")
                if (length == 0) return null
                return CharArray(length / 2) { readU16Le(bytes, namesAt + offset + 2 * it).toChar() }.concatToString()
            }
            val substitute = name(0)
            val print = name(4)
            var target = (substitute ?: print ?: fail("link '$fullName' has an empty target")).replace('\\', '/')
            if (!relative) {
                target = target.removePrefix("/??/")
                if (target.length >= 2 && target[1] == ':' && target[0].let { it in 'A'..'Z' || it in 'a'..'z' }) target = target.substring(2)
            }
            if (target.isEmpty()) fail("link '$fullName' has an empty target")
            if (target.any { it.code == 0 }) fail("link '$fullName' target contains NUL")
            return target
        }

        /** The directory entry at [at], or null for an end-of-directory marker. */
        private fun dentry(at: Long): Dentry? {
            if (at < 0 || at + 8 > data.size) fail("directory entry at metadata offset $at lies outside the metadata")
            val p = at.toInt()
            val length = readI64(data, p)
            if (length in 0..8) return null
            if (length < DENTRY_SIZE || length > data.size - p) fail("directory entry at metadata offset $at has length $length")
            val attributes = readU32Le(data, p + 8).toInt()
            val subdirectory = readI64(data, p + 16)
            fun time(offset: Int) = readI64(data, p + offset).takeIf { it != 0L }?.let { ArchiveTime.fromFileTime(it) }
            val defaultHash = data.copyOfRange(p + 64, p + 84)
            val streams = readU16Le(data, p + 96)
            val shortNameBytes = readU16Le(data, p + 98)
            val nameBytes = readU16Le(data, p + 100)
            if (nameBytes and 1 != 0 || shortNameBytes and 1 != 0) fail("directory entry name has an odd byte count")
            val needed = DENTRY_SIZE + (if (nameBytes > 0) nameBytes + 2 else 0) + (if (shortNameBytes > 0) shortNameBytes + 2 else 0)
            if (length < needed) fail("directory entry at metadata offset $at is too short for its names")
            val name = CharArray(nameBytes / 2) { (readU16Le(data, p + DENTRY_SIZE + 2 * it)).toChar() }.concatToString()
            var next = at + align8(length)
            // The unnamed streams, main hash first: with the reparse-point attribute the first
            // is the reparse data and the next the file's data; a zero main hash next to unnamed
            // stream entries is unused. Named streams are alternate data streams.
            val unnamed = ArrayList<ByteArray>()
            if (!defaultHash.isZero()) unnamed.add(defaultHash)
            val named = ArrayList<Pair<String, ByteArray?>>()
            repeat(streams) {
                if (next + STREAM_SIZE > data.size) fail("stream entry at metadata offset $next lies outside the metadata")
                val s = next.toInt()
                val streamLength = readI64(data, s)
                if (streamLength < STREAM_SIZE || streamLength > data.size - s) fail("stream entry at metadata offset $next has length $streamLength")
                val hash = data.copyOfRange(s + 16, s + 36)
                val streamNameBytes = readU16Le(data, s + 36)
                if (streamNameBytes == 0) {
                    unnamed.add(hash)
                } else {
                    if (streamNameBytes and 1 != 0 || STREAM_SIZE + streamNameBytes > streamLength) fail("stream entry at metadata offset $next has a bad name length")
                    val streamName = CharArray(streamNameBytes / 2) { readU16Le(data, s + STREAM_SIZE + 2 * it).toChar() }.concatToString()
                    if ('/' in streamName || streamName.any { it.code == 0 }) fail("stream name contains '/' or NUL")
                    named.add(streamName to hash.takeIf { !it.isZero() })
                }
                next += align8(streamLength)
            }
            val encrypted = attributes and ATTRIBUTE_ENCRYPTED != 0
            val skip = if (attributes and ATTRIBUTE_REPARSE_POINT != 0 && !encrypted) 1 else 0
            val dataHash = unnamed.getOrNull(skip)?.takeIf { !it.isZero() }
            val reparseTag = if (skip == 1) readU32Le(data, p + 88) else 0L
            val reparseHash = if (skip == 1) unnamed.getOrNull(0)?.takeIf { !it.isZero() } else null
            // An encrypted file's unnamed stream is its raw EFS data; its names are not streams.
            return Dentry(
                next, attributes, subdirectory, time(40), time(48), time(56), name, dataHash,
                if (encrypted) emptyList() else named, reparseTag, reparseHash,
            )
        }
    }

    public companion object {
        /** WIM's descriptor: `MSWIM` and three zero bytes. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.WIM, { header, _ ->
            header.hasPrefix(0x4D, 0x53, 0x57, 0x49, 0x4D, 0, 0, 0)
        }) { source, options -> WimReader(source, options) }
        private val MAGIC = byteArrayOf(0x4D, 0x53, 0x57, 0x49, 0x4D, 0, 0, 0) // "MSWIM\0\0\0"
        private const val HEADER_SIZE = 208
        private const val ENTRY_SIZE = 50
        private const val DENTRY_SIZE = 102
        private const val STREAM_SIZE = 38
        private const val DEFAULT_CHUNK = 32768
        private const val MAX_CHUNK = 1L shl 26
        private const val MAX_DEPTH = 1024

        private const val FLAG_COMPRESSION = 0x00000002
        private const val FLAG_XPRESS = 0x00020000
        private const val FLAG_LZX = 0x00040000
        private const val FLAG_LZMS = 0x00080000
        private const val COMPRESSION_FLAGS = FLAG_COMPRESSION or FLAG_XPRESS or FLAG_LZX or FLAG_LZMS

        /** The most parts of a split WIM kept open besides the first. */
        private const val MAX_OPEN = 8

        private const val FLAG_FREE = 0x01
        private const val FLAG_METADATA = 0x02
        private const val FLAG_COMPRESSED = 0x04
        private const val FLAG_SOLID = 0x10

        private const val ATTRIBUTE_DIRECTORY = 0x10
        private const val ATTRIBUTE_REPARSE_POINT = 0x400
        private const val ATTRIBUTE_ENCRYPTED = 0x4000
        private const val TAG_SYMLINK = 0xA000000CL
        private const val TAG_JUNCTION = 0xA0000003L
        /** The largest reparse data read for a link's target. */
        private const val MAX_REPARSE = 16384L
        private const val VERSION_DEFAULT = 0x10D00L
        private const val SOLID_MARKER = 0x100000000L
        private const val SOLID_HEADER = 16L

        private const val NONE = 0
        private const val XPRESS = 1
        private const val LZX = 2
        private const val LZMS = 3

        /** 100-nanosecond intervals between 1601-01-01 and 1970-01-01. */

        private fun readI64(bytes: ByteArray, at: Int): Long = readU32Le(bytes, at) or (readU32Le(bytes, at + 4) shl 32)

        private fun align8(value: Long): Long = (value + 7) and 7L.inv()

        private fun ByteArray.isZero(): Boolean = all { it.toInt() == 0 }
    }
}

/** A SHA-1 as a map key. */
private class HashKey(private val hash: ByteArray) {
    override fun equals(other: Any?) = other is HashKey && hash.contentEquals(other.hash)
    override fun hashCode() = hash.contentHashCode()
}
