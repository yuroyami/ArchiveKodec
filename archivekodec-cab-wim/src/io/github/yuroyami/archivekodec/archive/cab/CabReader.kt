package io.github.yuroyami.archivekodec.archive.cab

import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.VolumeResolver
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.RangeSplitter
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.deflate.Mszip
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.codec.deflate.InflateException
import io.github.yuroyami.archivekodec.codec.lzx.Lzx
import io.github.yuroyami.archivekodec.codec.quantum.Quantum
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.DosTime
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.jvm.JvmSynthetic

/**
 * Microsoft cabinet (`.cab`) reader. A cabinet stores its files end to end in folders, each
 * one compressed stream, so reading the files of one folder in turn decodes it once: the
 * last decoded folder is cached until another folder is read or the reader is closed.
 *
 * Stored, MSZIP, Quantum and LZX folders are read. Data block checksums are verified when present. Names use `/` in place of the
 * stored `\` and are decoded as UTF-8 when the file's UTF-8 attribute is set, otherwise with
 * [nameDecoder] (UTF-8 by default; cabinets made on Windows use its ANSI code page). Dates
 * are zoneless DOS times read as UTC.
 *
 * A cabinet set (`makecab` with a disk size: `name1.cab`, `name2.cab`, ...) is read through
 * [ArchiveOpenOptions.volumes]: the reader follows each cabinet's previous and next cabinet
 * names with [VolumeResolver.volumeNamed], lists the files of the whole set once, as cabextract
 * does, and reads a folder that continues across cabinets, data blocks split between two
 * cabinets included. Without a resolver a cabinet lists its own files, and files in a folder
 * that continues from or into another cabinet are refused on read. [limits] caps the listing
 * count and the number of cabinets ([ArchiveLimits.maxSegments]), and supplies the default
 * policy for each read.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class CabReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader, DecodeGroups {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8

    /** The other cabinets of a set, looked up by the names the cabinets give; null reads one cabinet. */
    private val volumes: VolumeResolver? = options.volumes

    /**
     * A data block, or the piece of one in one cabinet: a block split between cabinets has a
     * piece that expands to nothing ([splits]) at the end of one cabinet and the rest at the
     * start of the next. [volume] is 0 for the cabinet the reader was opened on.
     */
    private class Piece(val volume: Int, val offset: Long, val packed: Int, val unpacked: Int, val sum: Long, val splits: Boolean)

    /**
     * One folder: its compression, its data blocks (each one or more pieces), and how far its
     * files reach. [spans] holds why the folder cannot be read whole, when it continues from or
     * into a cabinet that was not read.
     */
    private class Folder(val start: Long, type: Int, val blocks: List<List<Piece>>, val spans: String?) {
        val method: Int = type and 0x0F
        val windowBits: Int = (type ushr 8) and 0x1F
        val blockOffsets: LongArray = LongArray(blocks.size) { blocks[it][0].offset }
        val unpackedSizes: IntArray = IntArray(blocks.size) { blocks[it].last().unpacked }
        val packed: Long = blocks.sumOf { block -> block.sumOf { it.packed.toLong() } }
        val unpacked: Long = unpackedSizes.sumOf { it.toLong() }
        var reach: Long = 0
    }

    /** A folder as one cabinet records it, before the folders a set continues are joined. */
    private class Part(val start: Long, val type: Int, val pieces: List<Piece>, val fromPrevious: Boolean, val toNext: Boolean)

    /** A file record as one cabinet stores it, [folder] resolved to the cabinet's own folders (or -1). */
    private class RawFile(
        val raw: ByteArray, val name: String, val size: Long, val offset: Long, val folder: Int,
        val date: Int, val time: Int, val attributes: Int, val at: Long,
    )

    private class Cabinet(val volume: Int, val previous: String?, val next: String?, val parts: List<Part>, val files: List<RawFile>)

    /** Where a listed file's bytes are: a folder index (or -1) and an offset inside it. */
    private class Location(val folder: Int, val offset: Long)

    private class Directory(val entries: List<ArchiveEntry>, val locations: List<Location>, val folders: List<Folder>)

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    /** The names of the other cabinets read, volume `v` at `v - 1`, and those open now, oldest first. */
    private val names = ArrayList<String>()
    private val opened = HashMap<Int, RandomAccessSource>()
    private val recent = ArrayList<Int>()
    private var cachedFolder = -1
    private var cachedBytes: ByteArray? = null

    /** Folder decodes so far; tests use it to show that a folder is decoded once. */
    @get:JvmSynthetic
    @io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
    public var folderDecodes: Int = 0
        private set

    override val format: ArchiveFormat = ArchiveFormat.CAB

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "CabReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    private fun directory(): Directory = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close() {
        cachedBytes = null
        cachedFolder = -1
        var failure: ArchiveException? = null
        for (v in recent) {
            try {
                opened[v]?.close()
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

    /** The folder holding [entry]'s data, or -1 for an entry with none. */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    override fun decodeGroup(entry: ArchiveEntry): Int {
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "CAB")
        return if (listed.size == 0L) -1 else directory.locations[listed.slotIn(this)].folder
    }

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "CAB")
        val location = directory.locations[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            if (listed.size == 0L) return@withEntryContext ByteArray(0)
            val folder = directory.folders.getOrNull(location.folder) ?: spans("file continues in a cabinet with no folders")
            folder.spans?.let { spans(it) }
            if (location.offset + listed.size > folder.unpacked) fail("file extends past the end of its folder's data")
            // A folder too large to keep is decoded up to this file, and only the file is held.
            if (cachedFolder != location.folder && folder.reach > minOf(STREAM_FOLDER, limits.maxUncompressedBytes)) {
                requireByteArraySize(listed.size, listed.dataOffset)
                val out = ByteArrayBuilder(minOf(listed.size, 1L shl 20).toInt())
                folderRange(folder, location.offset, listed.size, { b, o, n -> out.append(b, o, n) }, limits)
                return@withEntryContext out.takeByteArray()
            }
            val bytes = cachedBytes.takeIf { cachedFolder == location.folder } ?: run {
                folderDecodes++
                // Drop the old folder first, and record the new one only once its decode succeeded,
                // so a failed decode leaves no folder number pointing at missing bytes.
                cachedFolder = -1
                cachedBytes = null
                decode(folder, limits).also { cachedBytes = it; cachedFolder = location.folder }
            }
            bytes.copyOfRange(location.offset.toInt(), (location.offset + listed.size).toInt())
        }
    }

    /**
     * Stream a file of a large folder to [sink]: the folder decodes from its start through its
     * window (32 KiB for MSZIP, up to 2 MiB for LZX and Quantum), and only the file's range is written, so
     * memory is a block and the window rather than the folder. Small folders and a folder
     * already cached take the whole-folder route, which keeps the folder for the files after.
     */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "CAB")
        val location = directory.locations[listed.slotIn(this)]
        val folder = directory.folders.getOrNull(location.folder)
        if (listed.size == 0L || folder == null || !streams(folder) || folder.reach <= STREAM_FOLDER || cachedFolder == location.folder) {
            return super.read(listed, sink, limits)
        }
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            if (location.offset + listed.size > folder.unpacked) fail("file extends past the end of its folder's data")
            folderRange(folder, location.offset, listed.size, sink, limits)
        }
    }

    private fun streams(folder: Folder): Boolean = folder.spans == null

    /** Refuse a file of a folder that continues in a cabinet not read, for the reason [why]. */
    private fun spans(why: String): Nothing =
        if (volumes == null) throw ArchiveUnsupportedException("CAB: $why; give a VolumeResolver (ArchiveOpenOptions.volumes) to read cabinet sets")
        else throw ArchiveFormatException("CAB: $why")

    /**
     * Read [entries] in archive order. The files of a folder above 8 MiB that streams are written
     * from one decode of the folder; other files go through [read], whose folder cache already
     * decodes a smaller folder once.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks) {
        val directory = directory()
        val ordered = directory.entries.inArchiveOrder(entries.map { directory.entries.resolveIssued(this, it, "CAB") })
        var i = 0
        while (i < ordered.size) {
            val entry = ordered[i]
            val location = directory.locations[entry.slotIn(this)]
            val folder = directory.folders.getOrNull(location.folder)
            var j = i + 1
            while (j < ordered.size && directory.locations[ordered[j].slotIn(this)].folder == location.folder) j++
            val group = ordered.subList(i, j).sortedBy { directory.locations[it.slotIn(this)].offset }
            val apart = group.zipWithNext().all { (a, b) ->
                directory.locations[a.slotIn(this)].offset + a.size <= directory.locations[b.slotIn(this)].offset
            }
            if (folder == null || !streams(folder) || folder.reach <= STREAM_FOLDER || cachedFolder == location.folder ||
                group.size < 2 || !apart
            ) {
                for (k in i until j) ordered[k].let { e -> sinks.open(e)?.let { sinks.done(e, read(e, it, limits)) } }
                i = j
                continue
            }
            val offsets = LongArray(group.size) { directory.locations[group[it].slotIn(this)].offset }
            val sizes = LongArray(group.size) { group[it].size }
            withEntryContext(group[0].name, group[0].dataOffset) {
                for (k in group.indices) {
                    limits.checkOutputSize(sizes[k])
                    if (offsets[k] + sizes[k] > folder.unpacked) fail("file extends past the end of its folder's data")
                }
                val splitter = RangeSplitter(offsets, sizes, { k -> sinks.open(group[k]) }) { k, _ -> sinks.done(group[k], sizes[k]) }
                val end = offsets.last() + sizes.last()
                folderRange(folder, 0, end, splitter, limits, sizes.sum())
            }
            i = j
        }
    }

    /**
     * Decode [folder] up to the end of `[from, from + length)` and write that range to [sink].
     * The files asked for hold [asked] bytes of it; the rest is decoded only to reach them.
     */
    private fun folderRange(folder: Folder, from: Long, length: Long, sink: ByteSink, limits: ArchiveLimits, asked: Long = length): Long {
        val wanted = from + length
        limits.checkRatio(maxOf(folder.packed, 1L), wanted)
        limits.checkSkipped(maxOf(folder.packed, 1L), wanted - asked)
        var position = 0L
        val range = ByteSink { bytes, offset, count ->
            val start = maxOf(position, from)
            val end = minOf(position + count, wanted)
            if (start < end) sink.write(bytes, offset + (start - position).toInt(), (end - start).toInt())
            position += count
        }
        folderDecodes++
        if (folder.method == METHOD_LZX) {
            lzx(folder, wanted, limits, range)
            return length
        }
        if (folder.method == METHOD_QUANTUM) {
            quantum(folder, wanted, limits, range)
            return length
        }
        var i = 0
        if (folder.method == METHOD_NONE) {
            while (position < wanted) {
                val block = block(folder, i)
                if (block.size != folder.unpackedSizes[i]) fail("stored data block $i holds ${block.size} bytes but expands to ${folder.unpackedSizes[i]}", folder.blockOffsets[i])
                range.write(block, 0, block.size)
                i++
            }
            return length
        }
        // The caller checked the files asked for, and the rest is checked above, so whole blocks may pass the limit.
        val output = Inflate.Output(limits.copy { maxUncompressedBytes = Long.MAX_VALUE }, folder.packed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), sink = range, reserveInputSize = false)
        while (output.produced < wanted) {
            val block = block(folder, i)
            if (block.size < 2 || block[0] != 'C'.code.toByte() || block[1] != 'K'.code.toByte()) {
                fail("MSZIP data block $i lacks its CK signature", folder.blockOffsets[i])
            }
            val before = output.produced
            val end = try {
                Inflate.inflateInto(block, 2, block.size, output, keepHistory = true)
            } catch (error: InflateException) {
                throw InflateException(error.error, folder.blockOffsets[i] + (error.offset ?: 0), null, error)
            }
            if (end != block.size) fail("MSZIP data block $i has ${block.size - end} bytes after its stream", folder.blockOffsets[i] + end)
            if (output.produced - before != folder.unpackedSizes[i].toLong()) {
                fail("MSZIP data block $i expands to ${output.produced - before} bytes, not ${folder.unpackedSizes[i]}", folder.blockOffsets[i])
            }
            i++
        }
        output.finish()
        return length
    }

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("CAB: $message", offset)

    // ---- Parsing ----

    /**
     * List the cabinet the reader was opened on and, with a resolver, the rest of its set: the
     * cabinets before it by their previous-cabinet names, then those after it by their next.
     */
    private fun parse(): Directory {
        val given = cabinet(source, 0)
        val chain = ArrayDeque<Cabinet>()
        chain.add(given)
        val resolver = volumes
        var missingBefore: String? = null
        var missingAfter: String? = null
        if (resolver != null) {
            val seen = HashSet<String>()
            seen += resolver.name(0).lowercase()
            while (true) {
                val name = chain.first().previous ?: break
                val cabinet = follow(resolver, name, seen)
                if (cabinet == null) { missingBefore = name; break }
                chain.addFirst(cabinet)
            }
            while (true) {
                val name = chain.last().next ?: break
                val cabinet = follow(resolver, name, seen)
                if (cabinet == null) { missingAfter = name; break }
                chain.addLast(cabinet)
            }
        }
        return join(chain, missingBefore, missingAfter)
    }

    /** Open and list the cabinet a set names [name], or null when [resolver] does not find it. */
    private fun follow(resolver: VolumeResolver, name: String, seen: HashSet<String>): Cabinet? {
        if (!seen.add(name.lowercase())) fail("cabinet set names $name twice")
        if (names.size + 1 >= limits.maxSegments) {
            throw DecompressionBombException("CAB: cabinet set has more than ${limits.maxSegments} cabinets", null, null, null)
        }
        val opened = lookUp(resolver, name) ?: return null
        names += name
        val volume = names.size
        keepOpen(volume, opened)
        return try {
            cabinet(opened, volume)
        } catch (error: ArchiveException) {
            throw ArchiveFormatException("CAB: cabinet $name of the set: ${error.message}", error.offset, cause = error)
        }
    }

    /** [name] as given, then in lower case, as cabinets made on Windows name files case-insensitively. */
    private fun lookUp(resolver: VolumeResolver, name: String): RandomAccessSource? =
        resolver.volumeNamed(name) ?: name.lowercase().takeIf { it != name }?.let { resolver.volumeNamed(it) }

    private fun keepOpen(volume: Int, opened: RandomAccessSource) {
        this.opened[volume] = opened
        recent += volume
        while (recent.size > MAX_OPEN) {
            val oldest = recent.removeAt(0)
            this.opened.remove(oldest)?.close()
        }
    }

    /** The source of cabinet [volume]: the reader's own for 0, else a set member, opened again if it was let go. */
    private fun volume(volume: Int): RandomAccessSource {
        val own = source
        if (volume == 0) return own
        opened[volume]?.let {
            recent.remove(volume)
            recent += volume
            return it
        }
        val name = names[volume - 1]
        val resolver = volumes ?: fail("cabinet $name has no resolver")
        val again = lookUp(resolver, name) ?: fail("cabinet $name of the set can no longer be opened")
        keepOpen(volume, again)
        return again
    }

    /**
     * Join the folders that [chain]'s cabinets continue, each cabinet's last folder with the next
     * cabinet's first, and list each file once: a file in a continued folder is recorded in every
     * cabinet its data reaches, and the later records repeat the first one's offset and size.
     */
    private fun join(chain: List<Cabinet>, missingBefore: String?, missingAfter: String?): Directory {
        class Joined(val start: Long, val type: Int, val first: Int, val fromPrevious: Boolean) {
            val pieces = ArrayList<Piece>()
            var toNext = false
            var last = first
            val listed = HashSet<Pair<Long, Long>>()
        }
        val joined = ArrayList<Joined>()
        val files = ArrayList<Pair<RawFile, Int>>()
        for ((k, cabinet) in chain.withIndex()) {
            val logical = IntArray(cabinet.parts.size)
            var merged = false
            for ((j, part) in cabinet.parts.withIndex()) {
                val open = joined.lastOrNull()
                if (j == 0 && k > 0 && open != null && open.last == k - 1 && (open.toNext || part.fromPrevious)) {
                    if (open.type != part.type) {
                        fail("folder continued in cabinet ${nameOf(cabinet)} has compression type ${part.type}, not ${open.type}", part.start)
                    }
                    open.pieces += part.pieces
                    open.toNext = part.toNext
                    open.last = k
                    logical[0] = joined.size - 1
                    merged = true
                } else {
                    val folder = Joined(part.start, part.type, k, part.fromPrevious)
                    folder.pieces += part.pieces
                    folder.toNext = part.toNext
                    joined += folder
                    logical[j] = joined.size - 1
                }
            }
            for (file in cabinet.files) {
                val index = if (file.folder < 0) -1 else logical[file.folder]
                if (index >= 0) {
                    val key = file.offset to file.size
                    if (merged && file.folder == 0 && key in joined[index].listed) continue
                    joined[index].listed += key
                }
                files += file to index
            }
        }
        limits.checkEntryCount(files.size)
        val folders = joined.mapIndexed { index, folder ->
            val blocks = ArrayList<List<Piece>>()
            var block = ArrayList<Piece>()
            var size = 0
            for (piece in folder.pieces) {
                block += piece
                size += piece.packed
                if (size > MAX_PACKED) fail("data block split between cabinets holds $size bytes, above $MAX_PACKED", piece.offset)
                if (!piece.splits) {
                    blocks += block
                    block = ArrayList()
                    size = 0
                }
            }
            val first = chain[folder.first]
            val last = chain[folder.last]
            val spans = when {
                folder.fromPrevious && folder.first == 0 -> when {
                    missingBefore != null -> "folder $index continues from cabinet $missingBefore, which was not found"
                    else -> "folder $index continues from the cabinet before ${nameOf(first)}"
                }
                folder.fromPrevious -> "folder $index continues from a cabinet whose last folder does not continue"
                folder.toNext || block.isNotEmpty() -> when {
                    folder.last == chain.size - 1 && missingAfter != null -> "folder $index continues in cabinet $missingAfter, which was not found"
                    else -> "folder $index continues in the cabinet after ${nameOf(last)}"
                }
                else -> null
            }
            Folder(folder.start, folder.type, blocks, spans)
        }
        val entries = ArrayList<ArchiveEntry>(files.size)
        val locations = ArrayList<Location>(files.size)
        for ((file, index) in files) {
            val owner = folders.getOrNull(index)
            if (owner != null) owner.reach = maxOf(owner.reach, file.offset + file.size)
            entries.add(ArchiveEntry(file.name, file.size, false) {
                lastModifiedEpochSeconds = DosTime.toEpochSeconds(file.date, file.time)
                // Read-only, hidden, system and archive; 0x40 (run after extracting) and 0x80 (UTF-8 name) are CAB's own.
                windowsAttributes = file.attributes and 0x27
                compressedSize = when {
                    owner == null -> 0
                    owner.method == METHOD_NONE -> file.size
                    owner.unpacked == 0L -> 0
                    else -> (owner.packed.toDouble() * file.size / owner.unpacked).toLong()
                }
                codec = when (owner?.method) {
                    METHOD_NONE -> CodecId.STORE
                    METHOD_MSZIP -> CodecId.DEFLATE
                    METHOD_QUANTUM -> CodecId("quantum")
                    METHOD_LZX -> CodecId("lzx")
                    else -> CodecId.STORE
                }
            }.withNameBytes(file.raw).let { if (owner != null) it.locatedAt(owner.start) else it })
            locations.add(Location(index, file.offset))
        }
        return Directory(entries.issuedBy(this, options), locations, folders)
    }

    private fun nameOf(cabinet: Cabinet): String = if (cabinet.volume == 0) "opened" else names[cabinet.volume - 1]

    /** Read one cabinet's header, folders and files from [from], cabinet [volume] of the set. */
    private fun cabinet(from: RandomAccessSource, volume: Int): Cabinet {
        val size = from.size
        if (size < HEADER_SIZE) fail("file is shorter than the cabinet header", 0)
        val header = from.readFully(0, HEADER_SIZE)
        if (readU32Le(header, 0) != SIGNATURE) fail("missing MSCF signature", 0)
        // The version (1.3 in every known cabinet) is not checked, as cabextract and 7-Zip do not.
        val filesOffset = readU32Le(header, 16)
        val folderCount = readU16Le(header, 26)
        val fileCount = readU16Le(header, 28)
        val flags = readU16Le(header, 30)
        limits.checkEntryCount(fileCount)

        var position = HEADER_SIZE.toLong()
        var folderReserve = 0
        var dataReserve = 0
        if (flags and RESERVE_PRESENT != 0) {
            if (position + 4 > size) fail("reserve sizes run past the end of the file", position)
            val sizes = from.readFully(position, 4)
            val headerReserve = readU16Le(sizes, 0)
            folderReserve = sizes[2].toInt() and 0xFF
            dataReserve = sizes[3].toInt() and 0xFF
            position += 4 + headerReserve
        }
        // The previous and next cabinet's file and disk names, each NUL-terminated.
        var previous: String? = null
        var next: String? = null
        if (flags and PREVIOUS_CABINET != 0) {
            previous = setName(from, position)
            position = afterString(from, afterString(from, position))
        }
        if (flags and NEXT_CABINET != 0) {
            next = setName(from, position)
            position = afterString(from, afterString(from, position))
        }

        if (filesOffset > size) fail("file table lies outside the file", 16)
        val table = from.readFully(filesOffset, minOf(size - filesOffset, fileCount * (FILE_HEADER + MAX_NAME + 1L)).toInt())
        val files = ArrayList<RawFile>(fileCount)
        var fromPrevious = false
        var toNext = false
        var p = 0
        for (i in 0 until fileCount) {
            if (p + FILE_HEADER > table.size) fail("file table runs past the end of the file", filesOffset + p)
            var end = p + FILE_HEADER
            while (end < table.size && table[end].toInt() != 0) end++
            if (end >= table.size) fail("file name is not terminated", filesOffset + p + FILE_HEADER)
            val raw = table.copyOfRange(p + FILE_HEADER, end)
            if (raw.isEmpty()) fail("empty file name", filesOffset + p + FILE_HEADER)
            val attributes = readU16Le(table, p + 14)
            val decoder = if (attributes and NAME_IS_UTF8 != 0) ArchiveNameDecoder.UTF8 else nameDecoder
            val name = decoder.decodeStoredName(raw, filesOffset + p + FILE_HEADER).replace('\\', '/')
            val folderIndex = readU16Le(table, p + 8)
            // A file continued from the previous cabinet is in the first folder, one continued
            // into the next in the last; one continued both ways is in the only folder.
            if (folderIndex == CONTINUED_FROM_PREVIOUS || folderIndex == CONTINUED_PREVIOUS_AND_NEXT) fromPrevious = true
            if (folderIndex == CONTINUED_TO_NEXT || folderIndex == CONTINUED_PREVIOUS_AND_NEXT) toNext = true
            val folder = when (folderIndex) {
                CONTINUED_FROM_PREVIOUS, CONTINUED_PREVIOUS_AND_NEXT -> if (folderCount > 0) 0 else -1
                CONTINUED_TO_NEXT -> folderCount - 1
                else -> if (folderIndex < folderCount) folderIndex else fail("file names folder $folderIndex of $folderCount", filesOffset + p + 8)
            }
            files += RawFile(
                raw, name, readU32Le(table, p), readU32Le(table, p + 4), folder,
                readU16Le(table, p + 10), readU16Le(table, p + 12), attributes, filesOffset + p,
            )
            p = end + 1
        }

        val parts = ArrayList<Part>(folderCount)
        // Each data block header takes its own bytes of the file: folders that share one run of
        // blocks would otherwise multiply into folders x blocks pieces.
        var blocks = 0L
        for (i in 0 until folderCount) {
            val recordSize = 8 + folderReserve
            if (position + recordSize > size) fail("folder table runs past the end of the file", position)
            val record = from.readFully(position, 8)
            val type = readU16Le(record, 6)
            val method = type and 0x0F
            if (method > METHOD_LZX) throw ArchiveUnsupportedException("CAB: unknown compression type $method", position + 6)
            val last = i == folderCount - 1
            blocks += readU16Le(record, 4)
            if (blocks * (8 + dataReserve) > size) fail("the folders declare $blocks data blocks, more than the file holds", position + 4)
            val pieces = pieces(from, volume, readU32Le(record, 0), readU16Le(record, 4), dataReserve, last && next != null)
            val splits = pieces.lastOrNull()?.splits == true
            parts += Part(
                readU32Le(record, 0), type, pieces,
                fromPrevious = i == 0 && previous != null && fromPrevious,
                toNext = last && next != null && (toNext || splits),
            )
            position += recordSize
        }
        return Cabinet(volume, previous, next, parts, files)
    }

    private fun setName(from: RandomAccessSource, start: Long): String {
        val end = afterString(from, start)
        val raw = from.readFully(start, (end - start - 1).toInt())
        // Only a lookup uses the name, so one the decoder refuses is read as CP437 rather than failing the listing.
        return try {
            nameDecoder.decodeStoredName(raw, start)
        } catch (_: ArchiveException) {
            ArchiveNameDecoder.CP437.decode(raw)
        }
    }

    private fun afterString(from: RandomAccessSource, start: Long): Long {
        if (start >= from.size) fail("cabinet set name is not terminated", start)
        val chunk = from.readFully(start, minOf(from.size - start, MAX_NAME + 1L).toInt())
        val end = chunk.indexOf(0)
        if (end < 0) fail("cabinet set name is not terminated", start)
        return start + end + 1
    }

    /**
     * Walk a folder's data block headers, so sizes are known and the blocks lie inside the file.
     * In the last folder of a cabinet with a next one, a last block that expands to nothing is
     * the first piece of a block split with the next cabinet.
     */
    private fun pieces(from: RandomAccessSource, volume: Int, start: Long, count: Int, reserve: Int, continues: Boolean): List<Piece> {
        val pieces = ArrayList<Piece>(count)
        var position = start
        for (i in 0 until count) {
            if (position + 8 + reserve > from.size) fail("data block $i lies outside the file", position)
            val header = from.readFully(position, 8)
            val packed = readU16Le(header, 4)
            val unpacked = readU16Le(header, 6)
            val offset = position + 8 + reserve
            if (offset + packed > from.size) fail("data block $i runs past the end of the file", position)
            if (unpacked > MAX_BLOCK) fail("data block $i expands to $unpacked bytes, above $MAX_BLOCK", position + 6)
            pieces += Piece(volume, offset, packed, unpacked, readU32Le(header, 0), continues && i == count - 1 && unpacked == 0)
            position = offset + packed
        }
        return pieces
    }

    // ---- Decoding ----

    private fun decode(folder: Folder, limits: ArchiveLimits): ByteArray {
        val wanted = folder.reach
        limits.checkOutputSize(wanted)
        // Header sizes are only claims: check them against the data blocks before any output
        // is allocated, so a small cabinet cannot reserve a large folder it does not hold.
        if (wanted > folder.unpacked) fail("folder data ends before its files do", folder.start)
        if (wanted > Int.MAX_VALUE) throw ArchiveSizeException("CAB: a folder of $wanted bytes cannot fit in one ByteArray")
        // Empty blocks give no compressed bytes to measure against; count them as one byte.
        limits.checkRatio(maxOf(folder.packed, 1L), wanted)
        return when (folder.method) {
            METHOD_NONE -> {
                if (folder.packed < wanted) fail("stored folder holds ${folder.packed} bytes, less than its files need", folder.start)
                val out = ByteArray(wanted.toInt())
                var at = 0
                var i = 0
                while (at < out.size) {
                    val block = block(folder, i)
                    if (block.size != folder.unpackedSizes[i]) fail("stored data block $i holds ${block.size} bytes but expands to ${folder.unpackedSizes[i]}", folder.blockOffsets[i])
                    val n = minOf(block.size, out.size - at)
                    block.copyInto(out, at, 0, n)
                    at += n
                    i++
                }
                out
            }
            METHOD_MSZIP -> {
                val output = Mszip(limits, folder.packed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), wanted)
                var i = 0
                while (output.size < wanted) {
                    val block = block(folder, i)
                    if (block.size < 2 || block[0] != 'C'.code.toByte() || block[1] != 'K'.code.toByte()) {
                        fail("MSZIP data block $i lacks its CK signature", folder.blockOffsets[i])
                    }
                    val before = output.size
                    val end = try {
                        output.block(block, 2)
                    } catch (error: InflateException) {
                        throw InflateException(error.error, folder.blockOffsets[i] + (error.offset ?: 0), null, error)
                    }
                    if (end != block.size) fail("MSZIP data block $i has ${block.size - end} bytes after its stream", folder.blockOffsets[i] + end)
                    if (output.size - before != folder.unpackedSizes[i]) {
                        fail("MSZIP data block $i expands to ${output.size - before} bytes, not ${folder.unpackedSizes[i]}", folder.blockOffsets[i])
                    }
                    i++
                }
                output.take()
            }
            METHOD_LZX -> {
                val out = ByteArray(wanted.toInt())
                var at = 0
                lzx(folder, wanted, limits) { bytes, offset, length ->
                    val n = minOf(length, out.size - at)
                    bytes.copyInto(out, at, offset, offset + n)
                    at += n
                }
                out
            }
            else -> {
                declareQuantum(folder, limits)
                val out = ByteArray(wanted.toInt())
                var at = 0
                quantum(folder, wanted, limits) { bytes, offset, length ->
                    val n = minOf(length, out.size - at)
                    bytes.copyInto(out, at, offset, offset + n)
                    at += n
                }
                out
            }
        }
    }

    /**
     * Decode [folder]'s Quantum stream to [sink] through the data block that reaches [wanted]
     * bytes, after declaring its window to [ArchiveLimits.maxDecoderMemory]. Memory is the
     * window and a frame, not the folder.
     */
    private fun quantum(folder: Folder, wanted: Long, limits: ArchiveLimits, sink: ByteSink) {
        declareQuantum(folder, limits)
        var i = 0
        try {
            Quantum.decodeCabinet(folder.windowBits, folder.unpackedSizes, wanted, { block(folder, i++) }, sink)
        } catch (error: ArchiveFormatException) {
            if (error.message?.startsWith("Quantum") != true) throw error
            throw ArchiveFormatException("CAB: ${error.message}", folder.blockOffsets.getOrNull(i - 1) ?: folder.start, cause = error)
        }
    }

    /** Check [folder]'s Quantum window, and declare its decoder memory, before anything is allocated. */
    private fun declareQuantum(folder: Folder, limits: ArchiveLimits) {
        if (folder.windowBits !in 10..21) fail("Quantum window of 2^${folder.windowBits} bytes is not 2^10 to 2^21", folder.start)
        val memory = Quantum.memory(folder.windowBits)
        if (memory > limits.maxDecoderMemory) {
            throw DecompressionBombException(
                "CAB: a Quantum window of 2^${folder.windowBits} bytes needs $memory B, above the decoder memory limit ${limits.maxDecoderMemory} B",
                folder.start, null, null,
            )
        }
    }

    /**
     * Decode [folder]'s LZX stream to [sink] through the frame that reaches [wanted] bytes, after
     * declaring its window to [ArchiveLimits.maxDecoderMemory]. One stream runs through the
     * folder, its 32 KiB frames read a data block at a time.
     */
    private fun lzx(folder: Folder, wanted: Long, limits: ArchiveLimits, sink: ByteSink) {
        var i = 0
        var blockError: ArchiveException? = null
        val blocks = {
            if (i >= folder.blockOffsets.size) null
            else try {
                block(folder, i++)
            } catch (error: ArchiveException) {
                blockError = error
                throw error
            }
        }
        try {
            Lzx.positionSlots(folder.windowBits)
            // The window, a frame and a frame's E8 copy, at most; a short folder holds less.
            limits.checkDecoderMemory(Lzx.streamMemory(folder.windowBits) + 32768, "CAB: an LZX window of 2^${folder.windowBits} bytes")
            Lzx.decodeCabinet(folder.windowBits, folder.unpacked, wanted, blocks, sink)
        } catch (error: ArchiveFormatException) {
            if (error === blockError || error.message?.startsWith("LZX") != true) throw error
            throw ArchiveFormatException("CAB: ${error.message}", folder.start, cause = error)
        }
    }

    /**
     * Data block [i] of [folder], each piece checked against its checksum when it has one; the
     * pieces of a block split between cabinets are joined.
     */
    private fun block(folder: Folder, i: Int): ByteArray {
        if (i >= folder.blocks.size) fail("folder data ends before its files do", folder.start)
        val pieces = folder.blocks[i]
        val data = if (pieces.size == 1) piece(pieces[0], i) else {
            val parts = pieces.map { piece(it, i) }
            val joined = ByteArray(parts.sumOf { it.size })
            var at = 0
            for (part in parts) { part.copyInto(joined, at); at += part.size }
            joined
        }
        return data
    }

    private fun piece(piece: Piece, i: Int): ByteArray {
        val data = volume(piece.volume).readFullyChecked(piece.offset, piece.packed.toLong())
        if (piece.sum != 0L) {
            val sizes = (piece.packed.toLong() or (piece.unpacked.toLong() shl 16)).toInt()
            if ((checksum(data, 0) xor sizes.toLong()) and 0xFFFFFFFFL != piece.sum) fail("data block $i checksum mismatch", piece.offset)
        }
        return data
    }

    public companion object {
        /** CAB's descriptor: `MSCF` and a zero reserved field. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.CAB, { header, _ ->
            header.hasPrefix(0x4D, 0x53, 0x43, 0x46, 0, 0, 0, 0)
        }) { source, options -> CabReader(source, options) }
        private const val SIGNATURE = 0x4643534DL // "MSCF"
        private const val HEADER_SIZE = 36
        private const val FILE_HEADER = 16
        private const val MAX_NAME = 256
        private const val MAX_BLOCK = 32768

        /** The most bytes a data block holds, joined across cabinets or not: its size field's range. */
        private const val MAX_PACKED = 65535

        /** The most cabinets of a set kept open besides the reader's own. */
        private const val MAX_OPEN = 8

        /** The folder size above which a read to a sink streams rather than decodes the folder whole. */
        private const val STREAM_FOLDER = 8L shl 20

        private const val PREVIOUS_CABINET = 0x0001
        private const val NEXT_CABINET = 0x0002
        private const val RESERVE_PRESENT = 0x0004
        private const val NAME_IS_UTF8 = 0x80

        private const val CONTINUED_FROM_PREVIOUS = 0xFFFD
        private const val CONTINUED_TO_NEXT = 0xFFFE
        private const val CONTINUED_PREVIOUS_AND_NEXT = 0xFFFF

        private const val METHOD_NONE = 0
        private const val METHOD_MSZIP = 1
        private const val METHOD_QUANTUM = 2
        private const val METHOD_LZX = 3

        /**
         * The cabinet checksum: little-endian words XORed together, with a final partial word
         * taken most significant byte first, as Microsoft's code does.
         */
        private fun checksum(data: ByteArray, seed: Long): Long = checksum(data, 0, data.size, seed)

        /** The checksum of `data[from, from + length)`, which [CabWriter] gives its data blocks. */
        internal fun checksum(data: ByteArray, from: Int, length: Int, seed: Long): Long {
            var sum = seed.toInt()
            val words = length / 4
            for (w in 0 until words) sum = sum xor readU32Le(data, from + 4 * w).toInt()
            var tail = 0
            val rest = length and 3
            var at = from + 4 * words
            if (rest == 3) tail = tail or ((data[at++].toInt() and 0xFF) shl 16)
            if (rest >= 2) tail = tail or ((data[at++].toInt() and 0xFF) shl 8)
            if (rest >= 1) tail = tail or (data[at].toInt() and 0xFF)
            return (sum xor tail).toLong() and 0xFFFFFFFFL
        }
    }
}
