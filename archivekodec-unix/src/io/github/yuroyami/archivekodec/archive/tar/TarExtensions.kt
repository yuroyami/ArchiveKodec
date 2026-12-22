package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import kotlin.text.CharacterCodingException

/**
 * pax extended-header records (POSIX.1-2001 `length key=value\n`). [values] holds the
 * last value of each keyword; the repeated GNU sparse 0.0 keywords keep their order.
 */
internal class PaxRecords(
    val values: Map<String, ByteArray>,
    val sparseOffsets: List<String> = emptyList(),
    val sparseSizes: List<String> = emptyList(),
) {
    fun text(key: String, offset: Long): String? = values[key]?.let { decodeUtf8(it, key, offset) }

    /** Global records overridden by this local header; an empty value removes a keyword. */
    fun under(global: PaxRecords): PaxRecords {
        if (global.values.isEmpty() && values.values.none { it.isEmpty() }) return this
        val merged = LinkedHashMap(global.values)
        for ((key, value) in values) if (value.isEmpty()) merged.remove(key) else merged[key] = value
        return PaxRecords(merged, sparseOffsets, sparseSizes)
    }

    /**
     * These records, a `g` header's, over the global records so far. Every later member merges
     * the global records over its own, so their number is capped at [MAX_GLOBAL_KEYWORDS]:
     * the work per member stays bounded however many global headers come before it.
     */
    fun overGlobal(global: PaxRecords, offset: Long?): PaxRecords {
        val merged = under(global)
        if (merged.values.size > MAX_GLOBAL_KEYWORDS) {
            throw ArchiveUnsupportedException(
                "TAR: global pax headers set ${merged.values.size} keywords, more than $MAX_GLOBAL_KEYWORDS", offset,
            )
        }
        return merged
    }

    companion object {
        val EMPTY = PaxRecords(emptyMap())

        /** Largest extended header read into memory; real headers are a few hundred bytes. */
        const val MAX_BYTES = 16L * 1024 * 1024

        /** Most keywords the global headers may set together; real archives set a few. */
        const val MAX_GLOBAL_KEYWORDS = 1024

        /** Parse the records in [bytes], which start at [offset] of the archive. */
        fun parse(bytes: ByteArray, offset: Long): PaxRecords {
            val values = LinkedHashMap<String, ByteArray>()
            val offsets = ArrayList<String>()
            val sizes = ArrayList<String>()
            var at = 0
            while (at < bytes.size) {
                // Trailing NUL padding after the last record is tolerated.
                if (bytes[at].toInt() == 0 && (at until bytes.size).all { bytes[it].toInt() == 0 }) break
                var digitsEnd = at
                var recordLength = 0L
                while (digitsEnd < bytes.size && bytes[digitsEnd].toInt() in '0'.code..'9'.code) {
                    recordLength = recordLength * 10 + (bytes[digitsEnd] - '0'.code.toByte())
                    if (recordLength > bytes.size) break
                    digitsEnd++
                }
                val end = at + recordLength
                if (digitsEnd == at || digitsEnd >= bytes.size || bytes[digitsEnd].toInt() != ' '.code ||
                    end > bytes.size || end <= digitsEnd + 1 || bytes[(end - 1).toInt()].toInt() != '\n'.code
                ) {
                    throw ArchiveFormatException("TAR: malformed pax extended header record", offset + at)
                }
                val body = digitsEnd + 1
                var equals = body
                while (equals < end - 1 && bytes[equals].toInt() != '='.code) equals++
                if (equals == body || equals >= end - 1) {
                    throw ArchiveFormatException("TAR: pax record has no keyword", offset + at)
                }
                val key = decodeUtf8(bytes.copyOfRange(body, equals), "keyword", offset + body)
                val value = bytes.copyOfRange(equals + 1, (end - 1).toInt())
                when (key) {
                    "GNU.sparse.offset" -> offsets.add(decodeUtf8(value, key, offset + equals + 1))
                    "GNU.sparse.numbytes" -> sizes.add(decodeUtf8(value, key, offset + equals + 1))
                    else -> values[key] = value
                }
                at = end.toInt()
            }
            return PaxRecords(values, offsets, sizes)
        }

        private fun decodeUtf8(bytes: ByteArray, key: String, offset: Long): String = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw ArchiveFormatException("TAR: pax value for '$key' is not UTF-8", offset)
        }
    }
}

/** Parse a pax decimal integer such as `size`. */
internal fun paxNumber(text: String, key: String, offset: Long): Long {
    if (text.isEmpty() || text.any { it !in '0'..'9' }) {
        throw ArchiveFormatException("TAR: pax $key '$text' is not a nonnegative decimal", offset)
    }
    return text.toLongOrNull() ?: throw ArchiveFormatException("TAR: pax $key '$text' overflows Long", offset)
}

/** Parse a pax time such as `1700000000.123456` or `-1.5`, keeping up to nanoseconds; more digits are cut. */
internal fun paxTime(text: String, key: String, offset: Long): ArchiveTime {
    val negative = text.startsWith("-")
    val digits = if (negative) text.substring(1) else text
    val point = digits.indexOf('.')
    val whole = if (point < 0) digits else digits.substring(0, point)
    val fraction = if (point < 0) "" else digits.substring(point + 1)
    if (whole.isEmpty() || (whole + fraction).any { it !in '0'..'9' }) {
        throw ArchiveFormatException("TAR: pax $key '$text' is not a decimal time", offset)
    }
    val seconds = whole.toLongOrNull() ?: throw ArchiveFormatException("TAR: pax $key '$text' overflows Long", offset)
    val nanos = fraction.take(9).padEnd(9, '0').toInt()
    return when {
        !negative -> ArchiveTime(seconds, nanos)
        nanos == 0 -> ArchiveTime(-seconds)
        // -1.25 is two seconds before zero plus 0.75: floor the seconds, keep the fraction positive.
        else -> ArchiveTime(-seconds - 1, 1_000_000_000 - nanos)
    }
}

/**
 * The metadata a TAR header and its pax records give beyond the name, type, size and mode:
 * times at the precision stored, owner ids and names, device numbers for character and block
 * devices, and `SCHILY.xattr.*` extended attributes. pax values win over header fields.
 * Only the modification time is checked strictly, as before: these other fields are
 * informational, so a malformed one reads as absent rather than failing the listing, and
 * owner names that are not valid UTF-8 are decoded with replacement characters.
 */
internal fun ArchiveEntry.Builder.tarMetadata(header: ByteArray, pax: PaxRecords, type: Char, at: Long) {
    val posix = TarHeader.usesUstarPrefix(header)
    val gnu = header.size >= TarHeader.SIZE && header.decodeToString(257, 263) == "ustar " && header[263].toInt() == ' '.code
    fun <T> lenient(read: () -> T?): T? = try { read() } catch (_: io.github.yuroyami.archivekodec.base.ArchiveException) { null }
    fun paxOrNull(key: String) = pax.text(key, at)?.let { paxTime(it, key, at) }
    // Old GNU headers keep atime and ctime where ustar keeps its prefix; zero means unset there.
    fun gnuTime(offset: Int) = if (gnu) lenient { optionalNumeric(header, offset, 12, at) }?.takeIf { it != 0L }?.let { ArchiveTime(it) } else null
    lastModified = paxOrNull("mtime") ?: optionalNumeric(header, 136, 12, at)?.let { ArchiveTime(it) }
    lastAccessed = lenient { paxOrNull("atime") } ?: gnuTime(345)
    statusChanged = lenient { paxOrNull("ctime") } ?: gnuTime(357)
    uid = lenient { pax.text("uid", at)?.let { paxNumber(it, "uid", at) } } ?: lenient { optionalNumeric(header, 108, 8, at) }
    gid = lenient { pax.text("gid", at)?.let { paxNumber(it, "gid", at) } } ?: lenient { optionalNumeric(header, 116, 8, at) }
    fun headerText(offset: Int) = if (posix || gnu) cString(header, offset, 32).takeIf { it.isNotEmpty() }?.decodeToString() else null
    ownerName = pax.values["uname"]?.decodeToString() ?: headerText(265)
    groupName = pax.values["gname"]?.decodeToString() ?: headerText(297)
    if ((type == '3' || type == '4') && (posix || gnu)) {
        deviceMajor = lenient { optionalNumeric(header, 329, 8, at) }
        deviceMinor = lenient { optionalNumeric(header, 337, 8, at) }
    }
    val attributes = pax.values.filterKeys { it.startsWith(XATTR) && it.length > XATTR.length }
    if (attributes.isNotEmpty()) xattrs = attributes.mapKeys { it.key.substring(XATTR.length) }
}

private const val XATTR = "SCHILY.xattr."

/** The Unix file type a TAR type flag names: 0x2000 for a character device, 0x6000 block, 0x1000 FIFO. */
internal fun tarSpecialType(type: Char): Int? = when (type) {
    '3' -> 0x2000
    '4' -> 0x6000
    '6' -> 0x1000
    else -> null
}

/**
 * Where a sparse member's stored regions belong in its expanded content. Stored bytes are
 * consecutive at the entry's data offset; the gaps between regions read as zeros.
 */
internal class SparseMap(val realSize: Long, val offsets: LongArray, val lengths: LongArray) {
    val storedSize: Long get() = lengths.sum()

    companion object {
        /** Check ordering and bounds, so [TarReader] can expand the map without further checks. */
        fun of(realSize: Long, offsets: List<Long>, lengths: List<Long>, storedSize: Long, headerOffset: Long): SparseMap {
            if (offsets.size != lengths.size) {
                throw ArchiveFormatException("TAR: sparse map has ${offsets.size} offsets but ${lengths.size} sizes", headerOffset)
            }
            if (realSize < 0) throw ArchiveFormatException("TAR: negative sparse file size", headerOffset)
            var end = 0L
            var stored = 0L
            for (i in offsets.indices) {
                val start = offsets[i]
                val length = lengths[i]
                if (start < end || length < 0 || length > realSize - start) {
                    throw ArchiveFormatException("TAR: sparse region $i at $start of $length bytes is out of order or past $realSize", headerOffset)
                }
                end = start + length
                stored += length
            }
            if (stored != storedSize) {
                throw ArchiveFormatException("TAR: sparse regions hold $stored bytes but the member stores $storedSize", headerOffset)
            }
            return SparseMap(realSize, offsets.toLongArray(), lengths.toLongArray())
        }
    }
}

/** A position in the expanded content of a sparse member: at a [hole], or at a [run] of stored bytes. */
internal class SparseCursor(private val map: SparseMap) {
    private var position = 0L
    private var region = 0

    init {
        advance(0)
    }

    /** Zeros from here to the next stored region or the end; 0 at stored data. */
    val hole: Long get() = (if (region < map.offsets.size) map.offsets[region] else map.realSize) - position

    /** Stored bytes from here to the end of their region, when [hole] is 0. */
    val run: Long get() = if (region < map.offsets.size) map.offsets[region] + map.lengths[region] - position else 0L

    fun advance(count: Int) {
        position += count
        while (region < map.offsets.size && position >= map.offsets[region] + map.lengths[region]) region++
    }
}
