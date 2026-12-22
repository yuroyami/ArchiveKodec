package io.github.yuroyami.archivekodec.archive.cpio

import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.archive.readSharing
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.EntryCursors
import io.github.yuroyami.archivekodec.archive.EntryCursor
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.asByteSource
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
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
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
    private val options: ArchiveOpenOptions,
    /** Read a buffer of several archives, decoding compressed ones with the options' codecs. */
    private val initramfs: Boolean,
) : ArchiveReader {
    public constructor(source: RandomAccessSource, options: ArchiveOpenOptions) : this(source, options, false)

    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8
    private val decoders: CodecRegistry? = options.codecs.takeIf { initramfs }


    /** A listed record. [header] is null for one of a compressed segment, which the forward reader checks. */
    private class Record(val entry: ArchiveEntry, val storedSize: Long, val header: CpioHeader?)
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
    ) {
        /** The index of the segment that holds entry [slot]. */
        fun segmentOf(slot: Int): Int {
            var low = 0
            var high = starts.size - 1
            while (low < high) {
                val middle = (low + high + 1) / 2
                if (starts[middle] <= slot) low = middle else high = middle - 1
            }
            return low
        }

        /** The index of each segment's first entry. */
        private val starts = IntArray(segments.size).also { starts ->
            for (i in 1 until starts.size) starts[i] = starts[i - 1] + segments[i - 1].entries.size
        }
    }
    private data class ParsedRecord(val endOffset: Long, val trailer: Boolean)
    private data class SegmentBounds(
        val start: Long, val end: Long, val first: Int, val last: Int, val trailer: Boolean, val codec: CodecId? = null,
    )

    /** A compressed initramfs segment: one stream of [codec] from [start] to [end]. */
    private class CompressedSegment(val start: Long, val end: Long, val codec: CodecId, val decoder: Decoder)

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
    override fun close() {
        cursors?.close()
        cursors = null
        ownedSource.close()
    }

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

    /** Pass the data of a compressed segment's entry to [sink]: memory stays near the decoder's window and one header. */
    private fun readCompressed(listed: ArchiveEntry, compressed: Compressed, sink: ByteSink, limits: ArchiveLimits): Long {
        compressed.refusal?.let { throw it }
        limits.checkOutputSize(listed.size)
        if (listed.isDirectory || listed.size == 0L) return 0L
        return passes(compressed.segment).visit(compressed.payload) { it.reader.read(sink, limits) }
    }

    /** The passes over the compressed segment read last. */
    private var cursors: EntryCursors<SegmentCursor>? = null
    private var cursorSegment: CompressedSegment? = null

    private fun passes(segment: CompressedSegment): EntryCursors<SegmentCursor> {
        cursors?.let { if (cursorSegment === segment) return it }
        cursors?.close()
        cursorSegment = segment
        return EntryCursors { SegmentCursor(segment) }.also { cursors = it }
    }

    /** A forward pass over the archives in one compressed segment. */
    private inner class SegmentCursor(segment: CompressedSegment) : EntryCursor {
        private val layer = segment.decoder.source(source.asByteSource(segment.start, segment.end - segment.start), limits)

        // Each read has checked its entry's size against its own limits, and the listing its sums.
        val reader = CpioStreamReader(layer, options.copy { limits = limits.copy { maxUncompressedBytes = Long.MAX_VALUE } })
            .also { it.onMismatch = { _, _ -> } }
        override var index = -1
            private set

        override fun next(): Boolean {
            while (reader.next() == null) if (reader.atInputEnd || reader.resumeAfterTrailer() != true) return false
            index++
            return true
        }

        override fun close(): Unit = layer.close()
    }

    /** Read [entries] in archive order; a compressed segment is decoded once for all of its entries. */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks) {
        val directory = directory()
        val ordered = directory.entries.inArchiveOrder(entries)
        if (directory.compressed.all { it == null }) {
            readSharing(ordered, limits, sinks) { _, _ -> false }
            return
        }
        fun segment(entry: ArchiveEntry) = directory.compressed[entry.slotIn(this)]?.segment
        fun payload(entry: ArchiveEntry) = directory.compressed[entry.slotIn(this)]?.payload ?: 0
        // The sort is stable, so segments, and entries of stored ones, keep their order.
        val sorted = ordered.sortedWith(compareBy({ directory.segmentOf(it.slotIn(this)) }, { payload(it) }))
        readSharing(sorted, limits, sinks) { a, b -> segment(a) != null && segment(a) === segment(b) && payload(a) == payload(b) }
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
            val source = checkedSource(listed, group, limits)
            if (listed.isDirectory || listed.size == 0L) 0L
            else source.copyRangeTo(group.payload.entry.dataOffset, group.payload.storedSize, sink, null)
        }
    }

    /**
     * Read the member's data from the archive as the caller asks for it. A crc record's byte sum
     * is checked first, over the stored bytes. A member of a compressed segment is decoded whole.
     */
    @Throws(ArchiveException::class)
    override fun open(entry: ArchiveEntry, limits: ArchiveLimits): ByteSource {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "cpio")
        if (directory.compressed[listed.slotIn(this)] != null || listed.isDirectory || listed.size == 0L) return super.open(listed, limits)
        val group = directory.groups[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            checkedSource(listed, group, limits).asByteSource(group.payload.entry.dataOffset, group.payload.storedSize)
        }
    }

    /** The archive's source, once [listed] passed [limits] and the sums of its crc records in [group] match. */
    private fun checkedSource(listed: ArchiveEntry, group: Group, limits: ArchiveLimits): RandomAccessSource {
        val source = ownedSource.source
        limits.checkOutputSize(listed.size)
        limits.checkRatio(listed.size, listed.size)
        var buffer: ByteArray? = null
        for (record in group.records) {
            if (record.header?.checksum == null) continue
            val sum = if (record.storedSize == 0L) 0L
                else storedSum(source, record, buffer ?: ByteArray(8192).also { buffer = it })
            record.header.checkSum(record.entry.name, sum)
        }
        return source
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
            if (record.header?.checksum == null) continue
            val sum = if (record === payload && record.storedSize == bytes.size.toLong()) {
                byteSum(bytes, bytes.size)
            } else if (record.storedSize == 0L) {
                0L
            } else {
                val scratch = buffer ?: ByteArray(8192).also { buffer = it }
                storedSum(source, record, scratch)
            }
            record.header.checkSum(record.entry.name, sum)
        }
        bytes
    }

    private fun parse(): Directory {
        val records = ArrayList<Pair<Record, Group>>()
        val links = HashMap<CpioLinkKey, Group>()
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
                val listing = CpioForwardListing(options, sequence = true)
                val end = pos + withEntryContext("${compression.second} segment", pos) {
                    (decoder as MemberDecoder).decodeMember(source.asByteSource(pos, total - pos), listing.sink, limits)
                }
                val result = withEntryContext("${compression.second} segment", pos) { listing.finish() }
                val first = records.size
                limits.checkEntryCount(first + result.entries.size)
                val stored = CompressedSegment(pos, end, compression.first, decoder)
                for ((index, entry) in result.entries.withIndex()) {
                    // Entries of a compressed segment are located at the segment's start.
                    val record = Record(entry.locatedAt(pos), entry.size, null)
                    records.add(record to Group(record))
                    compressed[first + index] = Compressed(stored, result.payloads[index], result.refusals[index])
                }
                bounds.add(SegmentBounds(pos, end, first, records.size, listing.endedWithTrailer, compression.first))
                pos = end
                recordEnd = pos
                continue
            }
            if (initramfs && isBinaryCpioMagic(prefix)) throw ArchiveUnsupportedException("initramfs: old binary cpio is not supported; expected newc/crc", pos)
            val headerSize = CpioHeader.sizeAt(prefix, pos)
            if (initramfs) {
                if (headerSize != 110) throw ArchiveUnsupportedException("initramfs: odc cpio is not supported; expected newc/crc", pos)
                if (pos and 3L != 0L) throw ArchiveFormatException("initramfs: cpio header is not four-byte aligned", pos)
                if (segmentStart == null) {
                    if (bounds.size >= limits.maxSegments) {
                        throw DecompressionBombException("initramfs: segment count exceeds limit ${limits.maxSegments}", pos, null, null)
                    }
                    segmentStart = pos
                    segmentFirst = records.size
                }
            }
            val parsed = record(CpioHeader.parse(source.readFully(pos, headerSize), pos), records, links)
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
        val issued = entries.issuedBy(this, options)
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
    private fun memberDecoder(offset: Long, compression: Pair<CodecId, String>): Decoder {
        val (codec, name) = compression
        val registry = decoders ?: throw ArchiveUnsupportedException(
            "initramfs: $name compressed segments need decoders; open with a CodecRegistry such as Codecs.REGISTRY", offset)
        return registry.decoder(codec)?.takeIf { it is MemberDecoder }
            ?: throw ArchiveUnsupportedException("initramfs: no $name decoder that can read one segment is registered", offset)
    }

    /** Add the record of [header] to [out], unless it is a trailer, and return where it ends. */
    private fun record(header: CpioHeader, out: ArrayList<Pair<Record, Group>>, links: MutableMap<CpioLinkKey, Group>): ParsedRecord {
        val nameBytes = header.name(source.readFullyChecked(header.nameStart, header.nameSize))
        val nameEnd = header.nameStart + header.nameSize
        source.requireRange(nameEnd, header.namePadding)
        val dataStart = nameEnd + header.namePadding
        source.requireRange(dataStart, header.size)
        if (header.isTrailer(nameBytes)) return ParsedRecord(dataStart, true)
        addEntry(header, nameBytes, dataStart, out, links)
        source.requireRange(dataStart + header.size, header.dataPadding)
        return ParsedRecord(dataStart + header.size + header.dataPadding, false)
    }

    private fun addEntry(
        header: CpioHeader, nameBytes: ByteArray, dataStart: Long,
        out: ArrayList<Pair<Record, Group>>, links: MutableMap<CpioLinkKey, Group>,
    ) {
        try {
            limits.checkEntryCount(out.size + 1)
        } catch (error: DecompressionBombException) {
            throw error.withEntryContext(nameBytes.decodeToString(), header.nameStart)
        }
        val record = Record(header.entry(nameBytes, nameDecoder, dataStart), header.size, header)
        if (header.size == 0L) header.checkSum(record.entry.name, 0)
        val linkKey = if (header.isDirectory) null else header.link
        val group = linkKey?.let { links[it] }
        if (group == null) {
            val fresh = Group(record)
            if (linkKey != null) links[linkKey] = fresh
            out.add(record to fresh)
        } else {
            if ((group.first.header!!.mode xor header.mode) and 0xF000L != 0L) {
                throw ArchiveFormatException("cpio: conflicting hard-link file types", header.modeOffset, record.entry.name)
            }
            group.records.add(record)
            if (header.size > 0) group.payload = record
            out.add(record to group)
        }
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

    /** The format descriptor, and the reader's internal format constants. */
    public companion object {
        /** cpio's descriptor: the newc, crc and odc magic numbers, and the old binary one in either byte order. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.CPIO, { header, _ ->
            (header.hasPrefix(0x30, 0x37, 0x30, 0x37, 0x30) && header.u8(5).let { it == 0x31 || it == 0x32 || it == 0x37 }) ||
                isBinaryCpioMagic(header)
        }) { source, options -> CpioReader(source, options) }

        @JvmSynthetic
        internal fun initramfs(source: RandomAccessSource, options: ArchiveOpenOptions): CpioReader = CpioReader(source, options, true)
    }
}
