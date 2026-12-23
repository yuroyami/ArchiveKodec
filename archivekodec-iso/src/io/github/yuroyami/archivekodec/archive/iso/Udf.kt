package io.github.yuroyami.archivekodec.archive.iso

import io.github.yuroyami.archivekodec.archive.ExtentIndex
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyInto
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le

/**
 * A UDF volume (ECMA-167 3rd edition, OSTA UDF 1.02 to 2.60), listed for [IsoReader]: the
 * volume recognition sequence at byte 32768, an anchor at sector 256 (or the last sector, or
 * 256 before it), the volume descriptor sequence, the logical volume's partition maps and the
 * file set descriptor, whose root directory is walked.
 *
 * Partition maps: physical (type 1); sparable, with its sparing table; virtual, through the
 * virtual allocation table in the last sectors of the image (UDF 1.50 and 2.00 layouts); and
 * metadata (UDF 2.50), through the metadata file or its mirror. Written from ECMA-167 and the
 * OSTA UDF 2.60 specification; the search for the VAT follows the Linux kernel's description
 * of where writers put it.
 */
internal class Udf private constructor(
    private val source: RandomAccessSource,
    private val limits: ArchiveLimits,
    private val blockSize: Int,
    private val anchor: ByteArray,
) {
    private val entries = ArrayList<ArchiveEntry>()
    private val items = ArrayList<Item>()
    private val visited = HashSet<Long>()

    /** Bytes the listing holds at once: ancestor directories being walked and each file's extents. */
    private var held = 0L
    private val extentCache = HashMap<Long, Pair<LongArray, Long>>()

    private fun hold(bytes: Long, offset: Long?) {
        held += bytes
        if (held > limits.maxDecoderMemory) {
            throw DecompressionBombException("UDF: the listing holds more than the decoder memory limit ${limits.maxDecoderMemory} B", offset, null, null)
        }
    }
    private lateinit var maps: List<PartitionMap>

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("UDF: $message", offset)

    private fun unsupported(message: String, offset: Long? = null): Nothing = throw ArchiveUnsupportedException("UDF: $message", offset)

    /** Fail before [bytes] of a structure are held when they pass the decoder memory limit. */
    private fun declare(bytes: Long, what: String, offset: Long?) {
        if (bytes > limits.maxDecoderMemory || bytes > Int.MAX_VALUE) {
            throw DecompressionBombException("UDF: $what of $bytes B is above the decoder memory limit ${limits.maxDecoderMemory} B", offset, null, null)
        }
    }

    private fun readSector(sector: Long): ByteArray {
        val offset = sector * blockSize
        if (sector < 0 || offset < 0 || offset + blockSize > source.size) fail("sector $sector lies outside the image", offset.coerceAtLeast(0))
        return source.readFully(offset, blockSize)
    }

    // ---- Partitions ----

    /** A partition map: logical blocks of the partition to sectors of the image. */
    private abstract inner class PartitionMap(val number: Int) {
        /** The sector of logical block [block]. */
        abstract fun sector(block: Long): Long

        /** Pass the image runs of [bytes] starting at logical block [block] to [run] (offset, length). */
        open fun runs(block: Long, bytes: Long, run: (Long, Long) -> Unit): Unit = blockRuns(block, bytes, run)

        /** Map block by block, joining blocks that are adjacent in the image. */
        fun blockRuns(block: Long, bytes: Long, run: (Long, Long) -> Unit) {
            var left = bytes
            var b = block
            var start = -1L
            var length = 0L
            while (left > 0) {
                val n = minOf(left, blockSize.toLong())
                val at = sector(b) * blockSize
                if (start >= 0 && start + length == at) {
                    length += n
                } else {
                    if (start >= 0) run(start, length)
                    start = at
                    length = n
                }
                left -= n
                b++
            }
            if (start >= 0) run(start, length)
        }
    }

    private class Descriptor(val start: Long, val length: Long)

    private open inner class Physical(number: Int, val partition: Descriptor) : PartitionMap(number) {
        override fun sector(block: Long): Long {
            if (block < 0 || block >= partition.length) fail("block $block lies outside partition $number of ${partition.length} blocks")
            return partition.start + block
        }

        override fun runs(block: Long, bytes: Long, run: (Long, Long) -> Unit) {
            val blocks = (bytes + blockSize - 1) / blockSize
            if (block < 0 || blocks > partition.length - block) fail("an extent of $bytes bytes at block $block runs past partition $number")
            if (bytes > 0) run((partition.start + block) * blockSize, bytes)
        }
    }

    private inner class Sparable(number: Int, partition: Descriptor, val packet: Int, val spared: Map<Long, Long>) :
        Physical(number, partition) {
        override fun sector(block: Long): Long {
            if (block < 0 || block >= partition.length) fail("block $block lies outside partition $number of ${partition.length} blocks")
            val mapped = spared[block and (packet - 1).toLong().inv()] ?: return partition.start + block
            return mapped + (block and (packet - 1).toLong())
        }

        override fun runs(block: Long, bytes: Long, run: (Long, Long) -> Unit) {
            val blocks = (bytes + blockSize - 1) / blockSize
            if (block < 0 || blocks > partition.length - block) fail("an extent of $bytes bytes at block $block runs past partition $number")
            if (spared.isEmpty()) super.runs(block, bytes, run) else blockRuns(block, bytes, run)
        }
    }

    /** A virtual partition: the VAT gives each virtual block's block in [physical]. */
    private inner class Virtual(number: Int, val physical: PartitionMap, val table: LongArray) : PartitionMap(number) {
        override fun sector(block: Long): Long {
            if (block < 0 || block >= table.size) fail("virtual block $block is not in the VAT of ${table.size} entries")
            val target = table[block.toInt()]
            if (target == 0xFFFFFFFFL) fail("virtual block $block is unused")
            return physical.sector(target)
        }

        override fun runs(block: Long, bytes: Long, run: (Long, Long) -> Unit) {
            val blocks = (bytes + blockSize - 1) / blockSize
            if (block < 0 || blocks > table.size - block) fail("an extent of $bytes bytes at virtual block $block runs past the VAT of ${table.size} entries")
            blockRuns(block, bytes, run)
        }
    }

    /** A metadata partition: its blocks are the blocks of the metadata file, which lies in [physical]. */
    private inner class Metadata(number: Int, val physical: PartitionMap, val extents: LongArray) : PartitionMap(number) {
        private val index = ExtentIndex(LongArray(extents.size / 2) { extents[2 * it + 1] })

        override fun sector(block: Long): Long {
            val offset = block * blockSize
            val i = index.find(offset)
            if (i < 0) fail("block $block lies outside the metadata file of ${index.total} bytes")
            if (extents[2 * i] < 0) fail("metadata block $block is not recorded")
            return (extents[2 * i] + (offset - index.start(i))) / blockSize
        }

        /** Walk the metadata file's extents over the range instead of block by block. */
        override fun runs(block: Long, bytes: Long, run: (Long, Long) -> Unit) {
            if (block < 0) fail("metadata block $block is negative")
            var offset = block * blockSize
            var left = bytes
            while (left > 0) {
                val i = index.find(offset)
                if (i < 0) break
                if (extents[2 * i] < 0) fail("metadata block ${offset / blockSize} is not recorded")
                val within = offset - index.start(i)
                val n = minOf(left, extents[2 * i + 1] - within)
                run(extents[2 * i] + within, n)
                offset += n
                left -= n
            }
            if (left > 0) fail("an extent at metadata block $block runs past the metadata file of ${index.total} bytes")
        }
    }

    private fun map(reference: Int): PartitionMap = maps.getOrNull(reference) ?: fail("partition reference $reference is not mapped")

    // ---- Volume ----

    private fun setUp(): Pair<Int, Long> {
        val partitions = HashMap<Int, Descriptor>()
        val partitionSequence = HashMap<Int, Long>()
        var logical: ByteArray? = null
        var logicalSequence = -1L
        // The main sequence, then the reserve if the main one yields no volume.
        for (which in 0..1) {
            var length = readU32Le(anchor, 16 + 8 * which)
            var sector = readU32Le(anchor, 20 + 8 * which)
            var hops = 0
            var count = 0
            try {
                sequence@ while (length >= blockSize) {
                    val bytes = readSector(sector)
                    when (tag(bytes, 0, bytes.size)) {
                        3 -> { // Volume Descriptor Pointer: the sequence continues elsewhere.
                            if (++hops > MAX_HOPS) fail("volume descriptor pointers loop", sector * blockSize)
                            length = readU32Le(bytes, 20)
                            sector = readU32Le(bytes, 24)
                            continue@sequence
                        }
                        5 -> {
                            val number = readU16Le(bytes, 22)
                            val sequenceNumber = readU32Le(bytes, 16)
                            if (sequenceNumber >= (partitionSequence[number] ?: -1L)) {
                                partitionSequence[number] = sequenceNumber
                                partitions[number] = Descriptor(readU32Le(bytes, 188), readU32Le(bytes, 192))
                            }
                        }
                        6 -> {
                            val sequenceNumber = readU32Le(bytes, 16)
                            if (sequenceNumber >= logicalSequence) {
                                logicalSequence = sequenceNumber
                                logical = bytes
                            }
                        }
                        8, -1 -> break@sequence
                    }
                    if (++count > MAX_DESCRIPTORS) fail("volume descriptor sequence does not end", sector * blockSize)
                    length -= blockSize
                    sector++
                }
            } catch (error: ArchiveFormatException) {
                if (which == 1 || logical != null) throw error
            }
            if (logical != null && partitions.isNotEmpty()) break
        }
        val lvd = logical ?: fail("no logical volume descriptor")
        if (partitions.isEmpty()) fail("no partition descriptor")
        val lvdBlockSize = readU32Le(lvd, 212)
        if (lvdBlockSize != blockSize.toLong()) unsupported("logical block size $lvdBlockSize differs from the sector size $blockSize")
        val count = readU32Le(lvd, 268)
        val tableLength = readU32Le(lvd, 264)
        if (count > 64 || 440 + tableLength > lvd.size) fail("partition map table of $count maps does not fit its descriptor")
        val result = ArrayList<PartitionMap>()
        val pending = ArrayList<Triple<Int, String, Int>>() // index, kind, offset of the map
        var p = 440
        for (i in 0 until count.toInt()) {
            if (p + 2 > 440 + tableLength) fail("partition map $i runs past its table")
            val type = lvd[p].toInt() and 0xFF
            val length = lvd[p + 1].toInt() and 0xFF
            if (length < 6 || p + length > 440 + tableLength) fail("partition map $i has length $length")
            when (type) {
                1 -> {
                    val number = readU16Le(lvd, p + 4)
                    val partition = partitions[number] ?: fail("partition $number has no descriptor")
                    result.add(Physical(number, partition))
                }
                2 -> {
                    if (length < 64) fail("partition map $i has length $length")
                    val id = identifier(lvd, p + 5)
                    pending.add(Triple(i, id, p))
                    result.add(Physical(-1, Descriptor(0, 0))) // placeholder until the physical maps are known
                }
                else -> unsupported("partition map type $type")
            }
            p += length
        }
        maps = result
        for ((index, id, at) in pending) {
            val number = readU16Le(lvd, at + 38)
            val partition = partitions[number] ?: fail("partition $number has no descriptor")
            val physicalIndex = result.indexOfFirst { it is Physical && it.number == number }
            result[index] = when (id) {
                "*UDF Sparable Partition" -> sparable(number, partition, lvd, at)
                "*UDF Virtual Partition" -> {
                    val physical = if (physicalIndex >= 0) result[physicalIndex] else Physical(number, partition)
                    Virtual(number, physical, vat(physicalIndex.coerceAtLeast(0), physical, partition))
                }
                "*UDF Metadata Partition" -> {
                    val physical = if (physicalIndex >= 0) result[physicalIndex] else Physical(number, partition)
                    val metadata = try {
                        metadataFile(physicalIndex, physical, readU32Le(lvd, at + 40))
                    } catch (error: ArchiveFormatException) {
                        // The mirror holds the same blocks when the main file is damaged.
                        try {
                            metadataFile(physicalIndex, physical, readU32Le(lvd, at + 44))
                        } catch (_: ArchiveFormatException) {
                            throw error
                        }
                    }
                    Metadata(number, physical, metadata)
                }
                else -> unsupported("partition map '$id'")
            }
        }
        // The file set descriptor: a long_ad in the logical volume contents use.
        return readU16Le(lvd, 256) to readU32Le(lvd, 252)
    }

    private fun sparable(number: Int, partition: Descriptor, lvd: ByteArray, at: Int): Sparable {
        val packet = readU16Le(lvd, at + 40)
        if (packet == 0 || packet and (packet - 1) != 0) fail("sparable partition packet length $packet is not a power of two")
        val tables = lvd[at + 42].toInt() and 0xFF
        val size = readU32Le(lvd, at + 44)
        declare(size, "sparing table", null)
        for (t in 0 until minOf(tables, 4)) {
            val sector = readU32Le(lvd, at + 48 + 4 * t)
            val bytes = try {
                val length = ((size + blockSize - 1) / blockSize * blockSize).coerceAtLeast(blockSize.toLong())
                if (sector * blockSize + length > source.size) continue
                source.readFully(sector * blockSize, length.toInt())
            } catch (_: ArchiveFormatException) {
                continue
            }
            if (bytes.size < 56 || identifier(bytes, 17) != "*UDF Sparing Table") continue
            val entries = readU16Le(bytes, 48)
            if (56 + 8L * entries > bytes.size) continue
            val spared = HashMap<Long, Long>()
            for (e in 0 until entries) {
                val from = readU32Le(bytes, 56 + 8 * e)
                if (from >= 0xFFFFFFF0L) continue // free or defective
                spared[from] = readU32Le(bytes, 60 + 8 * e)
            }
            return Sparable(number, partition, packet, spared)
        }
        fail("sparable partition $number has no readable sparing table")
    }

    /**
     * The virtual allocation table: a file entry in one of the last sectors of the image, file
     * type 248 (UDF 2.00 and later, after a header) or an untyped file ending in the regid
     * `*UDF Virtual Alloc Tbl` (UDF 1.50).
     */
    private fun vat(physicalIndex: Int, physical: PartitionMap, partition: Descriptor): LongArray {
        val last = source.size / blockSize - 1
        for (sector in last downTo maxOf(last - 3, partition.start)) {
            val bytes = try {
                readSector(sector)
            } catch (_: ArchiveFormatException) {
                continue
            }
            val id = tag(bytes, 0, bytes.size)
            if (id != FILE_ENTRY && id != EXTENDED_FILE_ENTRY) continue
            val entry = FileEntry(bytes, id == EXTENDED_FILE_ENTRY, physicalIndex, sector)
            if (entry.fileType != 248 && entry.fileType != 0) continue
            declare(entry.length, "VAT", sector * blockSize)
            val data = contents(entry, physical)
            if (entry.fileType == 248) {
                if (data.size < 2) continue
                val header = readU16Le(data, 0)
                if (header > data.size) fail("VAT header of $header bytes runs past the VAT", sector * blockSize)
                return LongArray((data.size - header) / 4) { readU32Le(data, header + 4 * it) }
            }
            if (data.size >= 36 && identifier(data, data.size - 35) == "*UDF Virtual Alloc Tbl") {
                return LongArray((data.size - 36) / 4) { readU32Le(data, 4 * it) }
            }
        }
        fail("no virtual allocation table in the last sectors of the image", (last * blockSize).coerceAtLeast(0))
    }

    /** The extents of the metadata file whose file entry is block [block] of [physical]. */
    private fun metadataFile(physicalIndex: Int, physical: PartitionMap, block: Long): LongArray {
        val sector = physical.sector(block)
        val bytes = readSector(sector)
        val id = tag(bytes, 0, bytes.size)
        if (id != FILE_ENTRY && id != EXTENDED_FILE_ENTRY) fail("metadata file at block $block is no file entry", sector * blockSize)
        val entry = FileEntry(bytes, id == EXTENDED_FILE_ENTRY, physicalIndex, sector)
        if (entry.adType == 3) fail("metadata file has embedded data", sector * blockSize)
        return extents(entry, physical).first
    }

    // ---- File entries ----

    /** A file entry or extended file entry (tags 261 and 266). */
    private inner class FileEntry(val bytes: ByteArray, extended: Boolean, val reference: Int, val sector: Long) {
        val fileType = bytes[27].toInt() and 0xFF
        val strategy = readU16Le(bytes, 20)
        val flags = readU16Le(bytes, 34)
        val adType = flags and 7
        val uid = readU32Le(bytes, 36)
        val gid = readU32Le(bytes, 40)
        val permissions = readU32Le(bytes, 44)
        val length = (readU32Le(bytes, 56) or (readU32Le(bytes, 60) shl 32)).also { if (it < 0) fail("file entry length $it is negative", sector * blockSize) }
        val accessed = timestamp(bytes, if (extended) 80 else 72)
        val modified = timestamp(bytes, if (extended) 92 else 84)
        val created = if (extended) timestamp(bytes, 104) else null
        val attributes = timestamp(bytes, if (extended) 116 else 96)
        val adStart: Int
        val adLength: Int

        init {
            val base = if (extended) 216 else 176
            val ea = readU32Le(bytes, base - 8)
            val ad = readU32Le(bytes, base - 4)
            if (length < 0) fail("file entry length is negative", sector * blockSize)
            if (base + ea + ad > bytes.size) fail("file entry descriptors run past their block", sector * blockSize)
            adStart = (base + ea).toInt()
            adLength = ad.toInt()
        }
    }

    /** The file entry of the ICB at block [block] of partition [reference], following indirect entries. */
    private fun fileEntry(reference: Int, block: Long): FileEntry {
        var ref = reference
        var at = block
        var hops = 0
        while (true) {
            if (++hops > MAX_HOPS) fail("indirect entries loop", null)
            val sector = map(ref).sector(at)
            val bytes = readSector(sector)
            when (tag(bytes, 0, bytes.size)) {
                INDIRECT_ENTRY -> {
                    ref = readU16Le(bytes, 44)
                    at = readU32Le(bytes, 40)
                    continue
                }
                FILE_ENTRY, EXTENDED_FILE_ENTRY -> {
                    val entry = FileEntry(bytes, readU16Le(bytes, 0) == EXTENDED_FILE_ENTRY, ref, sector)
                    // Strategy 4096: a newer entry may follow through an indirect entry in the next block.
                    if (entry.strategy == 4096) {
                        val next = try {
                            readSector(map(ref).sector(at + 1))
                        } catch (_: ArchiveFormatException) {
                            null
                        }
                        if (next != null && tag(next, 0, next.size) == INDIRECT_ENTRY && readU32Le(next, 36) and 0x3FFFFFFF != 0L) {
                            ref = readU16Le(next, 44)
                            at = readU32Le(next, 40)
                            continue
                        }
                    }
                    return entry
                }
                else -> fail("no file entry at block $at of partition $ref", sector * blockSize)
            }
        }
    }

    /**
     * The image runs of [entry]'s data, (offset, length) pairs with -1 for zeros, and the bytes
     * recorded; short_ads lie in the entry's own partition [own].
     */
    private fun extents(entry: FileEntry, own: PartitionMap = map(entry.reference)): Pair<LongArray, Long> {
        val size = when (entry.adType) {
            0 -> 8
            1 -> 16
            2 -> 20
            else -> unsupported("allocation descriptor type ${entry.adType}", entry.sector * blockSize)
        }
        val runs = ArrayList<Long>()
        var recorded = 0L
        var remaining = entry.length
        var area = entry.bytes
        var from = entry.adStart
        var end = entry.adStart + entry.adLength
        var count = 0
        var hops = 0
        val seen = HashSet<Long>()
        fun append(offset: Long, length: Long) {
            if (length == 0L) return
            val n = runs.size
            if (n >= 2 && offset < 0 && runs[n - 2] < 0) {
                runs[n - 1] = runs[n - 1] + length
            } else if (n >= 2 && offset >= 0 && runs[n - 2] >= 0 && runs[n - 2] + runs[n - 1] == offset) {
                runs[n - 1] = runs[n - 1] + length
            } else {
                if (runs.size / 2 >= limits.maxSegments) {
                    throw DecompressionBombException("UDF: file has more than ${limits.maxSegments} extents", entry.sector * blockSize, null, null)
                }
                runs.add(offset)
                runs.add(length)
            }
        }
        outer@ while (remaining > 0) {
            var p = from
            while (p + size <= end && remaining > 0) {
                if (++count > MAX_DESCRIPTORS_PER_FILE) fail("file has more than $MAX_DESCRIPTORS_PER_FILE allocation descriptors", entry.sector * blockSize)
                val raw = readU32Le(area, p)
                val type = (raw ushr 30).toInt()
                val length = raw and 0x3FFFFFFF
                if (length == 0L) break@outer
                var reference = entry.reference
                var partition = own
                val block: Long
                var recordedLength = length
                when (size) {
                    8 -> block = readU32Le(area, p + 4)
                    16 -> {
                        block = readU32Le(area, p + 4)
                        reference = readU16Le(area, p + 8)
                        partition = map(reference)
                    }
                    else -> {
                        recordedLength = minOf(readU32Le(area, p + 4) and 0x3FFFFFFF, length)
                        block = readU32Le(area, p + 12)
                        reference = readU16Le(area, p + 16)
                        partition = map(reference)
                    }
                }
                p += size
                if (type == 3) {
                    // The descriptors continue in an allocation extent descriptor (tag 258).
                    if (++hops > MAX_HOPS * 16) fail("allocation extents loop", entry.sector * blockSize)
                    val sector = partition.sector(block)
                    if (!seen.add(sector)) fail("allocation extent at sector $sector is reached twice", sector * blockSize)
                    val next = readSector(sector)
                    if (tag(next, 0, next.size) != 258) fail("no allocation extent descriptor at sector $sector", sector * blockSize)
                    val adLength = readU32Le(next, 20)
                    if (24 + adLength > next.size) fail("allocation extent descriptors run past their block", sector * blockSize)
                    area = next
                    from = 24
                    end = (24 + adLength).toInt()
                    continue@outer
                }
                val take = minOf(length, remaining)
                if (type == 0) {
                    val stored = minOf(take, recordedLength)
                    if (stored > 0) partition.runs(block, stored) { offset, n -> append(offset, n) }
                    recorded += stored
                    if (take > stored) append(-1, take - stored)
                } else {
                    append(-1, take) // allocated but unrecorded, or neither: zeros
                }
                remaining -= take
            }
            break
        }
        if (remaining > 0) fail("allocation descriptors cover ${entry.length - remaining} of ${entry.length} bytes", entry.sector * blockSize)
        return runs.toLongArray() to recorded
    }

    /** All of [entry]'s data, for directories, links and tables, within the memory limit. */
    private fun contents(entry: FileEntry, own: PartitionMap = map(entry.reference)): ByteArray {
        declare(entry.length, "file entry data", entry.sector * blockSize)
        if (entry.adType == 3) {
            if (entry.length > entry.adLength) fail("embedded data of ${entry.adLength} bytes is shorter than the file's ${entry.length}", entry.sector * blockSize)
            return entry.bytes.copyOfRange(entry.adStart, entry.adStart + entry.length.toInt())
        }
        val runs = extents(entry, own).first
        val out = ByteArray(entry.length.toInt())
        var at = 0
        for (i in runs.indices step 2) {
            val n = runs[i + 1].toInt()
            if (runs[i] >= 0) {
                if (runs[i] + n > source.size) fail("data at ${runs[i]} lies outside the image", runs[i])
                source.readFullyInto(runs[i], out, n, at)
            }
            at += n
        }
        return out
    }

    // ---- Directories ----

    fun list(): Pair<List<ArchiveEntry>, List<Item>> {
        val (fsdReference, fsdBlock) = setUp()
        val fsdSector = map(fsdReference).sector(fsdBlock)
        val fsd = readSector(fsdSector)
        if (tag(fsd, 0, fsd.size) != 256) fail("no file set descriptor at block $fsdBlock", fsdSector * blockSize)
        val root = fileEntry(readU16Le(fsd, 408), readU32Le(fsd, 404))
        if (root.fileType != 4) fail("the root is not a directory", root.sector * blockSize)
        walk(root)
        return entries.toList() to items.toList()
    }

    /** A directory whose file identifiers are being listed. */
    private class OpenDirectory(val entry: FileEntry, val data: ByteArray, val prefix: String) {
        var next = 0
    }

    /** List the tree, each directory's children right after it. A loop: Windows gives a thread 1 MiB of stack. */
    private fun walk(root: FileEntry) {
        val open = arrayListOf(openDirectory(root, "", 0))
        while (open.isNotEmpty()) {
            val directory = open.last()
            if (directory.next >= directory.data.size) {
                open.removeAt(open.size - 1)
                held -= directory.data.size
            } else {
                listNext(directory, open.size)?.let { open.add(it) }
            }
        }
    }

    private fun openDirectory(directory: FileEntry, prefix: String, depth: Int): OpenDirectory {
        if (depth > MAX_DEPTH) fail("directories nest more than $MAX_DEPTH deep", directory.sector * blockSize)
        if (!visited.add(directory.sector)) fail("directory at sector ${directory.sector} is reached twice", directory.sector * blockSize)
        val data = contents(directory)
        hold(data.size.toLong(), directory.sector * blockSize)
        return OpenDirectory(directory, data, prefix)
    }

    /** List the next identifier of [open]; the directory it names, [depth] levels deep, when it is one. */
    private fun listNext(open: OpenDirectory, depth: Int): OpenDirectory? {
        val directory = open.entry
        val data = open.data
        val p = open.next
        if (data.size - p < 38 || tag(data, p, data.size - p) != 257) fail("malformed file identifier descriptor", directory.sector * blockSize)
        val characteristics = data[p + 18].toInt() and 0xFF
        val nameLength = data[p + 19].toInt() and 0xFF
        val block = readU32Le(data, p + 24)
        val reference = readU16Le(data, p + 28)
        val implementationLength = readU16Le(data, p + 36)
        val nameStart = p + 38 + implementationLength
        if (nameStart + nameLength > data.size) fail("file identifier runs past its directory", directory.sector * blockSize)
        val name = cs0(data, nameStart, nameLength)
        open.next = p + ((38 + implementationLength + nameLength + 3) and 3.inv())
        if (characteristics and 0x0C != 0) return null // deleted, or the parent
        if (name.isEmpty() || name == "." || name == "..") return null
        // UDF 1.50 keeps its non-allocatable space list as a hidden file in the root (2.3.13).
        if (depth == 1 && characteristics and 1 != 0 && name == "Non-Allocatable Space") return null
        val entry = fileEntry(reference, block)
        val path = open.prefix + name
        return if (add(entry, path)) openDirectory(entry, "$path/", depth) else null
    }

    /** List [entry]; true when it is a directory, whose children come next. */
    private fun add(entry: FileEntry, path: String): Boolean {
        val type = when (entry.fileType) {
            4 -> 0x4000
            0, 5, 249 -> 0x8000
            12 -> 0xA000
            6 -> 0x6000
            7 -> 0x2000
            9 -> 0x1000
            10 -> 0xC000
            else -> return false // stream directories, VAT, metadata files and other system files
        }
        limits.checkEntryCount(entries.size + 1)
        val isDirectory = type == 0x4000
        val p = entry.permissions
        var mode = type or (p and 7).toInt() or ((p ushr 5 and 7).toInt() shl 3) or ((p ushr 10 and 7).toInt() shl 6)
        if (entry.flags and 0x40 != 0) mode = mode or 0x800
        if (entry.flags and 0x80 != 0) mode = mode or 0x400
        if (entry.flags and 0x100 != 0) mode = mode or 0x200
        var target: String? = null
        var extents = LongArray(0)
        var embedded: ByteArray? = null
        var stored = 0L
        when {
            isDirectory -> {}
            type == 0xA000 -> {
                if (entry.length > MAX_LINK) fail("symbolic link of ${entry.length} bytes", entry.sector * blockSize)
                target = linkTarget(contents(entry), entry.sector * blockSize)
            }
            type != 0x8000 -> {}
            entry.adType == 3 -> {
                if (entry.length > entry.adLength) fail("embedded data of ${entry.adLength} bytes is shorter than the file's ${entry.length}", entry.sector * blockSize)
                embedded = entry.bytes.copyOfRange(entry.adStart, entry.adStart + entry.length.toInt())
                stored = entry.length
            }
            else -> {
                // Many identifiers can name one file entry: parse its extents once and share them.
                val (runs, recorded) = extentCache[entry.sector] ?: extents(entry).also {
                    hold(it.first.size * 8L, entry.sector * blockSize)
                    extentCache[entry.sector] = it
                }
                extents = runs
                stored = recorded
            }
        }
        val targetBytes = target?.encodeToByteArray()
        val size = when {
            isDirectory -> 0L
            targetBytes != null -> targetBytes.size.toLong()
            type == 0x8000 -> entry.length
            else -> 0L
        }
        val located = (0 until extents.size step 2).firstOrNull { extents[it] >= 0 }?.let { extents[it] } ?: (entry.sector * blockSize)
        val listed = ArchiveEntry(if (isDirectory) "$path/" else path, size, isDirectory) {
            lastModified = entry.modified
            lastAccessed = entry.accessed
            statusChanged = entry.attributes
            created = entry.created
            compressedSize = if (targetBytes != null) size else stored
            unixMode = mode
            uid = entry.uid.takeIf { it != 0xFFFFFFFFL }
            gid = entry.gid.takeIf { it != 0xFFFFFFFFL }
            if (target != null) {
                isSymbolicLink = true
                linkTarget = target
            }
        }.locatedAt(located)
        entries.add(listed)
        items.add(Item(extents, targetBytes, null, embedded = embedded))
        return isDirectory
    }

    /** A symbolic link's path components (ECMA-167 4/14.16) as a path. */
    private fun linkTarget(data: ByteArray, offset: Long): String {
        val out = StringBuilder()
        var p = 0
        while (p < data.size) {
            if (data.size - p < 4) fail("truncated path component", offset)
            val type = data[p].toInt() and 0xFF
            val length = data[p + 1].toInt() and 0xFF
            if (p + 4 + length > data.size) fail("path component runs past the link", offset)
            fun separate() {
                if (out.isNotEmpty() && out.last() != '/') out.append('/')
            }
            when (type) {
                1 -> if (length == 0) {
                    out.clear().append('/')
                } // otherwise a root agreed between writer and reader: ignored, as Linux does
                2 -> out.clear().append('/')
                3 -> { separate(); out.append("..") }
                4 -> { separate(); out.append('.') }
                5 -> { separate(); out.append(cs0(data, p + 4, length)) }
                else -> fail("path component type $type", offset)
            }
            p += 4 + length
        }
        return out.toString()
    }

    companion object {
        private const val FILE_ENTRY = 261
        private const val EXTENDED_FILE_ENTRY = 266
        private const val INDIRECT_ENTRY = 259
        private const val MAX_HOPS = 64
        private const val MAX_DESCRIPTORS = 4096
        private const val MAX_DESCRIPTORS_PER_FILE = 1 shl 22
        private const val MAX_DEPTH = 255
        private const val MAX_LINK = 65_536L
        private const val VRS = 32_768L
        private val BLOCK_SIZES = intArrayOf(2048, 512, 1024, 4096, 8192, 16_384, 32_768)

        /**
         * The UDF volume of [source], or null when the image has none: no NSR descriptor in its
         * volume recognition sequence, or (on an image that is also ISO 9660) no anchor.
         */
        fun open(source: RandomAccessSource, limits: ArchiveLimits): Udf? {
            var nsr = false
            var iso = false
            for (k in 0 until 64) {
                val at = VRS + k * 2048L
                if (at + 6 > source.size) break
                val id = source.readFully(at, 6)
                val text = (1..5).map { (id[it].toInt() and 0xFF).toChar() }.joinToString("")
                if (text == "NSR02" || text == "NSR03") nsr = true
                if (text == "CD001") iso = true
                if (text == "TEA01") break
            }
            if (!nsr) return null
            for (size in BLOCK_SIZES) {
                val last = source.size / size - 1
                for (sector in longArrayOf(256, last, last - 256)) {
                    if (sector < 0 || sector * size + 512 > source.size) continue
                    val bytes = source.readFully(sector * size, 512)
                    if (tag(bytes, 0, bytes.size) == 2 && readU32Le(bytes, 12) == sector) {
                        return Udf(source, limits, size, bytes)
                    }
                }
            }
            if (iso) return null
            throw ArchiveFormatException("UDF: no anchor volume descriptor pointer", 256L * 2048)
        }

        /**
         * The identifier of the descriptor tag at [at] when its checksum and, where the bytes
         * reach, its CRC hold; -1 otherwise.
         */
        fun tag(bytes: ByteArray, at: Int, available: Int): Int {
            if (available < 16) return -1
            var sum = 0
            for (i in 0 until 16) if (i != 4) sum += bytes[at + i].toInt() and 0xFF
            if ((sum and 0xFF) != (bytes[at + 4].toInt() and 0xFF)) return -1
            val crcLength = readU16Le(bytes, at + 10)
            if (16 + crcLength <= available && crc(bytes, at + 16, crcLength) != readU16Le(bytes, at + 8)) return -1
            return readU16Le(bytes, at)
        }

        /** CRC-ITU-T (polynomial 0x1021, initial value 0), as ECMA-167 7.2.6 defines it. */
        fun crc(bytes: ByteArray, at: Int, length: Int): Int {
            var crc = 0
            for (i in at until at + length) crc = ((crc shl 8) and 0xFFFF) xor CRC[(crc ushr 8) xor (bytes[i].toInt() and 0xFF)]
            return crc
        }

        private val CRC = IntArray(256) {
            var crc = it shl 8
            for (b in 0 until 8) crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
            crc and 0xFFFF
        }

        /** The identifier of a regid whose text starts at [at], without trailing NULs. */
        private fun identifier(bytes: ByteArray, at: Int): String {
            val end = minOf(at + 23, bytes.size)
            var stop = at
            while (stop < end && bytes[stop].toInt() != 0) stop++
            return (at until stop).map { (bytes[it].toInt() and 0xFF).toChar() }.joinToString("")
        }

        /** An OSTA CS0 string: a compression ID (8 or 254 for 8-bit, 16 or 255 for UTF-16BE), then the characters. */
        fun cs0(bytes: ByteArray, at: Int, length: Int): String {
            if (length == 0) return ""
            return when (bytes[at].toInt() and 0xFF) {
                8, 254 -> CharArray(length - 1) { (bytes[at + 1 + it].toInt() and 0xFF).toChar() }.concatToString()
                16, 255 -> CharArray((length - 1) / 2) {
                    (((bytes[at + 1 + 2 * it].toInt() and 0xFF) shl 8) or (bytes[at + 2 + 2 * it].toInt() and 0xFF)).toChar()
                }.concatToString()
                else -> throw ArchiveFormatException("UDF: unknown name compression ${bytes[at].toInt() and 0xFF}", null)
            }
        }

        /** A UDF timestamp (ECMA-167 1/7.3): type and zone in minutes, then the local date and time. */
        fun timestamp(bytes: ByteArray, at: Int): ArchiveTime? {
            val typeAndZone = readU16Le(bytes, at)
            var zone = typeAndZone and 0xFFF
            if (zone and 0x800 != 0) zone -= 0x1000
            if (zone < -1440 || zone > 1440) zone = 0 // -2047: not specified
            val year = readU16Le(bytes, at + 2).toShort().toInt()
            val month = bytes[at + 4].toInt() and 0xFF
            val day = bytes[at + 5].toInt() and 0xFF
            if (year == 0 && month == 0 && day == 0) return null
            val seconds = isoTime(year, month, day, bytes[at + 6].toInt() and 0xFF, bytes[at + 7].toInt() and 0xFF, bytes[at + 8].toInt() and 0xFF, 0)
                ?: return null
            val centi = bytes[at + 9].toInt() and 0xFF
            val hundredMicros = bytes[at + 10].toInt() and 0xFF
            val micros = bytes[at + 11].toInt() and 0xFF
            val nanos = if (centi < 100 && hundredMicros < 100 && micros < 100) centi * 10_000_000 + hundredMicros * 100_000 + micros * 1000 else 0
            return ArchiveTime(seconds - zone * 60L, nanos)
        }
    }
}
