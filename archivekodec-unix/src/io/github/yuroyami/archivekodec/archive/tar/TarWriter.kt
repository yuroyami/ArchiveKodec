package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.checkedArraySize
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.text.CharacterCodingException

/**
 * Writes pax TAR archives (POSIX.1-2001), as GNU tar and bsdtar write `--format=pax`: ustar
 * headers, 512-byte data padding and two zero records at the end. Compress the result
 * separately to produce `.tar.gz`, or give [TarStreamWriter] a compressor's sink.
 *
 * Names are preserved, not sanitized for extraction. A name with an embedded NUL or malformed
 * Unicode is refused, and so is a file name that ends in a slash; a directory gains one.
 *
 * It holds files, directories, symbolic and hard links, character and block devices and FIFOs,
 * and refuses sockets. A pax `x` record comes before a header that ustar cannot hold:
 * - `path` and `linkpath` past the ustar fields, or not ASCII;
 * - `size` from 8 GiB, `uid` and `gid` past seven octal digits, `uname` and `gname` past 31 bytes;
 * - `mtime` with nanoseconds or outside 1970 to 2242, `atime` and `ctime` when set, and
 *   `LIBARCHIVE.creationtime` for the creation time;
 * - `comment`, and each extended attribute as `SCHILY.xattr.<name>`.
 *
 * Device numbers past seven octal digits use GNU's base-256 form. A sparse file
 * ([EntrySpec.holes]) is written as GNU sparse 1.0, its map at the start of its data and its name
 * and size in `GNU.sparse.name` and `GNU.sparse.realsize`. Holes must hold zeros.
 *
 * A missing time is written as 0 and a missing mode as 0644 (0755 for a directory, 0777 for a
 * link), so the same entries give the same bytes. TAR drops [EntrySpec.windowsAttributes] and
 * [EntrySpec.method], which a strict writer refuses instead.
 */
public object TarWriter {
    /**
     * Write [entries] in memory and return the archive.
     *
     * @throws ArchiveFormatException for an invalid name or link target, a socket, data that ends
     *   before or runs past its size, a nonzero byte in a hole, or, when strict, metadata TAR drops.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(entries: List<EntrySpec>, options: TarWriteOptions = TarWriteOptions.DEFAULT): ByteArray {
        checkedArraySize(END_SIZE + 512L * entries.size) // Before a list that cannot fit is walked.
        val plan = Plan(entries, options)
        val out = ByteArrayBuilder(checkedArraySize(plan.size))
        plan.writeTo { bytes, offset, length -> out.append(bytes, offset, length) }
        return out.takeByteArray()
    }

    /**
     * Write [entries] to [sink], reading each entry's data as it goes, and return the archive's
     * size. Every entry is checked before a byte is written. Throws as the in-memory [write] does,
     * and for a failure of the data or the sink, which leaves the archive incomplete.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(entries: List<EntrySpec>, sink: ByteSink, options: TarWriteOptions = TarWriteOptions.DEFAULT): Long {
        val plan = Plan(entries, options)
        plan.writeTo(sink)
        return plan.size
    }

    private class Plan(private val entries: List<EntrySpec>, options: TarWriteOptions) {
        private val plans = entries.map { TarEntryWriter.plan(it, options.strict) }
        val size: Long = END_SIZE + plans.sumOf { it.header.size + align512(it.storedSize) }

        fun writeTo(sink: ByteSink) {
            val buffer = ByteArray(64 * 1024)
            for ((index, plan) in plans.withIndex()) TarEntryWriter.write(entries[index], plan, buffer, sink)
            sink.write(ByteArray(END_SIZE), 0, END_SIZE)
        }
    }

    internal fun encodeName(name: String, isDirectory: Boolean): ByteArray {
        if (name.isEmpty() || '\u0000' in name || !isDirectory && name.endsWith('/')) {
            throw ArchiveFormatException("TAR: invalid member name or directory spelling on a regular file", entryName = name)
        }
        return try {
            name.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw ArchiveFormatException("TAR: filename is not valid Unicode", entryName = name, cause = error)
        }
    }

    /** The largest size the 12-byte octal field holds: 11 digits. */
    internal const val MAX_USTAR_SIZE = 0x1FFFFFFFFL

    /** The two zero records that end an archive. */
    internal const val END_SIZE = 1024

    private fun align512(size: Long): Long = (size + 511) and -512L
}
