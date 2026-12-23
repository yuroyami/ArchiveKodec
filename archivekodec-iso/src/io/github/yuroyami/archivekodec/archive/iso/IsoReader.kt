package io.github.yuroyami.archivekodec.archive.iso

import kotlin.jvm.JvmStatic
import kotlin.jvm.JvmOverloads
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.archive.copyRangeTo
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le

/**
 * ISO 9660 (ECMA-119) and UDF (ECMA-167, OSTA UDF 1.02 to 2.60) reader, as used by `.iso`
 * images, DVDs and Blu-ray discs. The volume descriptors start at byte 32768.
 *
 * Trees are chosen in this order: Rock Ridge, UDF, Joliet, plain ISO 9660. An image with a
 * UDF volume and no Rock Ridge is listed from its UDF tree, as 7-Zip and Windows list it:
 * Windows, DVD-Video and Blu-ray images keep their full Unicode names and large files there,
 * while their ISO 9660 tree may be a stub. Rock Ridge wins on a bridge image that has it,
 * because only POSIX tools write it, and their UDF trees lose what it keeps (genisoimage
 * mangles non-ASCII UDF names and leaves symbolic links out). Use [iso9660] to ignore
 * UDF. UDF reads file entries and extended file entries; short, long and extended
 * allocation descriptors, with continuation extents; data embedded in the entry; unrecorded
 * extents as zeros; physical, sparable, virtual (VAT) and metadata (UDF 2.50 and later)
 * partitions; symbolic links, permissions, owners and times. Named streams are not listed.
 *
 * The ISO 9660 trees:
 *
 * - **Rock Ridge** (SUSP entries in the primary tree): POSIX names, modes (as
 *   [ArchiveEntry.unixMode]), modification times and symbolic links, with continuation
 *   areas and relocated deep directories followed. Files compressed with zisofs (a `ZF`
 *   or `Z2` entry, zisofs version 1 or 2 with zlib) are listed with their uncompressed size
 *   and read decompressed, as the Linux kernel and xorriso read them.
 * - **Joliet** (a supplementary descriptor): UTF-16 names.
 * - Otherwise the plain ISO 9660 identifiers, without their `;1` version suffix.
 *
 * Directories are listed with a trailing slash before their contents. A symbolic link is
 * listed with its link mode and reads as its target text. Files recorded in several extents
 * are joined. An interleaved file (ECMA-119 9.1.6 and 9.1.7) is read from its file units,
 * skipping the interleave gaps between them. Names are decoded with
 * [nameDecoder] (UTF-8 by default), except Joliet's, which are always UTF-16, and UDF's,
 * which are always OSTA CS0. Hidden files are listed; associated files are not. [limits] caps
 * the listing count and the memory a zisofs block or a UDF directory may take, and supplies
 * the default policy for each read.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class IsoReader private constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
    /** List the UDF tree of an image that has one and no Rock Ridge; false lists the ISO 9660 tree of a bridge image. */
    private val udf: Boolean,
) : ArchiveReader {
    public constructor(source: RandomAccessSource, options: ArchiveOpenOptions) : this(source, options, true)

    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8

    private class Directory(val entries: List<ArchiveEntry>, val items: List<Item>)

    private enum class Names { ROCK_RIDGE, JOLIET, PLAIN }

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "IsoReader(source=$ownedSource)"

    override val format: ArchiveFormat = ArchiveFormat.ISO9660

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    private fun directory(): Directory = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ISO 9660")
        val item = directory.items[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            when {
                listed.isDirectory -> ByteArray(0)
                item.target != null -> item.target.copyOf()
                else -> {
                    check(listed, item, limits, array = true)
                    val out = ByteArray(listed.size.toInt())
                    var at = 0
                    emit(listed, item, limits) { bytes, offset, length ->
                        if (length > out.size - at) throw ArchiveFormatException("ISO 9660: data runs past the listed size ${listed.size}", listed.dataOffset)
                        bytes.copyInto(out, at, offset, offset + length)
                        at += length
                    }
                    if (at != out.size) throw ArchiveFormatException("ISO 9660: data ends after $at of ${listed.size} bytes", listed.dataOffset)
                    out
                }
            }
        }
    }

    /** Stream the file's data to [sink] in pieces of at most a MiB, or a zisofs block. */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ISO 9660")
        val item = directory.items[listed.slotIn(this)]
        if (listed.isDirectory || item.target != null) return super.read(listed, sink, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            check(listed, item, limits, array = false)
            var total = 0L
            emit(listed, item, limits) { bytes, offset, length ->
                total += length
                if (total > listed.size) throw ArchiveFormatException("ISO 9660: data runs past the listed size ${listed.size}", listed.dataOffset)
                sink.write(bytes, offset, length)
            }
            if (total != listed.size) throw ArchiveFormatException("ISO 9660: data ends after $total of ${listed.size} bytes", listed.dataOffset)
            total
        }
    }

    /** The checks every read makes before any output: limits, support and the stored ranges. */
    private fun check(listed: ArchiveEntry, item: Item, limits: ArchiveLimits, array: Boolean) {
        limits.checkOutputSize(listed.size)
        limits.checkRatio(listed.compressedSize, listed.size)
        item.unsupported?.let { throw ArchiveUnsupportedException(it, listed.dataOffset, listed.name) }
        if (array) requireByteArraySize(listed.size, listed.dataOffset)
        // Every extent must lie inside the image before any output is allocated. An empty
        // extent holds no bytes, so where it claims to start does not matter: mkisofs and
        // libarchive give empty files an arbitrary or zero location.
        val extents = stored(item)
        for (i in extents.indices step 2) {
            if (extents[i] >= 0 && extents[i + 1] > 0) source.requireRange(extents[i], extents[i + 1])
        }
    }

    /**
     * The file's stored bytes as (offset, length) pairs: [Item.extents], with each interleaved
     * extent cut into its file units of `unit` blocks, each followed by a gap of `gap` blocks.
     * Called after the output size was checked, so the pieces are bounded by the file's size.
     */
    private fun stored(item: Item): LongArray {
        val interleave = item.interleave ?: return item.extents
        val extents = item.extents
        val out = ArrayList<Long>()
        for (i in extents.indices step 2) {
            val unit = interleave[i]
            val gap = interleave[i + 1]
            var at = extents[i]
            var left = extents[i + 1]
            if (gap == 0 || left == 0L) {
                out.add(at); out.add(left)
                continue
            }
            if (unit == 0) fail("interleaved file has a file unit size of 0", at)
            val unitBytes = unit.toLong() * blockSize
            val stride = (unit + gap).toLong() * blockSize
            while (left > 0) {
                val n = minOf(left, unitBytes)
                out.add(at); out.add(n)
                at += stride
                left -= n
            }
        }
        return out.toLongArray()
    }

    /** Pass the file's bytes to [out] in order: stored, embedded, zero runs or zisofs blocks. */
    private fun emit(listed: ArchiveEntry, item: Item, limits: ArchiveLimits, out: ByteSink) {
        val zisofs = item.zisofs
        if (zisofs != null) {
            Zisofs.decode(zisofs, Stored(source, stored(item)), listed.size, limits, out)
            return
        }
        item.embedded?.let { if (it.isNotEmpty()) out.write(it, 0, it.size); return }
        var buffer: ByteArray? = null
        val extents = stored(item)
        for (i in extents.indices step 2) {
            val length = extents[i + 1]
            if (length == 0L) continue
            val piece = buffer ?: ByteArray(minOf(listed.size, 1L shl 20).coerceAtLeast(1).toInt()).also { buffer = it }
            if (extents[i] < 0) {
                piece.fill(0)
                var left = length
                while (left > 0) {
                    val n = minOf(left, piece.size.toLong()).toInt()
                    out.write(piece, 0, n)
                    left -= n
                }
            } else {
                source.copyRangeTo(extents[i], length, out, piece)
            }
        }
    }

    // ---- Parsing ----

    private var blockSize = 2048
    private var names = Names.PLAIN
    private val entries = ArrayList<ArchiveEntry>()
    private val items = ArrayList<Item>()
    private val visited = HashSet<Long>()
    /** Path characters and directory bytes the listing holds, charged to maxDecoderMemory. */
    private var retained = 0L

    private fun charge(bytes: Long) {
        retained += bytes
        if (retained > limits.maxDecoderMemory) {
            throw DecompressionBombException("ISO 9660: the listing's paths and directories exceed the decoder memory limit ${limits.maxDecoderMemory} B")
        }
    }

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("ISO 9660: $message", offset)

    private fun parse(): Directory {
        // A failed parse may be retried: start from nothing every time.
        entries.clear()
        items.clear()
        retained = 0
        visited.clear()
        val size = source.size
        if (size < SYSTEM_AREA + SECTOR) fail("image is smaller than its system area and first descriptor", 0)
        // A UDF-only image has no CD001 descriptor at sector 16.
        if (!hasStandardId(source.readFully(SYSTEM_AREA.toLong(), 6), 1)) {
            if (udf) Udf.open(source, limits)?.let { return udfDirectory(it) }
            fail("volume descriptor 16 lacks CD001", SYSTEM_AREA + 1L)
        }
        var primary: ByteArray? = null
        var joliet: ByteArray? = null
        var sector = 16L
        while (true) {
            val offset = sector * SECTOR
            if (offset + SECTOR > size) fail("volume descriptors run past the end of the image", offset)
            val descriptor = source.readFully(offset, SECTOR)
            if (!hasStandardId(descriptor, 1)) fail("volume descriptor $sector lacks CD001", offset + 1)
            when (descriptor[0].toInt() and 0xFF) {
                1 -> if (primary == null) primary = descriptor
                2 -> if (isJoliet(descriptor)) joliet = descriptor
                255 -> break
            }
            if (++sector > 16L + MAX_DESCRIPTORS) fail("no volume descriptor set terminator", offset)
        }
        val pvd = primary ?: fail("no primary volume descriptor", SYSTEM_AREA.toLong())
        blockSize = readU16Le(pvd, 128)
        if (blockSize !in listOf(512, 1024, 2048)) throw ArchiveUnsupportedException("ISO 9660: logical block size $blockSize is not supported", SYSTEM_AREA + 128L)

        val (rootExtent, rootLength) = rootOf(pvd)
        val rockRidge = hasRockRidge(rootExtent, rootLength)
        // A bridge image lists its UDF tree, unless it has Rock Ridge: only POSIX tools write
        // Rock Ridge, and their UDF trees lose names and links that Rock Ridge keeps.
        if (udf && !rockRidge) Udf.open(source, limits)?.let { return udfDirectory(it) }
        names = when {
            rockRidge -> Names.ROCK_RIDGE
            joliet != null -> Names.JOLIET
            else -> Names.PLAIN
        }
        val (extent, length) = if (names == Names.JOLIET) rootOf(joliet!!) else rootExtent to rootLength
        walk(extent, length, "", if (names == Names.JOLIET) null else ByteArray(0))
        val directory = Directory(entries.issuedBy(this, options), items.toList())
        entries.clear()
        items.clear()
        visited.clear()
        return directory
    }

    private fun udfDirectory(volume: Udf): Directory {
        val (listed, data) = volume.list()
        return Directory(listed.issuedBy(this, options), data)
    }

    private fun rootOf(descriptor: ByteArray): Pair<Long, Long> =
        readU32Le(descriptor, 156 + 2) * blockSize to readU32Le(descriptor, 156 + 10)

    private fun isJoliet(descriptor: ByteArray): Boolean {
        val escape = descriptor.copyOfRange(88, 91)
        return escape[0] == '%'.code.toByte() && escape[1] == '/'.code.toByte() &&
            (escape[2] == '@'.code.toByte() || escape[2] == 'C'.code.toByte() || escape[2] == 'E'.code.toByte())
    }

    /** Rock Ridge announces itself with a SUSP "SP" entry in the root's "." record. */
    private fun hasRockRidge(extent: Long, length: Long): Boolean {
        if (length < 34 || extent + 34 > source.size) return false
        val record = source.readFully(extent, minOf(length, blockSize.toLong()).toInt())
        val recordLength = record[0].toInt() and 0xFF
        if (recordLength < 34 || recordLength > record.size) return false
        val nameLength = record[32].toInt() and 0xFF
        val sua = 33 + nameLength + (if (nameLength % 2 == 0) 1 else 0)
        return recordLength - sua >= 7 && record[sua] == 'S'.code.toByte() && record[sua + 1] == 'P'.code.toByte() &&
            (record[sua + 4].toInt() and 0xFF) == 0xBE && (record[sua + 5].toInt() and 0xFF) == 0xEF
    }

    private fun readDirectory(extent: Long, length: Long): ByteArray {
        if (length > Int.MAX_VALUE || extent < 0 || extent + length > source.size) fail("directory extent lies outside the image", extent)
        // Each ancestor's directory stays held while its children are walked.
        charge(length)
        return source.readFully(extent, length.toInt())
    }

    private class Record(
        val extent: Long, val length: Long, val flags: Int, val unit: Int, val gap: Int,
        val identifier: ByteArray, val modified: Long?, val sua: ByteArray,
    )

    /**
     * A directory whose records are being listed. [prefixBytes] is [prefix] as the image stores it,
     * or null for Joliet, whose names are UTF-16.
     */
    private class OpenDirectory(
        val extent: Long, val length: Long, val prefix: String, val prefixBytes: ByteArray?, val records: List<Record>,
    ) {
        var next = 0
    }

    /** List a tree, each directory's children right after it. A loop: Windows gives a thread 1 MiB of stack. */
    private fun walk(extent: Long, length: Long, prefix: String, prefixBytes: ByteArray?) {
        val open = arrayListOf(openDirectory(extent, length, prefix, prefixBytes, 0))
        while (open.isNotEmpty()) {
            val directory = open.last()
            if (directory.next == directory.records.size) {
                open.removeAt(open.size - 1)
                retained -= directory.length // held only while its children are walked
            } else {
                listNext(directory, open.size)?.let { open.add(it) }
            }
        }
    }

    private fun openDirectory(extent: Long, length: Long, prefix: String, prefixBytes: ByteArray?, depth: Int): OpenDirectory {
        if (depth > MAX_DEPTH) fail("directories nest more than $MAX_DEPTH deep", extent)
        if (!visited.add(extent)) fail("directory at $extent is reached twice", extent)
        val data = readDirectory(extent, length)
        val records = ArrayList<Record>()
        var p = 0
        while (p < data.size) {
            val recordLength = data[p].toInt() and 0xFF
            if (recordLength == 0) {
                p = (p / blockSize + 1) * blockSize
                continue
            }
            if (recordLength < 34 || p + recordLength > data.size) fail("malformed directory record", extent + p)
            val nameLength = data[p + 32].toInt() and 0xFF
            if (33 + nameLength > recordLength) fail("directory record name overruns its record", extent + p)
            val suaStart = 33 + nameLength + (if (nameLength % 2 == 0) 1 else 0)
            records.add(Record(
                // The extended attribute blocks, when there are any, stand before the data.
                extent = (readU32Le(data, p + 2) + (data[p + 1].toInt() and 0xFF)) * blockSize,
                length = readU32Le(data, p + 10),
                flags = data[p + 25].toInt() and 0xFF,
                unit = data[p + 26].toInt() and 0xFF,
                gap = data[p + 27].toInt() and 0xFF,
                identifier = data.copyOfRange(p + 33, p + 33 + nameLength),
                modified = recordingTime(data, p + 18),
                sua = if (suaStart < recordLength) data.copyOfRange(p + suaStart, p + recordLength) else ByteArray(0),
            ))
            p += recordLength
        }
        return OpenDirectory(extent, length, prefix, prefixBytes, records)
    }

    /** List the next record of [directory]; the directory it names, [depth] levels deep, when it is one. */
    private fun listNext(directory: OpenDirectory, depth: Int): OpenDirectory? {
        val records = directory.records
        val prefix = directory.prefix
        val prefixBytes = directory.prefixBytes
        var i = directory.next++
        val record = records[i]
        val id = record.identifier
        if (id.size == 1 && (id[0].toInt() == 0 || id[0].toInt() == 1)) return null // "." and ".."
        // A multi-extent file continues in the records that follow while bit 7 is set.
        val extents = arrayListOf(record.extent, record.length)
        val interleave = arrayListOf(record.unit, record.gap)
        var last = record
        while (last.flags and 0x80 != 0 && i + 1 < records.size) {
            last = records[++i]
            extents.add(last.extent); extents.add(last.length)
            interleave.add(last.unit); interleave.add(last.gap)
        }
        directory.next = i + 1
        if (record.flags and 0x04 != 0) return null // associated file
        val rock = if (names == Names.ROCK_RIDGE) RockRidge.parse(record.sua) { block, offset, size -> continuation(block, offset, size) } else null
        if (rock?.relocated == true) return null // shown where its "CL" entry points
        val storedName = if (names == Names.JOLIET) null else rock?.name ?: plainNameBytes(id, record.flags and 0x02 != 0)
        val name = if (storedName == null) jolietName(id, record.flags and 0x02 != 0) else nameDecoder.decodeStoredName(storedName, directory.extent)
        if (name.isEmpty() || name == "." || name == "..") return null
        val childLink = rock?.childLink
        val isDirectory = record.flags and 0x02 != 0 || childLink != null
        charge(4L * (prefix.length + name.length) + (prefixBytes?.size ?: 0) + (storedName?.size ?: 0))
        val path = prefix + name
        val pathBytes = if (prefixBytes == null || storedName == null) null else prefixBytes + storedName
        limits.checkEntryCount(entries.size + 1)
        val total = (0 until extents.size step 2).sumOf { extents[it + 1] }
        val target = rock?.symlinkTarget
        // A zisofs file is listed with the size it decompresses to; ZF and Z2 only mark files.
        val zisofs = rock?.zisofs?.takeIf { !isDirectory && target == null }
        val size = zisofs?.size ?: total
        val entry = ArchiveEntry(if (isDirectory) "$path/" else path, if (isDirectory) 0 else target?.size?.toLong() ?: size, isDirectory) {
            lastModifiedEpochSeconds = rock?.modified ?: record.modified
            compressedSize = if (isDirectory) 0 else target?.size?.toLong() ?: total
            if (zisofs != null) codec = CodecId.ZLIB
            unixMode = rock?.mode
            rock?.created?.let { created = ArchiveTime(it) }
            rock?.accessed?.let { lastAccessed = ArchiveTime(it) }
            rock?.attributesChanged?.let { statusChanged = ArchiveTime(it) }
            uid = rock?.uid
            gid = rock?.gid
            val type = rock?.mode?.and(0xF000)
            if (type == 0x2000 || type == 0x6000) {
                deviceMajor = rock.deviceMajor
                deviceMinor = rock.deviceMinor
            }
            if (target != null) {
                isSymbolicLink = true
                linkTarget = nameDecoder.decodeStoredName(target, directory.extent)
            }
        }.locatedAt(record.extent)
        pathBytes?.let { entry.withNameBytes(if (isDirectory) it + '/'.code.toByte() else it) }
        entries.add(entry)
        val interleaved = (1 until interleave.size step 2).any { interleave[it] != 0 }
        items.add(Item(extents.toLongArray(), target, if (interleaved) interleave.toIntArray() else null, zisofs = zisofs, unsupported = zisofs?.unsupported))
        if (!isDirectory || target != null) return null
        val childBytes = pathBytes?.plus('/'.code.toByte())
        if (childLink == null) return openDirectory(record.extent, record.length, "$path/", childBytes, depth)
        val relocated = childLink * blockSize
        return openDirectory(relocated, dotLength(relocated), "$path/", childBytes, depth)
    }

    /** The data length a directory's "." record gives itself. */
    private fun dotLength(extent: Long): Long {
        if (extent + 34 > source.size) fail("relocated directory lies outside the image", extent)
        return readU32Le(source.readFully(extent, 34), 10)
    }

    private fun continuation(block: Long, offset: Long, size: Long): ByteArray {
        val start = block * blockSize + offset
        if (size > blockSize || start < 0 || start + size > source.size) fail("Rock Ridge continuation area lies outside the image", start)
        return source.readFully(start, size.toInt())
    }

    private fun jolietName(id: ByteArray, directory: Boolean): String {
        val text = CharArray(id.size / 2) { (((id[2 * it].toInt() and 0xFF) shl 8) or (id[2 * it + 1].toInt() and 0xFF)).toChar() }.concatToString()
        return if (directory) text else text.substringBefore(';')
    }

    /** The identifier of a file without its version and the dot of an empty extension. */
    private fun plainNameBytes(id: ByteArray, directory: Boolean): ByteArray {
        if (directory) return id
        var end = id.indexOf(';'.code.toByte()).let { if (it < 0) id.size else it }
        if (end > 0 && id[end - 1] == '.'.code.toByte()) end--
        return id.copyOf(end)
    }

    public companion object {
        /** Read the ISO 9660 tree of a bridge image that also has a UDF one, which the constructor would list. */
        @JvmStatic
        @JvmOverloads
        public fun iso9660(source: RandomAccessSource, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT): IsoReader =
            IsoReader(source, options, false)

        /**
         * ISO 9660's descriptor: `CD001` in the first volume descriptor, at byte 32769, or the
         * `BEA01` a UDF-only image has there. It is read only when the first 512 bytes are zeros
         * or end in a boot signature, as a system area does, unless the header given already
         * reaches it.
         */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.ISO9660, { header, source ->
            header.size >= SIGNATURE + 5 && hasVolumeId(header, SIGNATURE) || header.size == 512 &&
                (header.all { it.toInt() == 0 } || (header[510] == 0x55.toByte() && header[511] == 0xAA.toByte())) &&
                source.size >= SIGNATURE + 5 && hasVolumeId(source.readFully(SIGNATURE.toLong(), 5), 0)
        }) { source, options -> IsoReader(source, options) }

        /** "CD001", or the "BEA01" that opens the volume recognition sequence of a UDF-only image. */
        private fun hasVolumeId(bytes: ByteArray, at: Int): Boolean = hasStandardId(bytes, at) ||
            bytes[at] == 'B'.code.toByte() && bytes[at + 1] == 'E'.code.toByte() && bytes[at + 2] == 'A'.code.toByte() &&
            bytes[at + 3] == '0'.code.toByte() && bytes[at + 4] == '1'.code.toByte()

        /** The first volume descriptor's "CD001", 32769 bytes in. */
        private const val SIGNATURE = 32769
        private const val SECTOR = 2048
        private const val SYSTEM_AREA = 16 * SECTOR
        private const val MAX_DESCRIPTORS = 256
        private const val MAX_DEPTH = 255

        private fun hasStandardId(bytes: ByteArray, at: Int): Boolean =
            bytes[at] == 'C'.code.toByte() && bytes[at + 1] == 'D'.code.toByte() && bytes[at + 2] == '0'.code.toByte() &&
                bytes[at + 3] == '0'.code.toByte() && bytes[at + 4] == '1'.code.toByte()

        /** A directory record's 7-byte recording time, or null when it is all zero. */
        private fun recordingTime(bytes: ByteArray, at: Int): Long? {
            if ((0 until 6).all { bytes[at + it].toInt() == 0 }) return null
            return isoTime(
                1900 + (bytes[at].toInt() and 0xFF), bytes[at + 1].toInt() and 0xFF, bytes[at + 2].toInt() and 0xFF,
                bytes[at + 3].toInt() and 0xFF, bytes[at + 4].toInt() and 0xFF, bytes[at + 5].toInt() and 0xFF, bytes[at + 6].toInt(),
            )
        }
    }
}

/** UTC epoch seconds of an ISO 9660 date; [offset] is the zone in 15-minute steps east of UTC. */
internal fun isoTime(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int, offset: Int): Long? {
    if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 60) return null
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    val days = era * 146_097L + doe - 719_468
    return days * 86_400 + hour * 3600 + minute * 60 + second - offset * 900L
}

/** The Rock Ridge facts of one directory record, from its SUSP entries. */
internal class RockRidge private constructor() {
    /** The stored bytes: a name may be split in the middle of a character. */
    var name: ByteArray? = null
    var mode: Int? = null
    var modified: Long? = null
    var created: Long? = null
    var accessed: Long? = null
    var attributesChanged: Long? = null
    var uid: Long? = null
    var gid: Long? = null
    var deviceMajor: Long? = null
    var deviceMinor: Long? = null
    var symlinkTarget: ByteArray? = null
    var childLink: Long? = null
    var relocated = false
    var zisofs: ZisofsInfo? = null

    companion object {
        private const val MAX_CONTINUATIONS = 32

        /** The longest NM name or SL target read, in bytes; Linux takes 255 and 4095. */
        internal const val MAX_TEXT = 4096

        /** Parse [area], following "CE" continuation areas that [read] fetches (block, offset, length). */
        fun parse(area: ByteArray, read: (Long, Long, Long) -> ByteArray): RockRidge {
            val result = RockRidge()
            val name = ByteArrayBuilder(64)
            var hasName = false
            val link = ByteArrayBuilder(16)
            val slash = '/'.code.toByte()
            val dot = '.'.code.toByte()
            var linkComponentOpen = false
            var hasLink = false
            var pending: ByteArray? = area
            var hops = 0
            val areas = HashSet<Pair<Long, Long>>()
            while (pending != null) {
                val data: ByteArray = pending
                pending = null
                var p = 0
                while (data.size - p >= 4) {
                    val signature = "${data[p].toInt().toChar()}${data[p + 1].toInt().toChar()}"
                    val length = data[p + 2].toInt() and 0xFF
                    if (length < 4 || p + length > data.size) break
                    when (signature) {
                        "NM" -> if (length >= 5) {
                            val flags = data[p + 4].toInt()
                            if (flags and 0x06 == 0) {
                                name.append(data, p + 5, length - 5)
                                if (name.size > MAX_TEXT) throw ArchiveFormatException("ISO 9660: a Rock Ridge name is longer than $MAX_TEXT bytes")
                                hasName = true
                            }
                        }
                        // Both-endian fields: mode, link count, uid, gid; the little-endian half comes first.
                        "PX" -> if (length >= 12) {
                            result.mode = readU32Le(data, p + 4).toInt()
                            if (length >= 36) {
                                result.uid = readU32Le(data, p + 20)
                                result.gid = readU32Le(data, p + 28)
                            }
                        }
                        // Device number high and low words; a zero high word holds an old 8:8 number, as Linux reads it.
                        "PN" -> if (length >= 20) {
                            val high = readU32Le(data, p + 4)
                            val low = readU32Le(data, p + 12)
                            if (high == 0L) {
                                result.deviceMajor = (low ushr 8) and 0xFF
                                result.deviceMinor = low and 0xFF
                            } else {
                                result.deviceMajor = high
                                result.deviceMinor = low
                            }
                        }
                        "SL" -> if (length >= 5) {
                            hasLink = true
                            var c = p + 5
                            while (c + 2 <= p + length) {
                                val flags = data[c].toInt() and 0xFF
                                val size = data[c + 1].toInt() and 0xFF
                                if (c + 2 + size > p + length) break
                                if (!linkComponentOpen && link.size > 0 && link.last() != slash) link.append(slash)
                                when {
                                    flags and 0x02 != 0 -> link.append(dot)
                                    flags and 0x04 != 0 -> { link.append(dot); link.append(dot) }
                                    flags and 0x08 != 0 -> link.append(slash)
                                    else -> link.append(data, c + 2, size)
                                }
                                if (link.size > MAX_TEXT) throw ArchiveFormatException("ISO 9660: a Rock Ridge link target is longer than $MAX_TEXT bytes")
                                linkComponentOpen = flags and 0x01 != 0
                                c += 2 + size
                            }
                        }
                        "TF" -> if (length >= 5) {
                            val flags = data[p + 4].toInt() and 0xFF
                            val long = flags and 0x80 != 0
                            val width = if (long) 17 else 7
                            // Stamps appear in the order creation, modify, access, attributes, each when flagged.
                            var at = p + 5
                            for (bit in 0 until 4) {
                                if (flags and (1 shl bit) == 0) continue
                                if (at + width > p + length) break
                                val time = stamp(data, at, long)
                                when (bit) {
                                    0 -> result.created = time
                                    1 -> result.modified = time
                                    2 -> result.accessed = time
                                    else -> result.attributesChanged = time
                                }
                                at += width
                            }
                        }
                        // zisofs: algorithm, header size in words, log2 of the block size, then the
                        // uncompressed size, both-endian in version 1 and 64-bit little-endian in version 2.
                        // xorriso writes "Z2" for version 2 when old kernels must not see it.
                        "ZF", "Z2" -> if (length >= 16) {
                            val version = data[p + 3].toInt() and 0xFF
                            val algorithm = "${(data[p + 4].toInt() and 0xFF).toChar()}${(data[p + 5].toInt() and 0xFF).toChar()}"
                            val headerWords = data[p + 6].toInt() and 0xFF
                            val log2 = data[p + 7].toInt() and 0xFF
                            val size = if (version == 1) readU32Le(data, p + 8) else readU32Le(data, p + 8) or (readU32Le(data, p + 12) shl 32)
                            if (size < 0) throw ArchiveFormatException("ISO 9660: zisofs size $size is negative")
                            if (version == 1 || version == 2) result.zisofs = ZisofsInfo(version, algorithm, headerWords, log2, size)
                        }
                        "CL" -> if (length >= 12) result.childLink = readU32Le(data, p + 4)
                        "RE" -> result.relocated = true
                        "CE" -> if (length >= 28) {
                            val block = readU32Le(data, p + 4)
                            val offset = readU32Le(data, p + 12)
                            // A continuation area read twice is a loop; past the limit, the text would come back cut short.
                            if (!areas.add(block to offset)) throw ArchiveFormatException("ISO 9660: a Rock Ridge continuation area is read twice")
                            if (hops++ >= MAX_CONTINUATIONS) throw ArchiveFormatException("ISO 9660: more than $MAX_CONTINUATIONS Rock Ridge continuation areas")
                            pending = read(block, offset, readU32Le(data, p + 20))
                        }
                        "ST" -> break
                    }
                    p += length
                }
            }
            if (hasName) result.name = name.toByteArray()
            if (hasLink) result.symlinkTarget = link.toByteArray()
            return result
        }

        private fun stamp(data: ByteArray, at: Int, long: Boolean): Long? {
            if (!long) {
                if ((0 until 6).all { data[at + it].toInt() == 0 }) return null
                return isoTime(1900 + (data[at].toInt() and 0xFF), data[at + 1].toInt() and 0xFF, data[at + 2].toInt() and 0xFF,
                    data[at + 3].toInt() and 0xFF, data[at + 4].toInt() and 0xFF, data[at + 5].toInt() and 0xFF, data[at + 6].toInt())
            }
            val digits = data.copyOfRange(at, at + 16).decodeToString()
            if (digits.any { it !in '0'..'9' } || digits.all { it == '0' }) return null
            fun field(from: Int, to: Int) = digits.substring(from, to).toInt()
            return isoTime(field(0, 4), field(4, 6), field(6, 8), field(8, 10), field(10, 12), field(12, 14), data[at + 16].toInt())
        }
    }
}

/**
 * Where a listed member's bytes are: [extents] as (offset, length) pairs, an offset of -1 being
 * a run of zeros; or [embedded] bytes; or a link [target]. A [zisofs] file's extents hold its
 * compressed form. [unsupported] names why a read is refused.
 */
internal class Item(
    val extents: LongArray,
    val target: ByteArray?,
    /** For an interleaved file, each extent's file unit size and gap in blocks; null otherwise. */
    val interleave: IntArray?,
    val embedded: ByteArray? = null,
    val zisofs: ZisofsInfo? = null,
    val unsupported: String? = null,
)
