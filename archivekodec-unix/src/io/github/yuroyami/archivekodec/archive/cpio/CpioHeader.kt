package io.github.yuroyami.archivekodec.archive.cpio

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException

/** The hard-link group of a cpio record: its device and inode, and which header form names them. */
internal data class CpioLinkKey(val short: Boolean, val major: Long, val minor: Long, val inode: Long)

/**
 * One cpio record header of any dialect, for the seeking and the forward reader. Read [sizeAt]
 * bytes at the record's start, [parse] them, then read [nameSize] bytes of name.
 */
internal class CpioHeader private constructor(
    /** Where the record starts. */
    private val at: Long,
    /** The bytes the header takes. */
    val headerSize: Int,
    val mode: Long, private val mtime: Long, val size: Long, val nameSize: Long,
    /** A crc record's byte sum of its data, or null. */
    val checksum: Long?,
    /** Set when the record says that its file has more than one link. */
    val link: CpioLinkKey?,
    private val owner: CpioOwner,
    private val dialect: Dialect,
) {
    private enum class Dialect { NEWC, ODC, BINARY }

    val nameStart: Long get() = at + headerSize
    val isDirectory: Boolean get() = mode and 0xF000L == 0x4000L
    val modeOffset: Long get() = at + when (dialect) { Dialect.NEWC -> 14; Dialect.ODC -> 18; Dialect.BINARY -> 6 }
    val checksumOffset: Long get() = if (dialect == Dialect.NEWC) at + 102 else at

    /** The bytes to skip between the name and the data. */
    val namePadding: Long get() = when (dialect) {
        Dialect.NEWC -> -(nameStart + nameSize) and 3L
        Dialect.ODC -> 0
        Dialect.BINARY -> nameSize and 1
    }

    /** The bytes to skip after the data. */
    val dataPadding: Long get() = when (dialect) {
        Dialect.NEWC -> -size and 3L
        Dialect.ODC -> 0
        Dialect.BINARY -> size and 1
    }

    /** The name in the [stored] name field, without its terminator. */
    fun name(stored: ByteArray): ByteArray {
        if (stored.last().toInt() != 0) throw ArchiveFormatException("cpio: missing name terminator", nameStart)
        return stored.copyOf(stored.indexOf(0))
    }

    /** True when [name] ends the archive; a trailer with data or a wrong sum is refused. */
    fun isTrailer(name: ByteArray): Boolean {
        if (!name.contentEquals(TRAILER)) return false
        val sizeOffset = at + when (dialect) { Dialect.NEWC -> 54; Dialect.ODC -> 65; Dialect.BINARY -> 22 }
        if (size != 0L) throw ArchiveFormatException("cpio: trailer has a data body", sizeOffset, "TRAILER!!!")
        checkSum("TRAILER!!!", 0)
        return true
    }

    /** Fail when a crc record's sum differs from [actual], the sum of the data of the entry [name]. */
    fun checkSum(name: String?, actual: Long) {
        if (checksum != null && actual != checksum) {
            throw ArchiveFormatException("cpio: byte-sum checksum mismatch (expected $checksum, got $actual)", checksumOffset, name)
        }
    }

    /** The record as an entry with its data at [dataStart]. */
    fun entry(nameBytes: ByteArray, decoder: ArchiveNameDecoder, dataStart: Long): ArchiveEntry =
        ArchiveEntry(decoder.decodeStoredName(nameBytes, nameStart), if (isDirectory) 0L else size, isDirectory) {
            lastModifiedEpochSeconds = mtime
            unixMode = mode.toInt()
            owner.applyTo(this, mode)
        }.withNameBytes(nameBytes).locatedAt(dataStart)

    companion object {
        private val TRAILER = "TRAILER!!!".encodeToByteArray()

        /** The longest name field read into memory: 64 KiB. */
        private const val MAX_NAME = 64 * 1024

        /** The size of the header at [at] that starts with [prefix], the first six bytes or what there is of them. */
        fun sizeAt(prefix: ByteArray, at: Long): Int = when {
            isBinaryCpioMagic(prefix) -> 26
            prefix.size < 6 -> throw ArchiveFormatException("cpio: truncated header magic", at)
            else -> when (prefix.decodeToString()) {
                "070701", "070702" -> 110
                "070707" -> 76
                else -> throw ArchiveFormatException("cpio: unrecognized header magic", at)
            }
        }

        /** Parse the [bytes] of a header that starts at [at]. */
        fun parse(bytes: ByteArray, at: Long): CpioHeader = when (bytes.size) {
            110 -> newc(bytes, at)
            76 -> odc(bytes, at)
            else -> binary(bytes, at)
        }.also {
            if (it.nameSize < 1) throw ArchiveFormatException("cpio: empty name field", it.nameStart)
            if (it.nameSize > MAX_NAME) throw ArchiveFormatException("cpio: name field of ${it.nameSize} bytes is too long", it.nameStart)
        }

        /** newc and crc: the magic and 13 fields of eight hex digits; name and data are padded to four bytes. */
        private fun newc(b: ByteArray, at: Long): CpioHeader {
            fun field(i: Int): Long = number(b, 6 + i * 8, 8, 16, at)
            return CpioHeader(
                at, 110, mode = field(1), mtime = field(5), size = field(6), nameSize = field(11),
                checksum = if (b[5] == '2'.code.toByte()) field(12) else null,
                link = if (field(4) > 1) CpioLinkKey(false, field(7), field(8), field(0)) else null,
                owner = CpioOwner.lenient { CpioOwner(field(2), field(3), field(9), field(10)) }, dialect = Dialect.NEWC,
            )
        }

        /** odc: octal fields, no padding. */
        private fun odc(b: ByteArray, at: Long): CpioHeader {
            fun field(offset: Int, width: Int = 6): Long = number(b, offset, width, 8, at)
            return CpioHeader(
                at, 76, mode = field(18), mtime = field(48, 11), size = field(65, 11), nameSize = field(59), checksum = null,
                link = if (field(36) > 1) CpioLinkKey(true, field(6), 0, field(12)) else null,
                owner = CpioOwner.lenient { field(42).let { rdev -> CpioOwner(field(24), field(30), rdev / 256, rdev % 256) } },
                dialect = Dialect.ODC,
            )
        }

        /**
         * Old binary cpio: thirteen 16-bit words in the byte order of the magic, with the time and
         * the size as two words each, most significant first. Name and data are padded to two bytes.
         */
        private fun binary(b: ByteArray, at: Long): CpioHeader {
            val littleEndian = b[0] == 0xc7.toByte()
            fun word(i: Int): Long {
                val first = b[2 * i].toInt() and 0xFF
                val second = b[2 * i + 1].toInt() and 0xFF
                return (if (littleEndian) (second shl 8) or first else (first shl 8) or second).toLong()
            }
            return CpioHeader(
                at, 26, mode = word(3), mtime = (word(8) shl 16) or word(9), size = (word(11) shl 16) or word(12), nameSize = word(10),
                checksum = null, link = if (word(6) > 1) CpioLinkKey(true, word(1), 0, word(2)) else null,
                owner = CpioOwner(word(4), word(5), word(7) / 256, word(7) % 256), dialect = Dialect.BINARY,
            )
        }

        private fun number(b: ByteArray, off: Int, len: Int, radix: Int, headerOffset: Long): Long {
            var v = 0L
            for (i in off until off + len) {
                val d = when (val c = b[i].toInt() and 255) {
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
