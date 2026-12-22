package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.text.CharacterCodingException

/**
 * What a TAR writer emits for one [EntrySpec]: the [header] records (a pax `x` record when
 * ustar cannot hold everything, then the ustar header), the sparse map that starts a sparse
 * member's data, and the data [regions] stored from the entry's [size] bytes.
 */
internal class TarPlan(
    val header: ByteArray,
    val sparseMap: ByteArray,
    /** Offset and length pairs of the stored data; null for a dense member that stores all [size] bytes. */
    val regions: LongArray?,
    /** The bytes read from the entry's data. */
    val size: Long,
    /** The bytes after the header, before padding: the sparse map and the stored data. */
    val storedSize: Long,
)

/**
 * The pax writer: an [EntrySpec] as ustar where it fits and
 * pax records where it does not, as GNU tar and bsdtar write `--format=pax`.
 */
internal object TarEntryWriter {
    private const val MAX_OCTAL_7 = 0x1FFFFFL // seven octal digits, the uid, gid and device fields
    private const val MAX_FIELD_NAME = 100
    private const val MAX_OWNER_NAME = 31

    /**
     * Plan [entry]'s records, checking everything before a byte is written.
     * @throws ArchiveFormatException for a name or link TAR cannot hold, a socket, or, when
     *   [strict], metadata TAR drops.
     */
    fun plan(entry: EntrySpec, strict: Boolean): TarPlan {
        if (entry.type == EntryType.SOCKET) throw ArchiveFormatException("TAR cannot hold a socket", entryName = entry.name)
        if (entry.type == EntryType.FILE) entry.knownSize("TAR")
        if (strict) {
            val dropped = listOfNotNull(
                "windowsAttributes".takeIf { entry.windowsAttributes != null },
                "method".takeIf { entry.method != null },
            )
            if (dropped.isNotEmpty()) {
                throw ArchiveFormatException("TAR cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
            }
        }
        val isDirectory = entry.type == EntryType.DIRECTORY
        val name = if (isDirectory && !entry.name.endsWith('/')) entry.name + "/" else entry.name
        val encoded = TarWriter.encodeName(name, isDirectory)
        val pax = LinkedHashMap<String, ByteArray>()
        fun text(key: String, value: String) { pax[key] = value.encodeToByteArray() }

        val type = when (entry.type) {
            EntryType.FILE -> '0'
            EntryType.HARD_LINK -> '1'
            EntryType.SYMBOLIC_LINK -> '2'
            EntryType.CHARACTER_DEVICE -> '3'
            EntryType.BLOCK_DEVICE -> '4'
            EntryType.DIRECTORY -> '5'
            EntryType.FIFO -> '6'
            EntryType.SOCKET -> error("refused above")
        }
        val mode = entry.mode ?: when (entry.type) {
            EntryType.DIRECTORY -> 0x1ED
            EntryType.SYMBOLIC_LINK -> 0x1FF
            else -> 0x1A4
        }

        // Sparse files: pax 1.0, the map at the start of the data, the real name and size in pax.
        var headerName = encoded
        var sparseMap = ByteArray(0)
        var regions: LongArray? = null
        var stored = if (entry.type == EntryType.FILE) entry.size else 0L
        val holes = entry.holes
        if (holes.isNotEmpty() && entry.type == EntryType.FILE) {
            // GNU tar reads each region's data in whole 512-byte records, libarchive reads them end
            // to end: they agree when every region but the last starts and ends on a record, as GNU
            // tar writes them. So holes shrink to whole records; the zeros cut off are stored.
            val list = ArrayList<Long>()
            var at = 0L
            for (hole in holes) {
                val start = (hole.offset + 511) and -512L
                val end = if (hole.offset + hole.length == entry.size) entry.size else (hole.offset + hole.length) and -512L
                if (end <= start) continue
                if (start > at) { list += at; list += start - at }
                at = end
            }
            if (at < entry.size) { list += at; list += entry.size - at }
            // GNU tar ends every map with an empty region at the end of the file.
            list += entry.size; list += 0L
            regions = list.toLongArray()
            val map = StringBuilder().append(regions.size / 2).append('\n')
            for (value in regions) map.append(value).append('\n')
            val mapBytes = map.toString().encodeToByteArray()
            sparseMap = mapBytes.copyOf(((mapBytes.size + 511) and -512))
            stored = sparseMap.size.toLong() + (0 until regions.size / 2).sumOf { regions[2 * it + 1] }
            text("GNU.sparse.major", "1")
            text("GNU.sparse.minor", "0")
            pax["GNU.sparse.name"] = encoded
            text("GNU.sparse.realsize", entry.size.toString())
            // The header names a stand-in, which only readers without pax 1.0 extract.
            val slash = name.lastIndexOf('/')
            val base = utf8Prefix(name.substring(slash + 1).encodeToByteArray(), 80)
            headerName = (if (slash >= 0) name.substring(0, slash + 1) else "").encodeToByteArray() +
                "GNUSparseFile.0/".encodeToByteArray() + base
            if (split(headerName) == null && headerName.size > MAX_FIELD_NAME) headerName = "GNUSparseFile.0/".encodeToByteArray() + base
        }

        val parts = split(headerName)
        val fieldName: ByteArray
        val prefix: ByteArray
        if (parts != null) {
            prefix = parts.first; fieldName = parts.second
            // A ustar field is read in the reader's locale; pax says UTF-8, as GNU tar writes it.
            if (!isAscii(headerName) && "GNU.sparse.name" !in pax) pax["path"] = headerName
        } else {
            pax["path"] = headerName
            prefix = ByteArray(0); fieldName = utf8Prefix(headerName, MAX_FIELD_NAME)
        }

        var link = ByteArray(0)
        entry.linkTarget?.let { target ->
            if ('\u0000' in target) throw ArchiveFormatException("TAR: the link target contains NUL", entryName = entry.name)
            val bytes = utf8(target, entry.name, "link target")
            if (bytes.size > MAX_FIELD_NAME || !isAscii(bytes)) {
                pax["linkpath"] = bytes
                link = utf8Prefix(bytes, MAX_FIELD_NAME)
            } else {
                link = bytes
            }
        }

        if (stored > TarWriter.MAX_USTAR_SIZE) text("size", stored.toString())
        val uid = entry.uid ?: 0L
        val gid = entry.gid ?: 0L
        if (uid > MAX_OCTAL_7) text("uid", uid.toString())
        if (gid > MAX_OCTAL_7) text("gid", gid.toString())
        val uname = entry.ownerName?.let { owner(it, entry.name) } ?: ByteArray(0)
        val gname = entry.groupName?.let { owner(it, entry.name) } ?: ByteArray(0)
        if (uname.size > MAX_OWNER_NAME || !isAscii(uname)) pax["uname"] = uname
        if (gname.size > MAX_OWNER_NAME || !isAscii(gname)) pax["gname"] = gname
        val mtime = entry.lastModified ?: ArchiveTime(0)
        if (mtime.nanoseconds != 0 || mtime.epochSeconds !in 0..TarWriter.MAX_USTAR_SIZE) text("mtime", paxTime(mtime))
        entry.lastAccessed?.let { text("atime", paxTime(it)) }
        entry.statusChanged?.let { text("ctime", paxTime(it)) }
        entry.created?.let { text("LIBARCHIVE.creationtime", paxTime(it)) }
        entry.comment?.let { pax["comment"] = utf8(it, entry.name, "comment") }
        for ((key, value) in entry.xattrs) {
            if (key.isEmpty() || '=' in key || '\u0000' in key || '\n' in key) {
                throw ArchiveFormatException("TAR: the xattr name \"$key\" cannot be a pax keyword", entryName = entry.name)
            }
            pax["SCHILY.xattr.$key"] = value
        }

        val out = ByteArrayBuilder(1536)
        if (pax.isNotEmpty()) {
            val records = ByteArrayBuilder(256)
            for ((key, value) in pax) records.append(record(key, value))
            val bytes = records.takeByteArray()
            out.append(header("././@PaxHeader".encodeToByteArray(), ByteArray(0), 'x', 0x1A4, 0, 0, bytes.size.toLong(), 0,
                ByteArray(0), ByteArray(0), ByteArray(0), 0, 0))
            out.append(bytes)
            pad(out)
        }
        val device = entry.type == EntryType.CHARACTER_DEVICE || entry.type == EntryType.BLOCK_DEVICE
        out.append(header(
            fieldName, prefix, type, mode,
            if (uid > MAX_OCTAL_7) 0 else uid, if (gid > MAX_OCTAL_7) 0 else gid,
            if (stored > TarWriter.MAX_USTAR_SIZE) 0 else stored,
            mtime.epochSeconds.coerceIn(0, TarWriter.MAX_USTAR_SIZE),
            link, if (uname.size > MAX_OWNER_NAME) ByteArray(0) else uname, if (gname.size > MAX_OWNER_NAME) ByteArray(0) else gname,
            if (device) entry.deviceMajor ?: 0 else 0, if (device) entry.deviceMinor ?: 0 else 0,
        ))
        return TarPlan(out.takeByteArray(), sparseMap, regions, if (entry.type == EntryType.FILE) entry.size else 0L, stored)
    }

    /**
     * Write [entry]'s records and data: the header, the sparse map, then the stored regions, the
     * holes between checked to be zero, then the padding to a 512-byte record.
     * @throws ArchiveFormatException when the data ends early or runs past the size, or a hole holds a nonzero byte.
     */
    fun write(entry: EntrySpec, plan: TarPlan, buffer: ByteArray, sink: ByteSink) {
        val source = entry.openData()
        sink.write(plan.header, 0, plan.header.size)
        copyData(entry.name, plan, source, buffer, sink)
    }

    private fun copyData(name: String, plan: TarPlan, source: ByteSource, buffer: ByteArray, sink: ByteSink) {
        if (plan.sparseMap.isNotEmpty()) sink.write(plan.sparseMap, 0, plan.sparseMap.size)
        val regions = plan.regions
        var region = 0
        var position = 0L
        while (position < plan.size) {
            val asked = minOf(buffer.size.toLong(), plan.size - position).toInt()
            val n = source.read(buffer, 0, asked)
            if (n < 0) throw ArchiveFormatException("TAR: '$name' ended after $position of ${plan.size} bytes", entryName = name)
            FailStop.checkRead(n, asked, "TAR", name)
            if (regions == null) {
                sink.write(buffer, 0, n)
            } else {
                // Each byte is in a stored region or in a hole.
                var at = 0
                while (at < n) {
                    val here = position + at
                    while (region < regions.size / 2 && regions[2 * region] + regions[2 * region + 1] <= here) region++
                    val start = if (region < regions.size / 2) regions[2 * region] else Long.MAX_VALUE
                    if (here >= start) {
                        val take = minOf((start + regions[2 * region + 1] - here), (n - at).toLong()).toInt()
                        sink.write(buffer, at, take)
                        at += take
                    } else {
                        val take = minOf(start - here, (n - at).toLong()).toInt()
                        for (i in at until at + take) {
                            if (buffer[i].toInt() != 0) {
                                throw ArchiveFormatException("TAR: '$name' has a nonzero byte at ${position + i} inside a hole", entryName = name)
                            }
                        }
                        at += take
                    }
                }
            }
            position += n
        }
        if (plan.size > 0 && source.read(buffer, 0, 1) >= 0) {
            throw ArchiveFormatException("TAR: '$name' has more data than its size ${plan.size}", entryName = name)
        }
        val padding = ((512 - (plan.storedSize and 511)) and 511).toInt()
        if (padding > 0) sink.write(ByteArray(padding), 0, padding)
    }

    /** The ustar split of [encoded] into prefix and name, or null when it fits neither way. */
    private fun split(encoded: ByteArray): Pair<ByteArray, ByteArray>? {
        if (encoded.size <= MAX_FIELD_NAME) return ByteArray(0) to encoded
        if (encoded.size > 256) return null
        val at = (encoded.lastIndex downTo 1).firstOrNull {
            encoded[it].toInt() == 47 && it <= 155 && encoded.size - it - 1 in 1..MAX_FIELD_NAME
        } ?: return null
        return encoded.copyOfRange(0, at) to encoded.copyOfRange(at + 1, encoded.size)
    }

    /** At most [max] bytes of the UTF-8 [bytes], cut before a continuation byte. */
    private fun utf8Prefix(bytes: ByteArray, max: Int): ByteArray {
        if (bytes.size <= max) return bytes
        var end = max
        while (end > 0 && bytes[end].toInt() and 0xC0 == 0x80) end--
        return bytes.copyOf(end)
    }

    private fun utf8(text: String, name: String, what: String): ByteArray = try {
        text.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (error: CharacterCodingException) {
        throw ArchiveFormatException("TAR: the $what is not valid Unicode", entryName = name, cause = error)
    }

    private fun owner(text: String, name: String): ByteArray {
        if ('\u0000' in text || '\n' in text) throw ArchiveFormatException("TAR: an owner or group name contains NUL or a newline", entryName = name)
        return utf8(text, name, "owner or group name")
    }

    /** A pax time: seconds, and the fraction when there is one, trailing zeros dropped. */
    internal fun paxTime(time: ArchiveTime): String {
        val seconds = time.epochSeconds
        val nanos = time.nanoseconds
        if (nanos == 0) return seconds.toString()
        return if (seconds >= 0) "$seconds." + nanos.toString().padStart(9, '0').trimEnd('0')
        // -1.5 s is epochSeconds -2 and 500000000 ns: the value is -(1 + 0.5).
        else "-${-(seconds + 1)}." + (1_000_000_000 - nanos).toString().padStart(9, '0').trimEnd('0')
    }

    /** One pax record, `length key=value\n`, whose length counts the whole record and itself. */
    private fun record(key: String, value: ByteArray): ByteArray {
        val keyBytes = key.encodeToByteArray()
        val body = keyBytes.size + value.size + 3 // space, '=', newline
        var length = body + 1
        while (length.toString().length + body != length) length = length.toString().length + body
        val out = ByteArrayBuilder(length)
        out.append(length.toString().encodeToByteArray())
        out.append(32)
        out.append(keyBytes)
        out.append(61)
        out.append(value)
        out.append(10)
        return out.takeByteArray()
    }

    private fun header(
        name: ByteArray, prefix: ByteArray, type: Char, mode: Int, uid: Long, gid: Long, size: Long, time: Long,
        link: ByteArray, uname: ByteArray, gname: ByteArray, major: Long, minor: Long,
    ): ByteArray {
        val bytes = ByteArray(512)
        name.copyInto(bytes)
        octal(bytes, 100, 8, mode.toLong())
        octal(bytes, 108, 8, uid)
        octal(bytes, 116, 8, gid)
        octal(bytes, 124, 12, size)
        octal(bytes, 136, 12, time)
        bytes.fill(32, 148, 156)
        bytes[156] = type.code.toByte()
        link.copyInto(bytes, 157)
        "ustar\u0000".encodeToByteArray().copyInto(bytes, 257)
        bytes[263] = 48
        bytes[264] = 48
        uname.copyInto(bytes, 265)
        gname.copyInto(bytes, 297)
        octal(bytes, 329, 8, major)
        octal(bytes, 337, 8, minor)
        prefix.copyInto(bytes, 345)
        var checksum = 0L
        for (byte in bytes) checksum += byte.toLong() and 255L
        octal(bytes, 148, 7, checksum) // Six octal digits, NUL, then the existing space.
        return bytes
    }

    /** [value] as width - 1 octal digits and a NUL, or GNU's base-256 when it needs more digits. */
    private fun octal(bytes: ByteArray, start: Int, width: Int, value: Long) {
        if (value ushr (3 * (width - 1)) != 0L) {
            bytes[start] = 0x80.toByte()
            var rest = value
            for (index in start + width - 1 downTo start + 1) {
                bytes[index] = rest.toByte()
                rest = rest ushr 8
            }
            return
        }
        var rest = value
        for (index in start + width - 2 downTo start) {
            bytes[index] = (48 + (rest and 7).toInt()).toByte()
            rest = rest ushr 3
        }
        bytes[start + width - 1] = 0
    }

    private fun pad(out: ByteArrayBuilder) {
        repeat((512 - (out.size and 511)) and 511) { out.append(0) }
    }
}

private fun isAscii(bytes: ByteArray): Boolean = bytes.all { it >= 0 }
