package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.NameChecks
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.DecompressionBombException

/**
 * What the headers of a TAR mean, whichever way its bytes arrive: [TarReader] seeks them,
 * [TarStreamReader] pulls them and [TarStreamSink] has them pushed. Give each 512-byte record to
 * [onRecord] and do what the [Step] says; the state keeps long names, pax records and sparse maps
 * until the member they belong to. [checkNames] is off for a reader that checks its whole listing.
 */
internal class TarHeaderState(options: ArchiveOpenOptions, checkNames: Boolean = true) {
    private val limits = options.limits
    private val nameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8
    private val names = if (checkNames) NameChecks(options) else null

    sealed class Step {
        /** Two zero records, or one: the archive ends. */
        object End : Step()

        /** The member's sparse map goes on: give the next record to [onRecord]. */
        object More : Step()

        /** A metadata record of [size] bytes follows, then [padding]; pass it to [onMetadata]. */
        class Metadata(val type: Char, val size: Int, val padding: Int) : Step()

        /** Nothing to report: skip [bytes]. */
        class Skip(val bytes: Long) : Step()

        /**
         * An entry, whose header is at [headerAt]. [stored] bytes of its data follow, then [skipAfter]
         * bytes to skip. With a [sparse] map the stored bytes are the regions of a larger file.
         * [linkBytes] is a link's target as stored.
         */
        class Entry(
            val entry: ArchiveEntry, val stored: Long, val skipAfter: Long, val headerAt: Long,
            val sparse: SparseMap? = null, val linkBytes: ByteArray? = null,
        ) : Step()
    }

    private var longName: ByteArray? = null
    private var longNameAt = 0L
    private var longLink: ByteArray? = null
    private var local: PaxRecords? = null
    private var global = PaxRecords.EMPTY
    private var count = 0
    private var sawPax = false

    /** Takes the next record when a member's sparse map is not complete, or null before a header. */
    private var pending: ((ByteArray, Long) -> Step)? = null

    /** True when the archive cannot end here, since a sparse map is not complete. */
    val inMember: Boolean get() = pending != null

    /** Take the [data] of a [Step.Metadata] record, which starts at [at]. */
    fun onMetadata(type: Char, data: ByteArray, at: Long) {
        if (type == 'x' || type == 'g') sawPax = true
        when (type) {
            'L' -> { longName = trimNul(data); longNameAt = at }
            'K' -> longLink = trimNul(data)
            'x' -> local = PaxRecords.parse(data, at)
            else -> global = PaxRecords.parse(data, at).overGlobal(global, at)
        }
    }

    /** Take the 512-byte [record] at [at]. The array may be reused after this returns. */
    fun onRecord(record: ByteArray, at: Long): Step {
        pending?.let { next ->
            pending = null
            return next(record, at)
        }
        if (TarHeader.isZeroRecord(record)) return Step.End
        if (!TarHeader.hasValidChecksum(record)) throw ArchiveFormatException("TAR: bad header checksum", at)
        val type = record[156].toInt().toChar()
        val isMetadata = type == 'x' || type == 'g' || type == 'L' || type == 'K'
        val pax = if (isMetadata) PaxRecords.EMPTY else (local ?: PaxRecords.EMPTY).under(global)
        fun declared(): Long = pax.text("size", at)?.let { paxNumber(it, "size", at) } ?: numeric(record, 124, 12, at)
        val size = when (type) {
            // Device, directory and FIFO headers have no stored data.
            '3', '4', '5', '6' -> 0L
            // A symbolic link never has data, and a hard link only in a pax archive. Some writers
            // still store the target's size in these headers.
            '2' -> 0L
            '1' -> if (sawPax) declared() else 0L
            else -> declared()
        }
        if (size < 0 || size > Long.MAX_VALUE - BLOCK) throw ArchiveFormatException("TAR: a member size of $size is out of range", at + 124)
        if (isMetadata) {
            if (type == 'L' || type == 'K') {
                if (size > MAX_LONG_NAME) throw ArchiveFormatException("TAR: a $size-byte $type record is larger than $MAX_LONG_NAME bytes", at)
            } else if (size > PaxRecords.MAX_BYTES) {
                throw ArchiveUnsupportedException("TAR: pax extended header of $size bytes exceeds ${PaxRecords.MAX_BYTES} bytes", at)
            }
            return Step.Metadata(type, size.toInt(), padding(size).toInt())
        }
        if (type != 'S') {
            // A sparse map stored with the data is read before the entry is made, when [record] may hold it.
            val kept = if (pax.values["GNU.sparse.major"] != null) record.copyOf() else record
            return member(kept, type, pax, size, at, null)
        }
        // An old GNU sparse header goes on in extension records before the data.
        val header = record.copyOf()
        val offsets = ArrayList<Long>()
        val lengths = ArrayList<Long>()
        fun regions(block: ByteArray, start: Int, count: Int, blockAt: Long) {
            for (i in 0 until count) {
                val field = start + i * 24
                if (block[field].toInt() == 0) continue
                offsets.add(numeric(block, field, 12, blockAt))
                lengths.add(numeric(block, field + 12, 12, blockAt))
            }
            checkMapSize(offsets.size * 2L)
        }
        fun next(more: Boolean): Step {
            if (!more) return member(header, type, pax, size, at, SparseMap.of(numeric(header, 483, 12, at), offsets, lengths, size, at))
            pending = { block, blockAt ->
                regions(block, 0, 21, blockAt)
                next(block[504].toInt() != 0)
            }
            return Step.More
        }
        regions(header, 386, 4, at)
        return next(header[482].toInt() != 0)
    }

    /** The step for a member that is no metadata record, once an old GNU [sparse] map is complete. */
    private fun member(header: ByteArray, type: Char, pax: PaxRecords, size: Long, at: Long, sparse: SparseMap?): Step {
        val paxName = pax.values["GNU.sparse.name"] ?: pax.values["path"]
        val nameAt = if (paxName == null && longName != null) longNameAt else at
        val nameBytes = paxName ?: longName ?: run {
            val base = cString(header, 0, 100)
            val prefix = if (TarHeader.usesUstarPrefix(header)) cString(header, 345, 155) else byteArrayOf()
            if (prefix.isNotEmpty()) prefix + byteArrayOf(47) + base else base
        }
        val linkBytes = pax.values["linkpath"] ?: longLink ?: cString(header, 157, 100)
        longName = null
        longLink = null
        local = null
        val whole = size + padding(size)
        if (tarIsSkippedType(type)) return Step.Skip(whole)
        // Unknown type flags are regular files, as other readers take them; GNU's dump directory
        // (D) is a directory.
        val fileLike = type == '0' || type == '\u0000' || type == '7' || type == 'S' || tarIsUnknownType(type)
        if (nameBytes.isEmpty()) {
            // An empty name, as an empty pax path gives, must not hide the data.
            if ((fileLike || type == 'D') && size > 0) throw ArchiveFormatException("TAR: a member with $size bytes of data has no name", at)
            return Step.Skip(whole)
        }
        limits.checkEntryCount(++count)
        val utf8 = pax.text("hdrcharset", at) != "BINARY"
        val name = (if (paxName != null && utf8) ArchiveNameDecoder.UTF8 else nameDecoder).decodeStoredName(nameBytes, nameAt)
        val isDirectory = type == '5' || type == 'D' || name.endsWith("/")
        val isLink = type == '1' || type == '2'
        val target = if (!isLink) null else {
            (if (pax.values["linkpath"] != null && utf8) ArchiveNameDecoder.UTF8 else nameDecoder).decodeStoredName(linkBytes, at + 157)
        }
        // The mode field holds permission bits; the type flag supplies the file type.
        val permissions = optionalNumeric(header, 100, 8, at)?.let { (it and 0xFFF).toInt() }
        val hasData = fileLike && !isDirectory
        val special = tarSpecialType(type)

        fun entry(map: SparseMap?, mapBytes: Long): Step {
            val entry = ArchiveEntry(
                name, if (type == '2') linkBytes.size.toLong() else if (hasData) map?.realSize ?: size else 0L, isDirectory && !isLink,
            ) {
                tarMetadata(header, pax, type, at)
                when (type) {
                    '2' -> {
                        unixMode = (permissions ?: 0x1FF) or 0xA000
                        isSymbolicLink = true
                    }
                    '1' -> {
                        unixMode = permissions?.let { it or 0x8000 }
                        isHardLink = true
                    }
                    // Devices and FIFOs keep their type even when the mode field is empty.
                    else -> unixMode = permissions?.let { it or (special ?: if (isDirectory) 0x4000 else 0x8000) } ?: special?.let { it or 0x1A4 }
                }
                if (type != '2') compressedSize = if (hasData) map?.storedSize ?: size else 0L
                linkTarget = target
            }.withNameBytes(nameBytes)
            names?.check(entry)
            // Devices, directories and links have no data to report; whatever they store is skipped.
            return if (hasData) Step.Entry(entry, size - mapBytes, padding(size), at, map)
                else Step.Entry(entry, 0, whole, at, null, if (isLink) linkBytes else null)
        }
        if (!hasData || sparse != null) return entry(sparse, 0)
        if (pax.text("GNU.sparse.major", at) != null) return storedMap(pax, size, at, ::entry)
        return entry(headerMap(pax, size, at), 0)
    }

    /** The sparse map that GNU formats 0.0 and 0.1 keep in the pax header, or null when there is none. */
    private fun headerMap(pax: PaxRecords, size: Long, at: Long): SparseMap? {
        val map = pax.text("GNU.sparse.map", at)
        if (map == null && pax.sparseOffsets.isEmpty() && pax.sparseSizes.isEmpty()) return null
        fun number(key: String): Long? = pax.text(key, at)?.let { paxNumber(it, key, at) }
        val realSize = number("GNU.sparse.size") ?: throw ArchiveFormatException("TAR: GNU sparse 0.x member has no size", at)
        val offsets = ArrayList<Long>()
        val lengths = ArrayList<Long>()
        if (map != null) {
            val numbers = if (map.isEmpty()) emptyList() else map.split(',')
            if (numbers.size % 2 != 0) throw ArchiveFormatException("TAR: GNU sparse map has an odd number of values", at)
            for ((i, text) in numbers.withIndex()) (if (i % 2 == 0) offsets else lengths).add(paxNumber(text, "GNU.sparse.map", at))
        } else {
            if (pax.sparseOffsets.size != pax.sparseSizes.size) throw ArchiveFormatException("TAR: GNU sparse 0.0 offsets and sizes are unpaired", at)
            pax.sparseOffsets.mapTo(offsets) { paxNumber(it, "GNU.sparse.offset", at) }
            pax.sparseSizes.mapTo(lengths) { paxNumber(it, "GNU.sparse.numbytes", at) }
        }
        number("GNU.sparse.numblocks")?.let {
            if (it != offsets.size.toLong()) throw ArchiveFormatException("TAR: GNU sparse map has ${offsets.size} regions, not $it", at)
        }
        return SparseMap.of(realSize, offsets, lengths, size, at)
    }

    /**
     * Read the map of GNU sparse format 1.0, which starts the member's data: a count, then offset
     * and size pairs, one decimal per line, padded to a record. [done] gets the map and its bytes.
     */
    private fun storedMap(pax: PaxRecords, size: Long, at: Long, done: (SparseMap, Long) -> Step): Step {
        val major = pax.text("GNU.sparse.major", at)
        val minor = pax.text("GNU.sparse.minor", at)
        if (major != "1" || minor != "0") throw ArchiveUnsupportedException("TAR: GNU sparse format $major.$minor is not supported", at)
        val realSize = pax.text("GNU.sparse.realsize", at)?.let { paxNumber(it, "GNU.sparse.realsize", at) }
            ?: throw ArchiveFormatException("TAR: GNU sparse 1.0 member has no realsize", at)
        val offsets = ArrayList<Long>()
        val lengths = ArrayList<Long>()
        var regions = -1L
        var read = 0L
        var number = -1L
        fun more(): Step {
            if (size - read < BLOCK) throw ArchiveFormatException("TAR: GNU sparse map runs past the member data", at)
            pending = { block, blockAt ->
                read += BLOCK
                var i = 0
                while (i < BLOCK && (regions < 0 || lengths.size < regions)) {
                    val c = block[i++].toInt()
                    when {
                        c in '0'.code..'9'.code -> {
                            if (number > (Long.MAX_VALUE - 9) / 10) throw ArchiveFormatException("TAR: GNU sparse map value overflows Long", blockAt + i)
                            number = maxOf(number, 0L) * 10 + (c - '0'.code)
                        }
                        c == '\n'.code && number >= 0 -> {
                            when {
                                // A region takes at least four bytes of map.
                                regions < 0 -> regions = number.also {
                                    if (it > size / 4) throw ArchiveFormatException("TAR: GNU sparse map claims $it regions", at)
                                    checkMapSize(it * 2)
                                }
                                offsets.size == lengths.size -> offsets.add(number)
                                else -> lengths.add(number)
                            }
                            number = -1L
                        }
                        else -> throw ArchiveFormatException("TAR: malformed GNU sparse map", blockAt + i - 1)
                    }
                }
                if (regions < 0 || lengths.size < regions) more() else done(SparseMap.of(realSize, offsets, lengths, size - read, at), read)
            }
            return Step.More
        }
        return more()
    }

    /** Refuse a sparse map of [numbers] values that would take more than the decoder memory limit. */
    private fun checkMapSize(numbers: Long) {
        if (numbers * 32 > limits.maxDecoderMemory) {
            throw DecompressionBombException("TAR: a sparse map of ${numbers / 2} regions exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
        }
    }

    private fun padding(size: Long): Long = (BLOCK - size % BLOCK) % BLOCK

    private fun trimNul(bytes: ByteArray): ByteArray {
        var end = bytes.size
        while (end > 0 && bytes[end - 1].toInt() == 0) end--
        return bytes.copyOf(end)
    }

    private companion object {
        const val BLOCK = TarHeader.SIZE

        /** The largest GNU long name or link read into memory: 1 MiB. */
        const val MAX_LONG_NAME = 1L shl 20
    }
}
