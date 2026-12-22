package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.archive.asByteSource
import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.archive.readEntryChecked
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.security.DecompressionBombException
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
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.archive.copyRangeTo

/**
 * TAR reader (v7 / ustar / GNU). TAR has no compression of its own — it is a
 * concatenation of 512-byte-record entries — so this reader needs no codec; a
 * `.tar.gz` is this reader composed over [io.github.yuroyami.archivekodec.wrapper.Gzip].
 *
 * Supports: ustar `prefix` + `name` (long-path), GNU `L` long-name pseudo-entries,
 * octal and GNU base-256 numeric fields, normal files / directories, and links: a
 * symbolic link (type `2`) lists its target length and reads as its target text, and a hard
 * link (type `1`) lists and reads as the earlier member it names (see
 * [ArchiveEntry.isSymbolicLink], [ArchiveEntry.isHardLink], [ArchiveEntry.linkTarget]); GNU
 * `K` long targets and pax `linkpath` are followed. pax `x` records
 * apply to the next member and `g` records to every later one; their `path`, `size`
 * and `mtime` override the ustar fields (pax names are UTF-8 unless `hdrcharset` is
 * `BINARY`). Sparse members (GNU `S`, and pax GNU sparse 0.0, 0.1 and 1.0) list their
 * expanded size, with [ArchiveEntry.compressedSize] holding the stored bytes, and read
 * with zero-filled holes. Holes count toward the output limit; for the ratio limit, a sparse
 * member's expanded size is measured against the larger of its stored bytes and the whole
 * archive's size, so a small archive cannot expand to gigabytes of zeros.
 * Ustar prefixes require the complete `ustar\u0000` marker; old GNU/v7 tails are not paths.
 * Every nonzero header must have a valid unsigned or legacy signed-byte checksum.
 * Complete records may end without a trailer; nonempty partial headers are rejected.
 * [limits] caps the listing count and supplies the default policy for each read.
 *
 * Owns the supplied source; close this reader to release it, including after a
 * failed operation. This reader is not thread-safe. Keep it on one thread or
 * externally serialize all access, including [close]. The list from [entries]
 * must be treated as read-only; it may share the reader's cached metadata.
 */
public class TarReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8

    /**
     * Listed entries with, at the same index, the sparse map if any and the link: a
     * symbolic link's target bytes, or a hard link's target index in the listing.
     */
    private class Directory(val entries: List<ArchiveEntry>, val sparse: List<SparseMap?>, val links: List<Any?>)

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "TarReader(source=$ownedSource)"

    override val format: ArchiveFormat = ArchiveFormat.TAR

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    private fun directory(): Directory = ownedSource.metadata {
        val links = ArrayList<Any?>()
        val (entries, sparse) = parse(links)
        Directory(entries.issuedBy(this, options), sparse, links)
    }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "TAR")
        val slot = listed.slotIn(this)
        return when (val link = directory.links[slot]) {
            is ByteArray -> withEntryContext(listed.name, listed.dataOffset) {
                limits.checkOutputSize(link.size.toLong())
                link.copyOf()
            }
            is Int -> {
                val target = directory.entries[link]
                withEntryContext(listed.name, listed.dataOffset) { readListed(target, directory.sparse[link], limits) }
            }
            is String -> throw ArchiveFormatException("TAR: hard link names '$link', which is not an earlier member", listed.dataOffset, listed.name)
            else -> readListed(listed, directory.sparse[slot], limits)
        }
    }

    /**
     * Stream the member to [sink] in pieces of at most a MiB: a regular member is a range of
     * the archive, a sparse one its stored runs with zeros written for the holes between.
     */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "TAR")
        val slot = listed.slotIn(this)
        return when (val link = directory.links[slot]) {
            is ByteArray -> withEntryContext(listed.name, listed.dataOffset) {
                limits.checkOutputSize(link.size.toLong())
                if (link.isNotEmpty()) sink.write(link.copyOf(), 0, link.size)
                link.size.toLong()
            }
            is Int -> {
                val target = directory.entries[link]
                withEntryContext(listed.name, listed.dataOffset) { streamListed(target, directory.sparse[link], sink, limits) }
            }
            is String -> throw ArchiveFormatException("TAR: hard link names '$link', which is not an earlier member", listed.dataOffset, listed.name)
            else -> streamListed(listed, directory.sparse[slot], sink, limits)
        }
    }

    private fun streamListed(entry: ArchiveEntry, sparse: SparseMap?, sink: ByteSink, limits: ArchiveLimits): Long = withEntryContext(entry.name, entry.dataOffset) {
        val source = ownedSource.source
        checkListed(entry, sparse, limits)
        if (entry.isDirectory || entry.size == 0L) return@withEntryContext 0L
        if (sparse == null) return@withEntryContext source.copyRangeTo(entry.dataOffset, entry.size, sink, null)
        source.requireRange(entry.dataOffset, sparse.storedSize)
        val buffer = ByteArray(minOf(entry.size, COPY_PIECE.toLong()).toInt())
        var stored = entry.dataOffset
        var written = 0L
        for (i in sparse.offsets.indices) {
            val gap = sparse.offsets[i] - written
            if (gap > 0) { buffer.fill(0); sink.writeZeros(gap, buffer) }
            source.copyRangeTo(stored, sparse.lengths[i], sink, buffer)
            stored += sparse.lengths[i]
            written = sparse.offsets[i] + sparse.lengths[i]
        }
        if (entry.size > written) { buffer.fill(0); sink.writeZeros(entry.size - written, buffer) }
        entry.size
    }

    /** Read a member's data from the archive as the caller asks for it, with zeros for the holes of a sparse one. */
    @Throws(ArchiveException::class)
    override fun open(entry: ArchiveEntry, limits: ArchiveLimits): ByteSource {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "TAR")
        val slot = listed.slotIn(this)
        val link = directory.links[slot]
        val data = if (link is Int) link else slot
        if (link is ByteArray || link is String) return super.open(listed, limits)
        val member = directory.entries[data]
        return withEntryContext(listed.name, listed.dataOffset) {
            val sparse = directory.sparse[data]
            checkListed(member, sparse, limits)
            val stored = ownedSource.source.asByteSource(member.dataOffset, if (member.isDirectory) 0 else sparse?.storedSize ?: member.size)
            if (sparse == null) return@withEntryContext stored
            val cursor = SparseCursor(sparse)
            ByteSource { into, offset, length ->
                val hole = cursor.hole
                val n = when {
                    hole > 0 -> minOf(hole, length.toLong()).toInt().also { into.fill(0, offset, offset + it) }
                    cursor.run > 0 -> stored.read(into, offset, minOf(cursor.run, length.toLong()).toInt())
                    else -> -1
                }
                if (n > 0) cursor.advance(n)
                n
            }
        }
    }

    private fun checkListed(entry: ArchiveEntry, sparse: SparseMap?, limits: ArchiveLimits) {
        limits.checkOutputSize(entry.size)
        // Holes cost no input per byte, but a sparse member's output is measured against the
        // larger of its stored bytes and the whole archive, so a small archive cannot claim
        // gigabytes of zeros under the ratio limit. A member without holes reads 1:1.
        if (sparse == null) limits.checkRatio(entry.compressedSize, entry.compressedSize)
        else limits.checkRatio(maxOf(entry.compressedSize, ownedSource.source.size, 1L), entry.size)
    }

    private fun readListed(entry: ArchiveEntry, sparse: SparseMap?, limits: ArchiveLimits): ByteArray = withEntryContext(entry.name, entry.dataOffset) {
        val source = ownedSource.source
        checkListed(entry, sparse, limits)
        if (entry.isDirectory || entry.size == 0L) return@withEntryContext ByteArray(0)
        if (sparse == null) return@withEntryContext source.readEntryChecked(entry.dataOffset, entry.size)
        requireByteArraySize(entry.size, entry.dataOffset)
        val out = ByteArray(entry.size.toInt())
        var stored = entry.dataOffset
        for (i in sparse.offsets.indices) {
            val length = sparse.lengths[i].toInt()
            var got = 0
            while (got < length) {
                val n = source.read(stored + got, out, sparse.offsets[i].toInt() + got, length - got)
                if (n <= 0 || n > length - got) {
                    throw ArchiveFormatException("TAR: unexpected read at ${stored + got} (wanted ${length - got}, got $n)", stored + got)
                }
                got += n
            }
            stored += length
        }
        return@withEntryContext out
    }

    private fun parse(links: MutableList<Any?>): Pair<List<ArchiveEntry>, List<SparseMap?>> {
        val out = ArrayList<ArchiveEntry>()
        val maps = ArrayList<SparseMap?>()
        val total = source.size
        if (total < 0) throw ArchiveFormatException("TAR: negative source size", 0)
        val headers = TarHeaderState(options, checkNames = false) // issuedBy checks the listing's names
        // The last non-directory member of each name, for hard links: one lookup, not a scan.
        val lastByName = HashMap<String, Int>()
        // Names, link targets and attributes the listing keeps, charged to maxDecoderMemory: a
        // global pax path is copied into every later member.
        var retained = 0L
        var pos = 0L
        while (pos < total) {
            if (total - pos < BLOCK) {
                // A partial record of zeros ends the archive, as a missing trailer does.
                if (!headers.inMember && source.readFully(pos, (total - pos).toInt()).all { it.toInt() == 0 }) break
                throw ArchiveFormatException("TAR: truncated header", pos)
            }
            val at = pos
            pos += BLOCK
            when (val step = headers.onRecord(source.readFully(at, BLOCK), at)) {
                TarHeaderState.Step.End -> return out to maps // two zero records mark the end; one is enough to stop
                TarHeaderState.Step.More -> Unit
                is TarHeaderState.Step.Metadata -> {
                    source.requireRange(pos, step.size.toLong() + step.padding)
                    headers.onMetadata(step.type, source.readFullyChecked(pos, step.size.toLong()), pos)
                    pos += step.size + step.padding
                }
                is TarHeaderState.Step.Skip -> {
                    source.requireRange(pos, step.bytes)
                    pos += step.bytes
                }
                is TarHeaderState.Step.Entry -> {
                    source.requireRange(pos, step.stored)
                    source.requireRange(pos + step.stored, step.skipAfter)
                    var entry = step.entry
                    val link = step.linkBytes
                    if (entry.isHardLink) {
                        // A hard link shares an earlier member's data; it lists that member's size.
                        // Point at the data's owner: a hard link to a link shares that link's target.
                        val index = lastByName[tarLinkKey(entry.linkTarget.orEmpty())] ?: -1
                        if (index >= 0) entry = entry.copy { size = out[index].size }
                        links.add(if (index < 0) entry.linkTarget.orEmpty() else links[index] ?: index)
                    } else {
                        links.add(if (entry.isSymbolicLink) link else null)
                    }
                    entry = entry.locatedAt(if (link != null) step.headerAt else pos)
                    retained += 3L * (entry.nameBytes?.size ?: 0) + 3L * (link?.size ?: 0) + entry.xattrs.values.sumOf { it.size.toLong() }
                    if (retained > limits.maxDecoderMemory) {
                        throw DecompressionBombException("TAR: the listing's names and metadata exceed the decoder memory limit ${limits.maxDecoderMemory} B")
                    }
                    if (!entry.isDirectory) lastByName[tarLinkKey(entry.name)] = out.size
                    out.add(entry)
                    maps.add(step.sparse)
                    pos += step.stored + step.skipAfter
                }
            }
        }
        if (headers.inMember) throw ArchiveFormatException("TAR: truncated sparse map", pos)
        return out to maps
    }

    /** The format descriptor, and the reader's internal format constants. */
    public companion object {
        /**
         * TAR's descriptor: a header record with a valid checksum, or an end-of-archive record of
         * zeros. Names use [ArchiveNameDecoder.UTF8] unless the options give a decoder.
         */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.TAR, { header, _ ->
            TarHeader.hasValidChecksum(header) || TarHeader.isZeroRecord(header)
        }) { source, options -> TarReader(source, options) }
        private const val BLOCK = TarHeader.SIZE
    }
}
