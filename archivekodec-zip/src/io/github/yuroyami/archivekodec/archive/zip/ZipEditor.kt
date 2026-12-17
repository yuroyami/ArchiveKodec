package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSink
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.readFullyInto
import io.github.yuroyami.archivekodec.archive.sinkAt
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.util.readI64Le
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Changes a ZIP archive in place, without rewriting the members it keeps: [append] adds
 * entries, [delete] removes them. Both read the archive through a [RandomAccessSource] and
 * write through a [RandomAccessSink] over the same bytes, such as `FileRandomAccessSource(path)`
 * and `FileRandomAccessSink(path, truncate = false)` from `archivekodec-io`, or use the
 * `ByteArray` overloads. Neither closes the source or the sink.
 *
 * The source must show what the sink holds, including the writes of an earlier edit. A
 * `FileRandomAccessSource` fixes its size and caches pages when it opens, so open a new one
 * for each edit. A source and sink of different sizes are refused with
 * [IllegalArgumentException] before anything is written.
 *
 * The archive is listed with [ZipReader] first, so an archive the reader refuses is refused
 * here, before anything is written. The records of the members kept are copied verbatim:
 * their names, comments, extra fields (ZIP64 included), data descriptors and encryption
 * (ZipCrypto, WinZip AES and strong encryption alike) stay as they are, and their data is not
 * read. Only a member's local header offset changes, and only when [delete] compacts.
 *
 * - [append] writes the new entries where the central directory began, right after the last
 *   member, as [ZipStreamWriter] writes them (data descriptors, ZIP64 where sizes or offsets
 *   need it), then a new central directory with the old records first, and new end records.
 * - [delete] writes the central directory again without the removed records and leaves their
 *   data in place, unreachable, unless `compact` is set: then the members after a removed one
 *   move down over it, in order, and their offsets in the directory follow. Compaction also
 *   drops space no record covers after the first member kept in place, such as data an
 *   earlier delete left behind; what lies before the first listed member (a prefix, or a
 *   member deleted earlier without compaction) stays, since it cannot be told from a prefix.
 *
 * Both write ZIP64 end records when the entry count passes 65535 or the directory's size or
 * offset reaches 4 GiB, whether or not the archive had them. The archive comment is kept
 * byte for byte (an [append] with [ArchiveWriteOptions.comment] set replaces it). A prefix
 * before the archive, such as a self-extracting program, stays, and offsets keep the
 * convention the archive uses (relative to the prefix or to the file). A central directory
 * digital signature (`PK\x05\x05`) is dropped, since it no longer signs the directory, and so
 * are bytes after the end record's comment.
 *
 * Refused, with nothing written: split and spanned archives (an end record naming another
 * disk, a ZIP64 locator counting more than one, or the `PK\x07\x08` and `PK00` markers of a
 * spanned set), an encrypted central directory (bit 13, or a ZIP64 end record with an
 * extensible data sector), and an [append] of a name the archive already holds: delete it
 * first. Entries are written as [ZipWriter] writes [EntrySpec]s, with the strictness, codecs
 * and methods of the [ArchiveWriteOptions] given.
 *
 * Failure: when [append], or a [delete] without compaction, fails after writing, the old
 * central directory and end records are written back where they were and the sink is cut to
 * its old size, so the archive reads as before (unless the sink itself fails). A compacting
 * delete moves data in place and cannot be undone half way: copy the archive first when that
 * matters. The sink must support [RandomAccessSink.truncate] whenever the archive shrinks.
 *
 * Import this object directly; it is not reachable from the `ArchiveKodec` object.
 */
public object ZipEditor {
    private const val SPLIT = "ZIP: split or spanned archives cannot be edited in place"
    private const val PK00 = 0x30304b50L
    private const val MAX_32 = 0xFFFFFFFFL
    private const val COPY_CHUNK = 1 shl 20

    /**
     * Append [entries] to the archive [source] reads and [sink] writes, keeping every member
     * already there. Entry data given as a source is streamed, as [ZipStreamWriter.put] does.
     * The archive comment stays, unless [options] sets one.
     *
     * @param reading how to list the archive: its name decoder and limits. Turn
     *   [io.github.yuroyami.archivekodec.security.ArchiveLimits.rejectUnsafeNames] off to edit an
     *   archive whose names the default limits refuse.
     * @return the archive's new size in bytes.
     * @throws ArchiveFormatException if the archive is damaged, a name is already in it or
     *   repeats, or an entry breaks the rules [ZipWriter.writeEntries] states.
     * @throws ArchiveUnsupportedException for a split, spanned or directory-encrypted archive, or
     *   an entry method the registry cannot encode.
     * @throws IllegalArgumentException if [source] and [sink] differ in size; nothing is written.
     * @throws ArchiveException for a failure of the source, the sink or an entry's data.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun append(
        source: RandomAccessSource,
        sink: RandomAccessSink,
        entries: List<EntrySpec>,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
        reading: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT,
    ): Long {
        val layout = open(source, sink, reading)
        val names = HashSet<String>()
        for (entry in layout.entries) names += entry.name
        for (entry in entries) {
            val name = if (entry.type == EntryType.DIRECTORY && !entry.name.endsWith('/')) "${entry.name}/" else entry.name
            if (entry.type != EntryType.FILE && entry.type != EntryType.DIRECTORY && entry.type != EntryType.SYMBOLIC_LINK) {
                throw ArchiveFormatException("ZIP cannot hold a ${entry.type}", entryName = entry.name)
            }
            ZipWriter.encodeName(name)
            if (!names.add(name)) throw ArchiveFormatException("ZIP: the archive already holds '$name'; delete it first", entryName = name)
        }
        val tail = source.readFullyChecked(layout.directoryStart, source.size - layout.directoryStart)
        val writer = ZipStreamWriter(sink.sinkAt(layout.directoryStart), options, layout.directoryStart - layout.prefix, layout.records.map { it.raw })
        try {
            for (entry in entries) writer.put(entry)
            if (options.comment != null) writer.finish() else writer.finishRaw(layout.comment)
            return end(sink, writer.offset + layout.prefix)
        } catch (error: Throwable) {
            restore(sink, layout.directoryStart, tail, error)
            throw error
        }
    }

    /**
     * Remove the entries named [names] (every record of a repeated name) from the archive
     * [source] reads and [sink] writes. With [compact], the members after them move down and
     * the archive shrinks by their size; without, only the central directory changes.
     *
     * @return the number of records removed.
     * @throws IllegalArgumentException if a name is not in the archive, or [source] and [sink]
     *   differ in size; nothing is written.
     * @throws ArchiveFormatException if the archive is damaged.
     * @throws ArchiveUnsupportedException for a split, spanned or directory-encrypted archive, or
     *   a sink that cannot be truncated.
     * @throws ArchiveException for a failure of the source or the sink.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun delete(
        source: RandomAccessSource,
        sink: RandomAccessSink,
        names: Collection<String>,
        compact: Boolean = false,
        reading: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT,
    ): Int {
        val wanted = names.toSet()
        val layout = open(source, sink, reading)
        val missing = wanted - layout.entries.map { it.name }.toSet()
        require(missing.isEmpty()) { "ZIP: the archive holds no entry named ${missing.joinToString { "'$it'" }}" }
        return remove(source, sink, layout, compact) { it.name in wanted }
    }

    /**
     * Remove the entries [select] picks from the listing [ZipReader] gives, as the other
     * [delete] does. With no entry picked and [compact] set, this only drops the space no
     * member covers.
     *
     * @return the number of records removed.
     * @throws IllegalArgumentException if [source] and [sink] differ in size; nothing is written.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    public fun delete(
        source: RandomAccessSource,
        sink: RandomAccessSink,
        compact: Boolean,
        reading: ArchiveOpenOptions,
        select: (ArchiveEntry) -> Boolean,
    ): Int = remove(source, sink, open(source, sink, reading), compact, select)

    /** [append] to a copy of [archive] in memory; the result is the new archive. */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun append(archive: ByteArray, entries: List<EntrySpec>, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray {
        val sink = copyOf(archive)
        append(ByteArrayRandomAccessSource(archive), sink, entries, options)
        return sink.toByteArray()
    }

    /** [delete] from a copy of [archive] in memory; the result is the new archive. */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun delete(archive: ByteArray, names: Collection<String>, compact: Boolean = false): ByteArray {
        val sink = copyOf(archive)
        delete(ByteArrayRandomAccessSource(archive), sink, names, compact)
        return sink.toByteArray()
    }

    private fun copyOf(archive: ByteArray): ByteArrayRandomAccessSink =
        ByteArrayRandomAccessSink(archive.size + 1024).also { it.write(0, archive) }

    private fun remove(source: RandomAccessSource, sink: RandomAccessSink, layout: Layout, compact: Boolean, select: (ArchiveEntry) -> Boolean): Int {
        val removed = BooleanArray(layout.records.size) { select(layout.entries[it]) }
        val keptRecords = layout.records.filterIndexed { index, _ -> !removed[index] }
        if (!compact) {
            val tail = source.readFullyChecked(layout.directoryStart, source.size - layout.directoryStart)
            try {
                writeDirectory(sink, layout, layout.directoryStart, keptRecords.map { it.raw })
            } catch (error: Throwable) {
                restore(sink, layout.directoryStart, tail, error)
                throw error
            }
        } else {
            val moved = compact(source, sink, layout, keptRecords)
            writeDirectory(sink, layout, moved.first, keptRecords.map { record ->
                val at = moved.second.getValue(record.offset)
                if (at == record.offset) record.raw else record.withOffset(at - layout.prefix)
            })
        }
        return removed.count { it }
    }

    /**
     * Move the members of [kept] down over the space between them, in offset order, and return
     * where the central directory now starts and each old local header offset's new place.
     */
    private fun compact(source: RandomAccessSource, sink: RandomAccessSink, layout: Layout, kept: List<Record>): Pair<Long, Map<Long, Long>> {
        val offsets = layout.records.map { it.offset }.distinct().sorted()
        if (offsets.isEmpty()) return layout.directoryStart to emptyMap()
        val keptAt = HashMap<Long, Record>()
        for (record in kept) keptAt.getOrPut(record.offset) { record }
        val places = HashMap<Long, Long>()
        var write = offsets.first()
        val buffer = ByteArray(COPY_CHUNK)
        for ((index, offset) in offsets.withIndex()) {
            val record = keptAt[offset] ?: continue
            val boundary = if (index + 1 < offsets.size) offsets[index + 1] else layout.directoryStart
            val length = memberEnd(source, record, boundary) - offset
            if (write != offset) {
                var done = 0L
                while (done < length) {
                    val n = minOf(length - done, buffer.size.toLong()).toInt()
                    source.readFullyInto(offset + done, buffer, n)
                    sink.write(write + done, buffer, 0, n)
                    done += n
                }
            }
            places[offset] = write
            write += length
        }
        return write to places
    }

    /**
     * Where the member whose local header is [record]'s ends: after its data and its data
     * descriptor, or at [boundary] (the next member or the directory) when the descriptor
     * cannot be told apart from what follows.
     */
    private fun memberEnd(source: RandomAccessSource, record: Record, boundary: Long): Long {
        val local = source.readFully(record.offset, 30)
        if (readU32Le(local, 0) != ZipFormat.LOC) throw ArchiveFormatException("ZIP: invalid local file header", record.offset)
        if (record.sizedByDescriptor) return boundary
        val dataEnd = record.offset + 30 + readU16Le(local, 26) + readU16Le(local, 28) + record.compressed
        if (dataEnd > boundary) throw ArchiveFormatException("ZIP: member data runs into the next member", record.offset)
        if (record.flags and 0x08 == 0) return dataEnd
        val available = minOf(24L, boundary - dataEnd).toInt()
        val descriptor = source.readFully(dataEnd, available)
        val signed = available >= 4 && readU32Le(descriptor, 0) == ZipFormat.DATA_DESCRIPTOR
        for ((base, width) in listOf(4 to 4, 4 to 8, 0 to 4, 0 to 8)) {
            if (base == 4 && !signed) continue
            if (base + 4 + 2 * width > available) continue
            fun size(at: Int): Long = if (width == 4) readU32Le(descriptor, at) else readI64Le(descriptor, at)
            if (readU32Le(descriptor, base) == record.crc && size(base + 4) == record.compressed && size(base + 4 + width) == record.size) {
                return dataEnd + base + 4 + 2 * width
            }
        }
        return boundary
    }

    private fun writeDirectory(sink: RandomAccessSink, layout: Layout, start: Long, records: List<ByteArray>) {
        val writer = ZipStreamWriter(sink.sinkAt(start), ArchiveWriteOptions.DEFAULT, start - layout.prefix, records)
        writer.finishRaw(layout.comment)
        end(sink, writer.offset + layout.prefix)
    }

    /** Cut [sink] to [size] when the archive shrank; return [size]. */
    private fun end(sink: RandomAccessSink, size: Long): Long {
        if (sink.size > size) sink.truncate(size)
        return size
    }

    /** Put the old directory and end records back after a failed edit, as far as the sink allows. */
    private fun restore(sink: RandomAccessSink, at: Long, tail: ByteArray, error: Throwable) {
        try {
            sink.write(at, tail)
            if (sink.size > at + tail.size) sink.truncate(at + tail.size)
        } catch (again: Throwable) {
            error.addSuppressed(again)
        }
    }

    /** One central directory record, verbatim, with what an edit needs to know of it. */
    private class Record(
        val raw: ByteArray,
        /** The local header's offset in the source. */
        val offset: Long,
        /** Where the stored offset sits in [raw], and its width: 4 in the record, 8 in its ZIP64 field. */
        val offsetAt: Int,
        val offsetWidth: Int,
        val flags: Int,
        val crc: Long,
        val compressed: Long,
        val size: Long,
        val sizedByDescriptor: Boolean,
    ) {
        fun withOffset(stored: Long): ByteArray {
            val copy = raw.copyOf()
            for (i in 0 until offsetWidth) copy[offsetAt + i] = (stored ushr (8 * i)).toByte()
            return copy
        }
    }

    private class Layout(
        val entries: List<ArchiveEntry>,
        val records: List<Record>,
        /** Bytes before the archive that its offsets do not count; 0 when they count from the file's start. */
        val prefix: Long,
        val directoryStart: Long,
        val comment: ByteArray,
    )

    private fun open(source: RandomAccessSource, sink: RandomAccessSink, reading: ArchiveOpenOptions): Layout {
        // A source that does not see the sink's writes (one opened before an earlier edit, such
        // as a FileRandomAccessSource, whose size and cache are fixed at opening) would make
        // this edit from stale bytes and lose the earlier one.
        if (sink.size != source.size) {
            throw IllegalArgumentException("ZipEditor: the sink holds ${sink.size} bytes but the source ${source.size}; both must show the same archive (open the source again after an edit)")
        }
        if (source.size >= 4) {
            val head = readU32Le(source.readFully(0, 4), 0)
            if (head == ZipFormat.DATA_DESCRIPTOR || head == PK00) throw ArchiveUnsupportedException(SPLIT, 0)
        }
        // The reader checks the whole directory and every local header; it is not closed, since
        // closing it would close the caller's source.
        val reader = ZipReader(source, reading.nameDecoder ?: ArchiveNameDecoder.CP437, reading.limits, reading.codecs ?: ZipReader.METHODS)
        val entries = reader.entries()
        val end = ZipEndRecord.find(source) ?: throw ArchiveFormatException("ZIP: no end of central directory record", source.size)
        val tail = end.bytes
        val comment = source.readFully(end.offset + 22, readU16Le(tail, 20))
        val locatorAt = end.offset - 20
        val zip64 = locatorAt >= 0 && readU32Le(source.readFully(locatorAt, 4), 0) == ZipFormat.Z64_LOC
        val prefix: Long
        val directoryStart: Long
        val directorySize: Long
        val directoryEnd: Long
        if (zip64) {
            val locator = source.readFully(locatorAt, 20)
            if (readU32Le(locator, 4) != 0L || readU32Le(locator, 16) != 1L) throw ArchiveUnsupportedException(SPLIT, locatorAt)
            val stored = readI64Le(locator, 8)
            val record = ZipEndRecord.zip64(source, stored, locatorAt)
            val bytes = record.bytes
            if (readI64Le(bytes, 4) != 44L) {
                throw ArchiveUnsupportedException("ZIP: a ZIP64 end record with an extensible data sector (an encrypted central directory) cannot be edited in place", record.offset)
            }
            if (readU32Le(bytes, 16) != 0L || readU32Le(bytes, 20) != 0L) throw ArchiveUnsupportedException(SPLIT, record.offset)
            prefix = record.offset - stored
            directorySize = readI64Le(bytes, 40)
            directoryStart = readI64Le(bytes, 48) + prefix
            directoryEnd = record.offset
        } else {
            if (readU16Le(tail, 4) != 0 || readU16Le(tail, 6) != 0) throw ArchiveUnsupportedException(SPLIT, end.offset)
            directorySize = readU32Le(tail, 12)
            val stored = readU32Le(tail, 16)
            directoryStart = ZipEndRecord.classicDirectory(source, stored, directorySize, end.offset)
            prefix = directoryStart - stored
            directoryEnd = end.offset
        }
        if (directoryStart < 0 || directorySize < 0 || directoryStart > directoryEnd - directorySize) {
            throw ArchiveFormatException("ZIP: central directory overlaps end records", directoryStart)
        }
        val cd = source.readFullyChecked(directoryStart, directorySize)
        val records = ArrayList<Record>(entries.size)
        var p = 0
        while (p < cd.size) {
            if (cd.size - p >= 4 && readU32Le(cd, p) == ZipFormat.CEN_SIGNATURE) break // dropped: it signs the old directory
            if (cd.size - p < 46 || readU32Le(cd, p) != ZipFormat.CEN) throw ArchiveFormatException("ZIP: invalid central directory signature", directoryStart + p)
            val flags = readU16Le(cd, p + 8)
            if (flags and 0x2000 != 0) {
                throw ArchiveUnsupportedException("ZIP: a central directory with masked local headers (bit 13) cannot be edited in place", directoryStart + p)
            }
            val nameLength = readU16Le(cd, p + 28)
            val extraLength = readU16Le(cd, p + 30)
            val length = 46 + nameLength + extraLength + readU16Le(cd, p + 32)
            if (length > cd.size - p) throw ArchiveFormatException("ZIP: central directory fields exceed record", directoryStart + p)
            val crc = readU32Le(cd, p + 16)
            var compressed = readU32Le(cd, p + 20)
            var size = readU32Le(cd, p + 24)
            var offset = readU32Le(cd, p + 42)
            var offsetAt = 42
            var offsetWidth = 4
            if (size == MAX_32 || compressed == MAX_32 || offset == MAX_32) {
                // The ZIP64 field holds the values whose classic fields are full, in this order.
                var e = p + 46 + nameLength
                val extraEnd = e + extraLength
                var found = false
                while (!found && extraEnd - e >= 4) {
                    val id = readU16Le(cd, e)
                    val fieldSize = readU16Le(cd, e + 2)
                    if (id == 0x0001) {
                        found = true
                        var at = e + 4
                        val stop = minOf(extraEnd, at + fieldSize)
                        fun next(): Long {
                            if (stop - at < 8) throw ArchiveFormatException("ZIP: truncated ZIP64 entry fields", directoryStart + at)
                            return readI64Le(cd, at).also { at += 8 }
                        }
                        if (size == MAX_32) size = next()
                        if (compressed == MAX_32) compressed = next()
                        if (offset == MAX_32) {
                            offsetAt = at - p
                            offsetWidth = 8
                            offset = next()
                        }
                    }
                    e += 4 + fieldSize
                }
                if (!found) throw ArchiveFormatException("ZIP: missing required ZIP64 extra field", directoryStart + p)
            }
            records += Record(
                cd.copyOfRange(p, p + length), offset + prefix, offsetAt, offsetWidth, flags, crc, compressed, size,
                flags and 0x08 != 0 && crc == 0L && compressed == 0L && size == 0L,
            )
            p += length
        }
        if (records.size != entries.size) {
            throw ArchiveFormatException("ZIP: the central directory holds ${records.size} records, the listing ${entries.size}", directoryStart)
        }
        return Layout(entries, records, prefix, directoryStart, comment)
    }
}
