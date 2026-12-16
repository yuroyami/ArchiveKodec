package io.github.yuroyami.archivekodec.archive.cpio

import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.archive.u8
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.readEntryChecked
import io.github.yuroyami.archivekodec.archive.copyRangeTo
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.jvm.JvmSynthetic
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.MemberDecoder
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * cpio reader for the two portable ASCII dialects, `newc`/`crc` (magic 070701/070702,
 * hex fields, 4-byte padding) and `odc` (magic 070707, octal fields, no padding), and for
 * old binary cpio (`cpio -H bin`: 16-bit words in either byte order, 2-byte padding).
 * Hard links resolve to their group's last nonempty payload. Listing reads only
 * metadata; reading verifies each crc record's unsigned byte sum, including
 * overwritten payloads. The archive ends at `TRAILER!!!`. An initramfs reader refuses
 * odc and old binary cpio with [ArchiveUnsupportedException], as the kernel does.
 * Empty input, unknown magic and incomplete magic before a trailer throw
 * [ArchiveFormatException], rather than returning an empty or partial listing.
 * [limits] caps the listing count and supplies the default policy for each read.
 *
 * Owns the supplied source; close this reader to release it, including after a
 * failed operation. This reader is not thread-safe. Keep it on one thread or
 * externally serialize all access, including [close]. The list from [entries]
 * must be treated as read-only; it may share the reader's cached metadata.
 */
public class CpioReader private constructor(
    source: RandomAccessSource,
    private val nameDecoder: ArchiveNameDecoder,
    override val limits: ArchiveLimits,
    private val initramfs: Boolean,
    /** For an initramfs, the decoders of its compressed segments; null refuses them. */
    private val decoders: CodecRegistry? = null,
) : ArchiveReader {
    public constructor(source: RandomAccessSource, nameDecoder: ArchiveNameDecoder, limits: ArchiveLimits) :
        this(source, nameDecoder, limits, false)
    public constructor(source: RandomAccessSource, nameDecoder: ArchiveNameDecoder) : this(source, nameDecoder, ArchiveLimits.DEFAULT)
    public constructor(source: RandomAccessSource) : this(source, ArchiveNameDecoder.UTF8)
    public constructor(source: RandomAccessSource, limits: ArchiveLimits) : this(source, ArchiveNameDecoder.UTF8, limits)

    private data class LinkKey(val odc: Boolean, val major: Long, val minor: Long, val inode: Long)
    private data class Record(
        val entry: ArchiveEntry, val storedSize: Long, val type: Long, val modeOffset: Long,
        val checksum: Long?, val checksumOffset: Long,
    )
    private class Group(val first: Record) {
        val records = arrayListOf(first)
        var payload = first
    }
    private class ReadOnlyList<T>(private val values: List<T>) : AbstractList<T>() {
        override val size: Int get() = values.size
        override fun get(index: Int): T = values[index]
    }
    private data class Directory(
        val entries: List<ArchiveEntry>, val groups: List<Group>, val segments: List<InitramfsSegment>,
        /** For an entry of a compressed initramfs segment, where to decode it from; null for a stored one. */
        val compressed: List<Compressed?>,
    )
    private data class ParsedRecord(val endOffset: Long, val trailer: Boolean)
    private data class SegmentBounds(
        val start: Long, val end: Long, val first: Int, val last: Int, val trailer: Boolean, val codec: CodecId? = null,
    )

    /** A compressed initramfs segment: one stream of [codec] from [start] to [end]. */
    private class CompressedSegment(val start: Long, val end: Long, val codec: CodecId, val decoder: MemberDecoder)

    /** An entry of [segment]: it reads the data of the entry at [payload] there, unless [refusal] refuses it. */
    private class Compressed(val segment: CompressedSegment, val payload: Int, val refusal: ArchiveException?)

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "CpioReader(source=$ownedSource)"

    override val format: ArchiveFormat = ArchiveFormat.CPIO

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    @JvmSynthetic
    internal fun segments(): List<InitramfsSegment> = directory().segments

    private fun directory(): Directory = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "cpio")
        directory.compressed[listed.slotIn(this)]?.let { compressed ->
            return withEntryContext(listed.name, listed.dataOffset) {
                requireByteArraySize(listed.size, listed.dataOffset)
                val out = ByteArrayBuilder(minOf(listed.size, 1L shl 16).toInt().coerceAtLeast(16))
                readCompressed(listed, compressed, { b, o, n -> out.append(b, o, n) }, limits)
                out.takeByteArray()
            }
        }
        return readListed(listed, directory.groups[listed.slotIn(this)], limits)
    }

    /**
     * Decode the entry's segment again, from its start up to the entry whose data it reads, and
     * pass that data to [sink]: memory stays near the decoder's window and one header.
     */
    private fun readCompressed(listed: ArchiveEntry, compressed: Compressed, sink: ByteSink, limits: ArchiveLimits): Long {
        compressed.refusal?.let { throw it }
        limits.checkOutputSize(listed.size)
        if (listed.isDirectory || listed.size == 0L) return 0L
        var written = 0L
        val out = ByteSink { bytes, offset, length ->
            limits.checkOutputSize(written + length)
            sink.write(bytes, offset, length)
            written += length
        }
        val segment = compressed.segment
        val pass = CpioForwardRead(compressed.payload, out, this.limits, nameDecoder, sequence = true)
        try {
            segment.decoder.decodeMember(range(segment.start, segment.end), pass.sink, this.limits)
            pass.sink.finish()
        } catch (error: ArchiveException) {
            if (!pass.stopped(error)) throw error
        }
        return written
    }

    /** The source's bytes from [start] to [end], read forward. */
    private fun range(start: Long, end: Long): ByteSource {
        var position = start
        return ByteSource { into, offset, length ->
            if (position >= end) return@ByteSource -1
            val n = source.read(position, into, offset, minOf(length.toLong(), end - position).toInt())
            if (n <= 0) throw ArchiveFormatException("initramfs: source returned $n bytes", position)
            position += n
            n
        }
    }

    /**
     * Stream the member to [sink] in pieces of at most a MiB. A crc record's byte sum is
     * checked over the stored bytes first, so a mismatch fails before anything is written.
     */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "cpio")
        directory.compressed[listed.slotIn(this)]?.let { compressed ->
            return withEntryContext(listed.name, listed.dataOffset) { readCompressed(listed, compressed, sink, limits) }
        }
        val group = directory.groups[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            val source = ownedSource.source
            limits.checkOutputSize(listed.size)
            limits.checkRatio(listed.size, listed.size)
            var buffer: ByteArray? = null
            for (record in group.records) {
                if (record.checksum == null) continue
                val sum = if (record.storedSize == 0L) 0L
                    else storedSum(source, record, buffer ?: ByteArray(8192).also { buffer = it })
                checkSum(record.entry.name, record.checksumOffset, record.checksum, sum)
            }
            if (listed.isDirectory || listed.size == 0L) 0L
            else source.copyRangeTo(group.payload.entry.dataOffset, group.payload.storedSize, sink, null)
        }
    }

    private fun readListed(entry: ArchiveEntry, group: Group, limits: ArchiveLimits): ByteArray = withEntryContext(entry.name, entry.dataOffset) {
        val source = ownedSource.source
        limits.checkOutputSize(entry.size)
        limits.checkRatio(entry.size, entry.size)
        requireByteArraySize(entry.size, entry.dataOffset)
        val payload = group.payload
        val bytes = if (entry.isDirectory || entry.size == 0L) ByteArray(0)
            else source.readEntryChecked(payload.entry.dataOffset, payload.storedSize)
        var buffer: ByteArray? = null
        for (record in group.records) {
            if (record.checksum == null) continue
            val sum = if (record === payload && record.storedSize == bytes.size.toLong()) {
                byteSum(bytes, bytes.size)
            } else if (record.storedSize == 0L) {
                0L
            } else {
                val scratch = buffer ?: ByteArray(8192).also { buffer = it }
                storedSum(source, record, scratch)
            }
            checkSum(record.entry.name, record.checksumOffset, record.checksum, sum)
        }
        bytes
    }

    private fun parse(): Directory {
        val records = ArrayList<Pair<Record, Group>>()
        val links = HashMap<LinkKey, Group>()
        val bounds = ArrayList<SegmentBounds>()
        val compressed = HashMap<Int, Compressed>()
        val paddingBuffer = if (initramfs) ByteArray(110) else null
        var pos = 0L
        var segmentStart: Long? = null
        var segmentFirst = 0
        var recordEnd = 0L
        val total = source.size
        if (total < 0) throw ArchiveFormatException("cpio: negative source size $total", 0)
        if (!initramfs && total == 0L) throw ArchiveFormatException("cpio: missing header", 0)
        while (pos < total) {
            if (initramfs) {
                pos = skipZeros(pos, total, paddingBuffer!!)
                if (pos == total) break
            }
            val prefix = source.readFully(pos, minOf(6L, total - pos).toInt())
            val compression = if (initramfs) compression(prefix) else null
            if (compression != null) {
                // A plain segment without a trailer ends where the compressed one starts.
                if (segmentStart != null) {
                    bounds.add(SegmentBounds(segmentStart, recordEnd, segmentFirst, records.size, false))
                    segmentStart = null
                    links.clear()
                }
                if (bounds.size >= limits.maxSegments) {
                    throw DecompressionBombException("initramfs: segment count exceeds limit ${limits.maxSegments}", pos, null, null)
                }
                val decoder = memberDecoder(pos, compression)
                val listing = CpioForwardListing(limits, nameDecoder, sequence = true)
                val end = pos + withEntryContext("${compression.second} segment", pos) {
                    decoder.decodeMember(range(pos, total), listing.sink, limits)
                }
                val result = withEntryContext("${compression.second} segment", pos) { listing.finish() }
                val first = records.size
                limits.checkEntryCount(first + result.entries.size)
                val stored = CompressedSegment(pos, end, compression.first, decoder)
                for ((index, entry) in result.entries.withIndex()) {
                    // Entries of a compressed segment are located at the segment's start.
                    val record = Record(entry.locatedAt(pos), entry.size, (entry.unixMode ?: 0).toLong() and 0xF000L, pos, null, pos)
                    records.add(record to Group(record))
                    compressed[first + index] = Compressed(stored, result.payloads[index], result.refusals[index])
                }
                bounds.add(SegmentBounds(pos, end, first, records.size, listing.endedWithTrailer, compression.first))
                pos = end
                recordEnd = pos
                continue
            }
            if (isBinaryCpioMagic(prefix)) {
                if (initramfs) throw ArchiveUnsupportedException("initramfs: old binary cpio is not supported; expected newc/crc", pos)
                val parsed = parseBinary(pos, littleEndian = prefix[0] == 0xc7.toByte(), records, links)
                pos = parsed.endOffset
                recordEnd = pos
                if (parsed.trailer) break
                continue
            }
            if (prefix.size < 6) throw ArchiveFormatException("cpio: truncated header magic", pos)
            val magic = prefix.decodeToString()
            if (initramfs) {
                if (magic == "070707") throw ArchiveUnsupportedException("initramfs: odc cpio is not supported; expected newc/crc", pos)
                if ((magic == "070701" || magic == "070702") && pos and 3L != 0L) {
                    throw ArchiveFormatException("initramfs: cpio header is not four-byte aligned", pos)
                }
                if (segmentStart == null) {
                    if (bounds.size >= limits.maxSegments) {
                        throw DecompressionBombException("initramfs: segment count exceeds limit ${limits.maxSegments}", pos, null, null)
                    }
                    segmentStart = pos
                    segmentFirst = records.size
                }
            }
            val parsed = when (magic) {
                "070701", "070702" -> parseNewc(pos, magic == "070702", records, links)
                "070707" -> parseOdc(pos, records, links)
                else -> throw ArchiveFormatException("cpio: unrecognized header magic", pos)
            }
            pos = parsed.endOffset
            recordEnd = pos
            if (parsed.trailer) {
                if (!initramfs) break
                bounds.add(SegmentBounds(segmentStart!!, pos, segmentFirst, records.size, true))
                segmentStart = null
                links.clear()
            }
        }
        if (segmentStart != null) bounds.add(SegmentBounds(segmentStart, recordEnd, segmentFirst, records.size, false))
        val entries = ArrayList<ArchiveEntry>(records.size)
        val groups = ArrayList<Group>(records.size)
        for ((record, group) in records) {
            val size = if (record.entry.isDirectory) 0L else group.payload.storedSize
            entries.add(record.entry.copy { this.size = size; compressedSize = size }.locatedAt(group.payload.entry.dataOffset))
            groups.add(group)
        }
        val issued = entries.issuedBy(this, limits)
        val segments = bounds.map { b ->
            InitramfsSegment(b.start, b.end, b.trailer, ReadOnlyList(issued.subList(b.first, b.last)), b.codec)
        }
        return Directory(issued, groups, ReadOnlyList(segments), List(issued.size) { compressed[it] })
    }

    private fun skipZeros(start: Long, total: Long, buffer: ByteArray): Long {
        var pos = start
        while (pos < total) {
            // Reuse one header-sized buffer, never reading a valid record's body.
            val wanted = minOf(buffer.size.toLong(), total - pos).toInt()
            val count = source.read(pos, buffer, 0, wanted)
            if (count <= 0 || count > wanted) {
                throw ArchiveFormatException("initramfs: unexpected padding read (wanted $wanted, got $count)", pos)
            }
            for (index in 0 until count) if (buffer[index].toInt() != 0) return pos + index
            pos += count
        }
        return pos
    }

    /** The codec and name of a compressed segment that starts with [prefix], as the kernel recognizes them; null for none. */
    private fun compression(prefix: ByteArray): Pair<CodecId, String>? {
        fun starts(vararg bytes: Int): Boolean = prefix.size >= bytes.size &&
            bytes.indices.all { prefix[it].toInt() and 255 == bytes[it] }
        return when {
            starts(0x1f, 0x8b) || starts(0x1f, 0x9e) -> CodecId.GZIP to "gzip"
            starts(0x42, 0x5a, 0x68) -> CodecId.BZIP2 to "bzip2"
            starts(0xfd, 0x37, 0x7a, 0x58, 0x5a, 0) -> CodecId.XZ to "xz"
            starts(0x5d, 0) -> CodecId.LZMA to "LZMA"
            starts(0x89, 0x4c, 0x5a, 0x4f) -> CodecId.LZOP to "LZO"
            starts(0x02, 0x21, 0x4c, 0x18) || starts(0x04, 0x22, 0x4d, 0x18) -> CodecId.LZ4 to "LZ4"
            starts(0x28, 0xb5, 0x2f, 0xfd) -> CodecId.ZSTD to "Zstandard"
            else -> null
        }
    }

    /** The decoder for a compressed segment at [offset], or a refusal naming what is missing. */
    private fun memberDecoder(offset: Long, compression: Pair<CodecId, String>): MemberDecoder {
        val (codec, name) = compression
        val registry = decoders ?: throw ArchiveUnsupportedException(
            "initramfs: $name compressed segments need decoders; open with a CodecRegistry such as Codecs.REGISTRY", offset)
        return registry.decoder(codec) as? MemberDecoder
            ?: throw ArchiveUnsupportedException("initramfs: no $name decoder that can read one segment is registered", offset)
    }

    /** newc/crc: 6-byte magic + 13 × 8 hex fields = 110-byte header; 4-byte padding. */
    private fun parseNewc(pos: Long, crc: Boolean, out: ArrayList<Pair<Record, Group>>, links: MutableMap<LinkKey, Group>): ParsedRecord {
        val h = source.readFully(pos, 110)
        fun field(i: Int): Long = number(h, 6 + i * 8, 8, 16, pos)
        val inode = field(0)
        val mode = field(1)
        val nlink = field(4)
        val mtime = field(5)
        val fileSize = field(6)
        val major = field(7)
        val minor = field(8)
        val nameSize = field(11)
        val checksum = if (crc) field(12) else null
        val owner = CpioOwner.lenient { CpioOwner(field(2), field(3), field(9), field(10)) }
        val nameStart = pos + 110
        val nameBytes = readName(nameStart, nameSize)
        val dataStart = align4(nameStart + nameSize)
        source.requireRange(dataStart, fileSize)
        if (nameBytes.contentEquals(TRAILER_BYTES)) {
            checkTrailer(fileSize, pos + 54, checksum, pos + 102)
            return ParsedRecord(dataStart, true)
        }
        addEntry(out, links, nameBytes, nameStart, fileSize, mode, mtime, pos + 14, dataStart,
            if (nlink > 1) LinkKey(false, major, minor, inode) else null, checksum, pos + 102, owner)
        return ParsedRecord(align4(dataStart + fileSize), false)
    }

    /** odc: 6-byte magic + octal fields (76-byte header); no padding. */
    private fun parseOdc(pos: Long, out: ArrayList<Pair<Record, Group>>, links: MutableMap<LinkKey, Group>): ParsedRecord {
        val h = source.readFully(pos, 76)
        fun field(offset: Int, width: Int = 6) = number(h, offset, width, 8, pos)
        val device = field(6)
        val inode = field(12)
        val mode = field(18)
        val nlink = field(36)
        val mtime = field(48, 11)
        val nameSize = field(59)
        val fileSize = field(65, 11)
        val owner = CpioOwner.lenient { field(42).let { rdev -> CpioOwner(field(24), field(30), rdev / 256, rdev % 256) } }
        val nameStart = pos + 76
        val nameBytes = readName(nameStart, nameSize)
        val dataStart = nameStart + nameSize
        source.requireRange(dataStart, fileSize)
        if (nameBytes.contentEquals(TRAILER_BYTES)) {
            checkTrailer(fileSize, pos + 65, null, pos)
            return ParsedRecord(dataStart, true)
        }
        addEntry(out, links, nameBytes, nameStart, fileSize, mode, mtime, pos + 18, dataStart,
            if (nlink > 1) LinkKey(true, device, 0, inode) else null, null, pos, owner)
        return ParsedRecord(dataStart + fileSize, false)
    }

    /**
     * Old binary cpio: thirteen 16-bit words in the byte order of the magic (26 bytes), with the
     * modification time and file size as two words each, most significant first. The name and
     * the data are each padded to an even length.
     */
    private fun parseBinary(pos: Long, littleEndian: Boolean, out: ArrayList<Pair<Record, Group>>, links: MutableMap<LinkKey, Group>): ParsedRecord {
        val h = source.readFully(pos, 26)
        fun word(i: Int): Long {
            val a = h[2 * i].toInt() and 0xFF
            val b = h[2 * i + 1].toInt() and 0xFF
            return (if (littleEndian) (b shl 8) or a else (a shl 8) or b).toLong()
        }
        val device = word(1)
        val inode = word(2)
        val mode = word(3)
        val nlink = word(6)
        val mtime = (word(8) shl 16) or word(9)
        val nameSize = word(10)
        val fileSize = (word(11) shl 16) or word(12)
        val owner = CpioOwner(word(4), word(5), word(7) / 256, word(7) % 256)
        val nameStart = pos + 26
        val nameBytes = readName(nameStart, nameSize)
        val dataStart = nameStart + nameSize + (nameSize and 1)
        source.requireRange(dataStart, fileSize)
        if (nameBytes.contentEquals(TRAILER_BYTES)) {
            checkTrailer(fileSize, pos + 22, null, pos)
            return ParsedRecord(dataStart, true)
        }
        addEntry(out, links, nameBytes, nameStart, fileSize, mode, mtime, pos + 6, dataStart,
            if (nlink > 1) LinkKey(true, device, 0, inode) else null, null, pos, owner)
        return ParsedRecord(dataStart + fileSize + (fileSize and 1), false)
    }

    private fun addEntry(
        out: ArrayList<Pair<Record, Group>>, links: MutableMap<LinkKey, Group>, nameBytes: ByteArray,
        nameStart: Long, size: Long, mode: Long, mtime: Long, modeOffset: Long, dataStart: Long,
        key: LinkKey?, checksum: Long?, checksumOffset: Long, owner: CpioOwner,
    ) {
        try {
            limits.checkEntryCount(out.size + 1)
        } catch (error: DecompressionBombException) {
            throw error.withEntryContext(nameBytes.decodeToString(), nameStart)
        }
        val name = nameDecoder.decodeStoredName(nameBytes, nameStart)
        val isDir = (mode and 0xF000L) == 0x4000L // S_IFDIR
        val entry = ArchiveEntry(name, if (isDir) 0L else size, isDir) {
            lastModifiedEpochSeconds = mtime
            unixMode = mode.toInt()
            owner.applyTo(this, mode)
        }.withNameBytes(nameBytes).locatedAt(dataStart)
        if (size == 0L && checksum != null) checkSum(name, checksumOffset, checksum, 0)
        val record = Record(entry, size, mode and 0xF000L, modeOffset, checksum, checksumOffset)
        val linkKey = if (isDir) null else key
        val group = linkKey?.let { links[it] }
        if (group == null) {
            val fresh = Group(record)
            if (linkKey != null) links[linkKey] = fresh
            out.add(record to fresh)
        } else {
            if (group.first.type != record.type) {
                throw ArchiveFormatException("cpio: conflicting hard-link file types", record.modeOffset, name)
            }
            group.records.add(record)
            if (size > 0) group.payload = record
            out.add(record to group)
        }
    }

    private fun checkTrailer(size: Long, sizeOffset: Long, checksum: Long?, checksumOffset: Long) {
        if (size != 0L) throw ArchiveFormatException("cpio: trailer has a data body", sizeOffset, "TRAILER!!!")
        if (checksum != null) checkSum("TRAILER!!!", checksumOffset, checksum, 0)
    }

    private fun checkSum(name: String, offset: Long, expected: Long, actual: Long) {
        if (actual != expected) throw ArchiveFormatException("cpio: byte-sum checksum mismatch (expected $expected, got $actual)", offset, name)
    }

    private fun byteSum(bytes: ByteArray, length: Int): Long {
        var sum = 0L
        for (i in 0 until length) sum += bytes[i].toLong() and 255L
        return sum and 0xffffffffL
    }

    private fun storedSum(source: RandomAccessSource, record: Record, buffer: ByteArray): Long =
        withEntryContext(record.entry.name, record.entry.dataOffset) {
            source.requireRange(record.entry.dataOffset, record.storedSize)
            var read = 0L
            var sum = 0L
            while (read < record.storedSize) {
                val wanted = minOf(buffer.size.toLong(), record.storedSize - read).toInt()
                val offset = record.entry.dataOffset + read
                val count = source.read(offset, buffer, 0, wanted)
                if (count <= 0 || count > wanted) {
                    throw ArchiveFormatException("cpio: unexpected read at $offset (wanted $wanted, got $count)", offset)
                }
                sum = (sum + byteSum(buffer, count)) and 0xffffffffL
                read += count
            }
            sum
        }

    private fun readName(offset: Long, length: Long): ByteArray {
        if (length < 1) throw ArchiveFormatException("cpio: empty name field", offset)
        val bytes = source.readFullyChecked(offset, length)
        if (bytes.last().toInt() != 0) throw ArchiveFormatException("cpio: missing name terminator", offset)
        return bytes.copyOf(bytes.indexOf(0))
    }

    private fun align4(v: Long): Long {
        val padding = (4 - (v and 3L)) and 3L
        source.requireRange(v, padding)
        return v + padding
    }

    private fun number(b: ByteArray, off: Int, len: Int, radix: Int, headerOffset: Long): Long {
        var v = 0L
        for (i in off until off + len) {
            val c = b[i].toInt() and 255
            val d = when (c) {
                in '0'.code..'9'.code -> c - '0'.code
                in 'a'.code..'f'.code -> c - 'a'.code + 10
                in 'A'.code..'F'.code -> c - 'A'.code + 10
                else -> -1
            }
            if (d < 0 || d >= radix) throw ArchiveFormatException("cpio: invalid base-$radix digit", headerOffset + i)
            v = v * radix + d
        }
        return v
    }

    /** The format descriptor, and the reader's internal format constants. */
    public companion object {
        /** cpio's descriptor: the newc, crc and odc magic numbers, and the old binary one in either byte order. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.CPIO, { header, _ ->
            (header.hasPrefix(0x30, 0x37, 0x30, 0x37, 0x30) && header.u8(5).let { it == 0x31 || it == 0x32 || it == 0x37 }) ||
                isBinaryCpioMagic(header)
        }) { source, options -> CpioReader(source, options.nameDecoder ?: ArchiveNameDecoder.UTF8, options.limits) }
        private val TRAILER_BYTES = "TRAILER!!!".encodeToByteArray()

        @JvmSynthetic
        internal fun initramfs(
            source: RandomAccessSource, nameDecoder: ArchiveNameDecoder, limits: ArchiveLimits, decoders: CodecRegistry?,
        ): CpioReader = CpioReader(source, nameDecoder, limits, true, decoders)
    }
}

/** The owner ids and device number of a cpio record; the device applies to device nodes only. */
internal class CpioOwner(val uid: Long?, val gid: Long?, val rdevMajor: Long?, val rdevMinor: Long?) {
    companion object {
        /** Owner fields are informational: a malformed one reads as absent instead of failing the listing. */
        fun lenient(read: () -> CpioOwner): CpioOwner = try { read() } catch (_: ArchiveException) { CpioOwner(null, null, null, null) }
    }

    fun applyTo(builder: ArchiveEntry.Builder, mode: Long) {
        builder.uid = uid
        builder.gid = gid
        val type = mode and 0xF000L
        if (type == 0x2000L || type == 0x6000L) {
            builder.deviceMajor = rdevMajor
            builder.deviceMinor = rdevMinor
        }
    }
}
