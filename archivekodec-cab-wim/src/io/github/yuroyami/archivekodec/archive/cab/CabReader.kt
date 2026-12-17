package io.github.yuroyami.archivekodec.archive.cab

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
 * A cabinet in a multi-cabinet set lists its own files; files in a folder that continues
 * from or into another cabinet are refused on read. [limits] caps the listing count and
 * supplies the default policy for each read.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class CabReader(
    source: RandomAccessSource,
    private val nameDecoder: ArchiveNameDecoder,
    override val limits: ArchiveLimits,
) : ArchiveReader {
    public constructor(source: RandomAccessSource, limits: ArchiveLimits) : this(source, ArchiveNameDecoder.UTF8, limits)
    public constructor(source: RandomAccessSource) : this(source, ArchiveLimits.DEFAULT)

    /** One folder: its compression, its data blocks, and how far its files reach. */
    private class Folder(
        val start: Long, val method: Int, val windowBits: Int, val spans: Boolean,
        val blockOffsets: LongArray, val packedSizes: IntArray, val unpackedSizes: IntArray, val sums: LongArray,
    ) {
        val packed: Long = packedSizes.sumOf { it.toLong() }
        val unpacked: Long = unpackedSizes.sumOf { it.toLong() }
        var reach: Long = 0
    }

    /** Where a listed file's bytes are: a folder index (or -1) and an offset inside it. */
    private class Location(val folder: Int, val offset: Long)

    private class Directory(val entries: List<ArchiveEntry>, val locations: List<Location>, val folders: List<Folder>)

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source
    private var cachedFolder = -1
    private var cachedBytes: ByteArray? = null

    /** Folder decodes so far; tests use it to show that a folder is decoded once. */
    @get:JvmSynthetic
    @io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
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
        ownedSource.close()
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
            val folder = directory.folders.getOrNull(location.folder)
                ?: throw ArchiveUnsupportedException("CAB: file continues in another cabinet; cabinet sets are not supported")
            if (folder.spans) throw ArchiveUnsupportedException("CAB: folder ${location.folder} continues in another cabinet; cabinet sets are not supported")
            if (location.offset + listed.size > folder.unpacked) fail("file extends past the end of its folder's data")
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

    private fun streams(folder: Folder): Boolean = !folder.spans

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
                folderRange(folder, 0, end, splitter, limits)
            }
            i = j
        }
    }

    /** Decode [folder] up to the end of `[from, from + length)` and write that range to [sink]. */
    private fun folderRange(folder: Folder, from: Long, length: Long, sink: ByteSink, limits: ArchiveLimits): Long {
        val wanted = from + length
        limits.checkRatio(maxOf(folder.packed, 1L), wanted)
        var position = 0L
        val range = ByteSink { bytes, offset, count ->
            val start = maxOf(position, from)
            val end = minOf(position + count, wanted)
            if (start < end) sink.write(bytes, offset + (start - position).toInt(), (end - start).toInt())
            position += count
        }
        folderDecodes++
        if (folder.method == METHOD_LZX) {
            lzx(folder, wanted, range)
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
        // The output counts the whole decoded prefix against the limits, as the folder route does.
        val output = Inflate.Output(limits, folder.packed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), sink = range, reserveInputSize = false)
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

    private fun parse(): Directory {
        val size = source.size
        if (size < HEADER_SIZE) fail("file is shorter than the cabinet header", 0)
        val header = source.readFully(0, HEADER_SIZE)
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
            val sizes = source.readFully(position, 4)
            val headerReserve = readU16Le(sizes, 0)
            folderReserve = sizes[2].toInt() and 0xFF
            dataReserve = sizes[3].toInt() and 0xFF
            position += 4 + headerReserve
        }
        // The previous and next cabinet's file and disk names, each NUL-terminated.
        repeat((if (flags and PREVIOUS_CABINET != 0) 2 else 0) + (if (flags and NEXT_CABINET != 0) 2 else 0)) {
            position = afterString(position)
        }

        val folders = ArrayList<Folder>(folderCount)
        for (i in 0 until folderCount) {
            val recordSize = 8 + folderReserve
            if (position + recordSize > size) fail("folder table runs past the end of the file", position)
            val record = source.readFully(position, 8)
            val type = readU16Le(record, 6)
            val spans = (i == 0 && flags and PREVIOUS_CABINET != 0) || (i == folderCount - 1 && flags and NEXT_CABINET != 0)
            folders.add(blocks(readU32Le(record, 0), readU16Le(record, 4), type, dataReserve, spans, position))
            position += recordSize
        }

        if (filesOffset > size) fail("file table lies outside the file", 16)
        val table = source.readFully(filesOffset, minOf(size - filesOffset, fileCount * (FILE_HEADER + MAX_NAME + 1L)).toInt())
        val entries = ArrayList<ArchiveEntry>(fileCount)
        val locations = ArrayList<Location>(fileCount)
        var p = 0
        for (i in 0 until fileCount) {
            if (p + FILE_HEADER > table.size) fail("file table runs past the end of the file", filesOffset + p)
            val fileSize = readU32Le(table, p)
            val offset = readU32Le(table, p + 4)
            val folderIndex = readU16Le(table, p + 8)
            val date = readU16Le(table, p + 10)
            val time = readU16Le(table, p + 12)
            val attributes = readU16Le(table, p + 14)
            var end = p + FILE_HEADER
            while (end < table.size && table[end].toInt() != 0) end++
            if (end >= table.size) fail("file name is not terminated", filesOffset + p + FILE_HEADER)
            val raw = table.copyOfRange(p + FILE_HEADER, end)
            if (raw.isEmpty()) fail("empty file name", filesOffset + p + FILE_HEADER)
            val decoder = if (attributes and NAME_IS_UTF8 != 0) ArchiveNameDecoder.UTF8 else nameDecoder
            val name = decoder.decodeStoredName(raw, filesOffset + p + FILE_HEADER).replace('\\', '/')
            val folder = when (folderIndex) {
                CONTINUED_FROM_PREVIOUS, CONTINUED_PREVIOUS_AND_NEXT -> -1
                CONTINUED_TO_NEXT -> -1
                else -> if (folderIndex < folders.size) folderIndex else fail("file names folder $folderIndex of ${folders.size}", filesOffset + p + 8)
            }
            val owner = folders.getOrNull(folder)
            if (owner != null) owner.reach = maxOf(owner.reach, offset + fileSize)
            entries.add(ArchiveEntry(name, fileSize, false) {
                lastModifiedEpochSeconds = DosTime.toEpochSeconds(date, time)
                // Read-only, hidden, system and archive; 0x40 (run after extracting) and 0x80 (UTF-8 name) are CAB's own.
                windowsAttributes = attributes and 0x27
                compressedSize = when {
                    owner == null -> 0
                    owner.method == METHOD_NONE -> fileSize
                    owner.unpacked == 0L -> 0
                    else -> (owner.packed.toDouble() * fileSize / owner.unpacked).toLong()
                }
                codec = when (owner?.method) {
                    METHOD_NONE -> CodecId.STORE
                    METHOD_MSZIP -> CodecId.DEFLATE
                    METHOD_QUANTUM -> CodecId("quantum")
                    METHOD_LZX -> CodecId("lzx")
                    else -> CodecId.STORE
                }
            }.withNameBytes(raw).let { if (owner != null) it.locatedAt(owner.start) else it })
            locations.add(Location(folder, offset))
            p = end + 1
        }
        return Directory(entries.issuedBy(this, limits), locations, folders)
    }

    private fun afterString(start: Long): Long {
        val chunk = source.readFully(start, minOf(source.size - start, MAX_NAME + 1L).toInt())
        val end = chunk.indexOf(0)
        if (end < 0) fail("cabinet set name is not terminated", start)
        return start + end + 1
    }

    /** Walk a folder's data block headers, so sizes are known and the blocks lie inside the file. */
    private fun blocks(start: Long, count: Int, type: Int, reserve: Int, spans: Boolean, at: Long): Folder {
        val offsets = LongArray(count)
        val packed = IntArray(count)
        val unpacked = IntArray(count)
        val sums = LongArray(count)
        var position = start
        for (i in 0 until count) {
            if (position + 8 + reserve > source.size) fail("data block $i lies outside the file", position)
            val header = source.readFully(position, 8)
            sums[i] = readU32Le(header, 0)
            packed[i] = readU16Le(header, 4)
            unpacked[i] = readU16Le(header, 6)
            offsets[i] = position + 8 + reserve
            if (offsets[i] + packed[i] > source.size) fail("data block $i runs past the end of the file", position)
            if (unpacked[i] > MAX_BLOCK) fail("data block $i expands to ${unpacked[i]} bytes, above $MAX_BLOCK", position + 6)
            position = offsets[i] + packed[i]
        }
        val method = type and 0x0F
        if (method > METHOD_LZX) throw ArchiveUnsupportedException("CAB: unknown compression type $method", at + 6)
        return Folder(start, method, (type ushr 8) and 0x1F, spans, offsets, packed, unpacked, sums)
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
                lzx(folder, wanted) { bytes, offset, length ->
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
     * Decode [folder]'s LZX stream to [sink] through the frame that reaches [wanted] bytes. One
     * stream runs through the folder, its 32 KiB frames read a data block at a time.
     */
    private fun lzx(folder: Folder, wanted: Long, sink: ByteSink) {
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
            Lzx.decodeCabinet(folder.windowBits, folder.unpacked, wanted, blocks, sink)
        } catch (error: ArchiveFormatException) {
            if (error === blockError || error.message?.startsWith("LZX") != true) throw error
            throw ArchiveFormatException("CAB: ${error.message}", folder.start, cause = error)
        }
    }

    /** Data block [i] of [folder], checked against its checksum when it has one. */
    private fun block(folder: Folder, i: Int): ByteArray {
        if (i >= folder.blockOffsets.size) fail("folder data ends before its files do", folder.start)
        val data = source.readFullyChecked(folder.blockOffsets[i], folder.packedSizes[i].toLong())
        val stored = folder.sums[i]
        if (stored != 0L) {
            val sizes = (folder.packedSizes[i].toLong() or (folder.unpackedSizes[i].toLong() shl 16)).toInt()
            if ((checksum(data, 0) xor sizes.toLong()) and 0xFFFFFFFFL != stored) fail("data block $i checksum mismatch", folder.blockOffsets[i])
        }
        return data
    }

    public companion object {
        /** CAB's descriptor: `MSCF` and a zero reserved field. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.CAB, { header, _ ->
            header.hasPrefix(0x4D, 0x53, 0x43, 0x46, 0, 0, 0, 0)
        }) { source, options -> CabReader(source, options.nameDecoder ?: ArchiveNameDecoder.UTF8, options.limits) }
        private const val SIGNATURE = 0x4643534DL // "MSCF"
        private const val HEADER_SIZE = 36
        private const val FILE_HEADER = 16
        private const val MAX_NAME = 256
        private const val MAX_BLOCK = 32768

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
        private fun checksum(data: ByteArray, seed: Long): Long {
            var sum = seed.toInt()
            val words = data.size / 4
            for (w in 0 until words) sum = sum xor readU32Le(data, 4 * w).toInt()
            var tail = 0
            val rest = data.size and 3
            var at = 4 * words
            if (rest == 3) tail = tail or ((data[at++].toInt() and 0xFF) shl 16)
            if (rest >= 2) tail = tail or ((data[at++].toInt() and 0xFF) shl 8)
            if (rest >= 1) tail = tail or (data[at].toInt() and 0xFF)
            return (sum xor tail).toLong() and 0xFFFFFFFFL
        }
    }
}
