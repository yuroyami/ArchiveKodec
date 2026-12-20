/*
 * Header parsing follows Lhasa's lib/lha_file_header.c and lib/ext_header.c
 * (https://github.com/fragglet/lhasa), Copyright (c) 2011, 2012, Simon Howard, ISC license;
 * the full notice is in LhaDecoders.kt and the NOTICE file.
 */
package io.github.yuroyami.archivekodec.archive.lha

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyInto
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.DosTime
import kotlin.jvm.JvmField

/**
 * LHA/LZH reader (`.lzh`, `.lha`, LArc `.lzs`), for archives made by LHarc, LHA, LHA for UNIX,
 * UNLHA32, LArc and their kin. Members follow one another, each a level 0, 1, 2 or 3 header
 * and its data, until a zero byte or the end of the input.
 *
 * Methods: `-lh0-`, `-lz4-` and PMarc's `-pm0-` (stored), `-lh1-` (adaptive Huffman, 4 KiB
 * window), `-lh2-` (adaptive Huffman, 8 KiB window), `-lh4-`, `-lh5-`, `-lh6-`, `-lh7-` (static Huffman blocks, 4 to 64 KiB windows),
 * `-lhx-` (UNLHA32, 1 MiB window), `-lk7-` (LHARK), LArc's `-lzs-` and `-lz5-`, PMarc's `-pm1-`
 * (16 KiB history) and `-pm2-` (8 KiB history), and `-lhd-` (a directory). `-lh3-` is listed
 * but refused on read. Every read checks the CRC-16.
 *
 * Names come from the header, its extended filename and path headers, and a leading `/` is
 * dropped. A `\` in a level 0 or 1 header's name, and 0xFF in an extended path header, read
 * as `/`; a `\` in an extended filename or path header is kept, since it is the second byte of
 * many Shift_JIS characters (PathGuard still treats it as a separator when extracting). Names are
 * decoded with [nameDecoder] (valid UTF-8,
 * else CP437, by default; Japanese archives often hold Shift_JIS names, which need a decoder
 * of your own). UNLHA32's UTF-16 file and directory names (extended headers 0x44 and 0x45)
 * take the place of the others when present. Text after a NUL in a level 0 or 1 name (Amiga LHA) is the [ArchiveEntry.comment].
 * Directories are listed with a trailing slash. A Unix
 * symbolic link (`-lhd-` with a link mode, named `link|target`) is listed with its
 * [ArchiveEntry.linkTarget] and reads as its target text. Times are the DOS time of level 0 and
 * 1 headers (read as UTC), the Unix time of level 2 and 3 headers or of the Unix extension, and
 * the Windows times when present; Unix modes, owners and names are exposed. A self-extracting
 * archive, whose first header follows an executable, is read from the first header that parses
 * in its first MiB; the sniffer does not look past the start, so open it as `lha`.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class LhaReader(
    source: RandomAccessSource,
    private val nameDecoder: ArchiveNameDecoder,
    override val limits: ArchiveLimits,
) : ArchiveReader {
    public constructor(source: RandomAccessSource, limits: ArchiveLimits) : this(source, ArchiveNameDecoder.UTF8_OR_CP437, limits)
    public constructor(source: RandomAccessSource) : this(source, ArchiveLimits.DEFAULT)

    private class Item(val method: String, val offset: Long, val length: Long, val crc: Int, val target: ByteArray?)

    private class Listing(val entries: List<ArchiveEntry>, val items: List<Item>)

    private val ownedSource = ReaderSource<Listing>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    override val format: ArchiveFormat = ArchiveFormat.LHA

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "LhaReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = listing().entries

    private fun listing(): Listing = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, "LHA")
        val item = listing.items[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            when {
                item.target != null -> item.target.copyOf()
                listed.isDirectory -> ByteArray(0)
                else -> {
                    requireByteArraySize(listed.size, item.offset)
                    val out = ByteArrayBuilder(minOf(listed.size, 1L shl 20).toInt(), listed.size.toInt())
                    decode(item, listed.size, { b, o, n -> out.append(b, o, n) }, limits)
                    out.takeByteArray()
                }
            }
        }
    }

    /** Stream a member through its decoder to [sink]; memory is the method's window. */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, "LHA")
        val item = listing.items[listed.slotIn(this)]
        if (item.target != null || listed.isDirectory) return super.read(listed, sink, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            decode(item, listed.size, sink, limits)
        }
    }

    private fun decode(item: Item, size: Long, sink: ByteSink, limits: ArchiveLimits): Long {
        source.requireRange(item.offset, item.length)
        limits.checkRatio(item.length, size)
        val input = RangeSource(source, item.offset, item.offset + item.length)
        val stored = item.method == "-lh0-" || item.method == "-lz4-" || item.method == "-pm0-"
        val method: LhaMethod? = when (item.method) {
            "-lh0-", "-lz4-", "-pm0-" -> null
            "-lh1-" -> Lh1()
            "-lh2-" -> Lh2()
            "-lh4-" -> LhNew(4, 510, false)
            "-lh5-" -> LhNew(4, 510, false)
            "-lh6-" -> LhNew(5, 510, false)
            "-lh7-" -> LhNew(5, 510, false)
            "-lhx-" -> LhNew(5, 510, false)
            "-lk7-" -> LhNew(6, 289, true)
            "-lzs-" -> Lzs
            "-lz5-" -> Lz5
            "-pm1-" -> Pm1()
            "-pm2-" -> Pm2()
            else -> throw ArchiveUnsupportedException("LHA: method ${item.method} is not supported", item.offset)
        }
        val window = when (item.method) {
            "-lh1-" -> 1 shl 12
            "-lh2-" -> Lh2.RING
            "-lh4-", "-lh5-" -> 1 shl 14
            "-lh6-", "-lk7-" -> 1 shl 16
            "-lh7-" -> 1 shl 17
            "-lhx-" -> 1 shl 20
            "-lzs-" -> 1 shl 11
            "-lz5-" -> 1 shl 12
            "-pm1-" -> Pm1.RING
            "-pm2-" -> Pm2.RING
            else -> 1
        }
        if (window > limits.maxDecoderMemory) {
            throw DecompressionBombException("LHA: ${item.method} needs a $window B window, more than the decoder memory limit ${limits.maxDecoderMemory} B", item.offset, null, null)
        }
        if (stored && item.length != size) fail("stored member of ${item.length} B declares $size B", item.offset)
        val out = LhaOutput(window, sink, size, { ring ->
            when (item.method) {
                "-lz5-" -> Lz5.fill(ring)
                "-pm1-" -> Unit // zeros, never read: a -pm1- copy cannot reach before the output
                else -> ring.fill(' '.code.toByte())
            }
        }, when (item.method) {
            "-lzs-" -> window - 17
            "-lz5-" -> window - 18
            else -> 0
        })
        if (method == null) {
            val piece = ByteArray(minOf(size, 64L * 1024).toInt().coerceAtLeast(1))
            while (true) {
                val n = input.read(piece, 0, piece.size)
                if (n < 0) break
                for (i in 0 until n) out.put(piece[i].toInt())
            }
        } else {
            method.decode(LhaInput(input, endless = item.method == "-pm1-"), out)
        }
        out.flush()
        if (out.produced != size) fail("member decodes to ${out.produced} B, not $size B", item.offset)
        if (out.crc != item.crc) fail("CRC-16 mismatch (stored ${item.crc.toString(16)}, computed ${out.crc.toString(16)})", item.offset)
        return out.produced
    }

    // ---- Headers ----

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("LHA: $message", offset)

    private fun parse(): Listing {
        val entries = ArrayList<ArchiveEntry>()
        val items = ArrayList<Item>()
        val size = source.size
        var at = if (size >= COMMON && !looksLikeHeader(source.readFully(0, COMMON))) firstHeader() else 0L
        while (at < size) {
            val first = source.readFully(at, 1)[0].toInt() and 0xFF
            if (first == 0) break
            if (at + COMMON > size) fail("header is truncated", at)
            limits.checkEntryCount(entries.size + 1)
            val header = Header(at)
            header.read()
            val item = header.item()
            entries.add(header.entry(item))
            items.add(item)
            // A truncated last member is listed; reading it fails.
            at = header.dataOffset + header.compressedLength
        }
        return Listing(entries.issuedBy(this, limits), items)
    }

    /**
     * Where a self-extracting archive's first header is: the first place in the first
     * [SFX_SEARCH] bytes where a header that parses starts.
     */
    private fun firstHeader(): Long {
        val window = source.readFully(0, minOf(source.size, SFX_SEARCH + COMMON).toInt())
        // Every candidate parses its header, so the extended headers they walk are counted
        // across the whole search: candidates sharing one long chain do not each pay for it.
        scanning = true
        scanSteps = 0
        try {
            for (p in 0..window.size - COMMON) {
                if (window[p + 2] != '-'.code.toByte() || !looksLikeHeader(window.copyOfRange(p, p + COMMON))) continue
                try {
                    Header(p.toLong()).read()
                    return p.toLong()
                } catch (_: ArchiveException) {
                    // Not a header after all: keep looking.
                }
            }
        } finally {
            scanning = false
        }
        fail("no LHA header in the first $SFX_SEARCH bytes", 0)
    }

    private var scanning = false
    private var scanSteps = 0L

    private inner class Header(val start: Long) {
        var raw = ByteArray(0)
        var level = 0
        var method = ""
        var compressedLength = 0L
        var length = 0L
        var dataOffset = 0L
        var crc = 0
        var osType = 0
        var mtime: Long? = null
        var created: Long? = null
        var accessed: Long? = null
        var filename: ByteArray? = null
        var path: ByteArray? = null
        /** UNLHA32's UTF-16 file and directory names (extended headers 0x44 and 0x45). */
        var unicodeFilename: String? = null
        var unicodePath: String? = null
        var unixMode: Int? = null
        var uid: Long? = null
        var gid: Long? = null
        var user: String? = null
        var group: String? = null
        var comment: String? = null
        var commonCrc: Int? = null
        var commonCrcAt = -1

        private fun extend(n: Long) {
            if (n < 0 || raw.size + n > MAX_HEADER) fail("header is too large", start)
            if (start + raw.size + n > source.size) fail("header is truncated", start)
            val grown = raw.copyOf(raw.size + n.toInt())
            source.readFullyInto(start + raw.size, grown, n.toInt(), raw.size)
            raw = grown
        }

        fun read() {
            extend(COMMON.toLong())
            level = raw[20].toInt() and 0xFF
            when (level) {
                0, 1 -> level01()
                2 -> level2()
                3 -> level3()
                else -> throw ArchiveUnsupportedException("LHA: header level $level is not supported", start + 20)
            }
            dataOffset = start + raw.size
            // LHARK marks its -lk7- members -lh7- in a level 1 header with OS type ' '.
            if (level == 1 && osType == ' '.code && method == "-lh7-") method = "-lk7-"
            // Amiga LHA 1.22 stores directories as empty -lh0- members without a filename.
            if (osType == 'A'.code && method == "-lh0-" && length == 0L && (filename == null || filename!!.isEmpty()) && path != null) method = "-lhd-"
            if (commonCrc != null) {
                if (commonCrcAt >= 0) { raw[commonCrcAt] = 0; raw[commonCrcAt + 1] = 0 }
                if (LhaCrc16.update(0, raw, 0, raw.size) != commonCrc) fail("header CRC-16 does not match", start)
            }
        }

        private fun methodAndSizes() {
            method = raw.copyOfRange(2, 7).decodeToString()
            if (method.length != 5 || method[0] != '-' || method[4] != '-') fail("method field is not -xxx-", start + 2)
            compressedLength = u32(raw, 7)
            length = u32(raw, 11)
        }

        private fun level01() {
            val headerLength = raw[0].toInt() and 0xFF
            val checksum = raw[1].toInt() and 0xFF
            val minimum = if (level == 0) 22 else 25
            if (headerLength < minimum) fail("level $level header of $headerLength B is too short", start)
            extend((headerLength + 2 - raw.size).toLong())
            var sum = 0
            for (i in 2 until raw.size) sum += raw[i].toInt() and 0xFF
            if (sum and 0xFF != checksum) fail("header checksum does not match", start + 1)
            methodAndSizes()
            val dos = u32(raw, 15)
            if (dos != 0L) mtime = DosTime.toEpochSeconds((dos ushr 16).toInt(), (dos and 0xFFFF).toInt())
            val nameLength = raw[21].toInt() and 0xFF
            if (minimum + nameLength > headerLength) fail("filename runs past the header", start + 21)
            // Amiga LHA stores a comment after a NUL in the name field.
            var name = raw.copyOfRange(22, 22 + nameLength)
            val nul = name.indexOf(0)
            if (nul >= 0) {
                comment = name.copyOfRange(nul + 1, name.size).decodeToString()
                name = name.copyOfRange(0, nul)
            }
            filename = name.also { for (i in it.indices) if (it[i] == '\\'.code.toByte()) it[i] = '/'.code.toByte() }
            crc = u16(raw, 22 + nameLength)
            if (level == 0) {
                val extra = headerLength - 22 - nameLength
                if (extra > 0 && !method.startsWith("-pm")) level0Extension(24 + nameLength, extra)
                return
            }
            osType = raw[24 + nameLength].toInt() and 0xFF
            // Level 1: extended headers follow, counted in the compressed length. Their sizes
            // chain through each one's last two bytes: walk the chain first and read it in one
            // piece, as growing the header once per extended header copies it quadratically.
            val extStart = raw.size - 2
            var total = 0L
            var next = u16(raw, raw.size - 2)
            while (next != 0) {
                if (next < 3) fail("extended header of $next B is too short", start + raw.size + total)
                if (compressedLength < next) fail("extended headers exceed the compressed length", start)
                if (scanning && ++scanSteps > SFX_SCAN_STEPS) fail("the search for a first header reads too many extended headers", start)
                compressedLength -= next
                total += next
                if (raw.size + total > MAX_HEADER) fail("header is too large", start)
                if (start + raw.size + total > source.size) fail("header is truncated", start)
                next = u16(source.readFully(start + raw.size + total - 2, 2), 0)
            }
            extend(total)
            extendedHeaders(extStart, 2)
        }

        /** Level 0's optional Unix extension: OS 'U', a zero, the time, then mode, uid and gid. */
        private fun level0Extension(at: Int, length: Int) {
            val type = raw[at].toInt() and 0xFF
            if ((type == 'U'.code || type == 'K'.code) && length >= 12 && raw[at + 1].toInt() == 0) {
                osType = type
                mtime = u32(raw, at + 2)
                unixMode = u16(raw, at + length - 6)
                uid = u16(raw, at + length - 4).toLong()
                gid = u16(raw, at + length - 2).toLong()
            }
        }

        private fun level2() {
            val headerLength = u16(raw, 0)
            if (headerLength < 26) fail("level 2 header of $headerLength B is too short", start)
            extend((headerLength - raw.size).toLong())
            methodAndSizes()
            mtime = u32(raw, 15)
            crc = u16(raw, 21)
            osType = raw[23].toInt() and 0xFF
            if (osType == 'K'.code) extend(2)
            extendedHeaders(24, 2)
        }

        private fun level3() {
            if (u16(raw, 0) != 4) fail("level 3 header has a word size other than 4", start)
            extend((32 - raw.size).toLong())
            val headerLength = u32(raw, 24)
            if (headerLength > MAX_HEADER || headerLength < raw.size) fail("level 3 header length $headerLength is out of range", start + 24)
            extend(headerLength - raw.size)
            methodAndSizes()
            mtime = u32(raw, 15)
            crc = u16(raw, 21)
            osType = raw[23].toInt() and 0xFF
            extendedHeaders(28, 4)
        }

        /** Walk the extended headers from [offset], each led by its [field]-byte size. */
        private fun extendedHeaders(offset: Int, field: Int) {
            var p = offset
            while (p + field <= raw.size) {
                val size = if (field == 4) u32(raw, p) else u16(raw, p).toLong()
                if (size == 0L) break
                if (size < field + 1 || p + field + size - field > raw.size) fail("extended header of $size B is out of range", start + p)
                val type = raw[p + field].toInt() and 0xFF
                val data = p + field + 1
                val dataLength = (size - field - 1).toInt()
                extended(type, data, dataLength)
                p += size.toInt()
            }
        }

        private fun extended(type: Int, at: Int, length: Int) {
            when (type) {
                0x00 -> if (length >= 2) { commonCrc = u16(raw, at); commonCrcAt = at }
                // Only 0xFF separates directories here: 0x5C, a backslash in ASCII, is the second
                // byte of many Shift_JIS characters, which level 2 names often hold.
                0x01 -> filename = raw.copyOfRange(at, at + length).also { for (i in it.indices) if (it[i] == '/'.code.toByte()) it[i] = '_'.code.toByte() }
                0x02 -> path = raw.copyOfRange(at, at + length).also { for (i in it.indices) if (it[i] == 0xFF.toByte()) it[i] = '/'.code.toByte() }
                0x44 -> unicodeFilename = utf16(at, length).replace('/', '_')
                0x45 -> unicodePath = utf16(at, length).replace('\uFFFF', '/').replace('\\', '/')
                0x41 -> if (length >= 24) {
                    created = windowsTime(u64(raw, at))
                    mtime = windowsTime(u64(raw, at + 8)) ?: mtime
                    accessed = windowsTime(u64(raw, at + 16))
                }
                0x42 -> if (length >= 16) {
                    compressedLength = u64(raw, at)
                    this.length = u64(raw, at + 8)
                    if (compressedLength < 0 || this.length < 0) fail("64-bit size is out of range", start + at)
                }
                0x50 -> if (length >= 2) unixMode = u16(raw, at)
                0x51 -> if (length >= 4) { gid = u16(raw, at).toLong(); uid = u16(raw, at + 2).toLong() }
                0x52 -> group = raw.copyOfRange(at, at + length).decodeToString()
                0x53 -> user = raw.copyOfRange(at, at + length).decodeToString()
                0x54 -> if (length >= 4) mtime = u32(raw, at)
            }
        }

        /** UTF-16LE text of [length] bytes at [at], up to a NUL. */
        private fun utf16(at: Int, length: Int): String {
            if (length and 1 != 0) fail("UTF-16 name of $length bytes has an odd length", start + at)
            val text = CharArray(length / 2) { u16(raw, at + 2 * it).toChar() }.concatToString()
            return text.substringBefore('\u0000')
        }

        /** The name from the UTF-16 headers, the other part decoded with [nameDecoder]; null without them. */
        private fun unicodeName(): String? {
            if (unicodeFilename == null && unicodePath == null) return null
            val p = unicodePath ?: path?.let { nameDecoder.decodeStoredName(it, start) } ?: ""
            val f = unicodeFilename ?: filename?.let { nameDecoder.decodeStoredName(it, start) } ?: ""
            return if (p.isNotEmpty() && !p.endsWith('/') && f.isNotEmpty()) "$p/$f" else p + f
        }

        fun item(): Item {
            val name = fullName()
            val isLink = method == "-lhd-" && unixMode?.and(0xF000) == 0xA000 && name.indexOf('|'.code.toByte()) >= 0
            val target = if (isLink) name.copyOfRange(name.indexOf('|'.code.toByte()) + 1, name.size) else null
            return Item(method, dataOffset, compressedLength, crc, target)
        }

        private fun fullName(): ByteArray {
            val p = path ?: ByteArray(0)
            val f = filename ?: ByteArray(0)
            val joined = if (p.isNotEmpty() && p.last() != '/'.code.toByte() && f.isNotEmpty()) p + '/'.code.toByte() + f else p + f
            return joined
        }

        fun entry(item: Item): ArchiveEntry {
            var bytes = fullName()
            val isDirectory = method == "-lhd-" && item.target == null
            if (item.target != null) bytes = bytes.copyOfRange(0, bytes.indexOf('|'.code.toByte()))
            var name = (if (item.target == null) unicodeName() else null) ?: nameDecoder.decodeStoredName(bytes, start)
            // LHA paths are relative to the archive: MacLHA and LHMelt write a leading separator.
            name = name.trimStart('/')
            while (name.endsWith('/')) name = name.dropLast(1)
            if (name.isEmpty()) name = if (isDirectory) "" else "__unknown"
            val size = if (isDirectory) 0L else item.target?.size?.toLong() ?: length
            val mode = unixMode
            val headerStart = start
            val createdAt = created
            val accessedAt = accessed
            return ArchiveEntry(if (isDirectory) "$name/" else name, size, isDirectory) {
                compressedSize = if (isDirectory) 0L else item.target?.size?.toLong() ?: compressedLength
                codec = when (method) {
                    "-lh0-", "-lz4-", "-pm0-", "-lhd-" -> CodecId.STORE
                    else -> method.substring(1, 4).let { m ->
                        if (m.all { it in 'a'..'z' || it in '0'..'9' }) CodecId(m) else CodecId("unknown")
                    }
                }
                mtime?.let { lastModifiedEpochSeconds = it }
                createdAt?.let { created = ArchiveTime(it) }
                accessedAt?.let { lastAccessed = ArchiveTime(it) }
                if (mode != null && osType != 0 && osType != 'M'.code) {
                    unixMode = when {
                        item.target != null -> (mode and 0xFFF) or 0xA000
                        isDirectory -> (mode and 0xFFF) or 0x4000
                        mode and 0xF000 == 0 -> mode or 0x8000
                        else -> mode
                    }
                }
                uid = this@Header.uid
                gid = this@Header.gid
                ownerName = user
                groupName = group
                comment = this@Header.comment
                if (item.target != null) {
                    isSymbolicLink = true
                    linkTarget = nameDecoder.decodeStoredName(item.target, headerStart)
                }
            }.locatedAt(dataOffset)
        }
    }

    /** The bytes `[position, end)` of the archive as a stream. */
    private class RangeSource(private val source: RandomAccessSource, private var position: Long, private val end: Long) : ByteSource {
        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= end) return -1
            if (length == 0) return 0
            val n = minOf(length.toLong(), end - position).toInt()
            source.readFullyInto(position, into, n, offset)
            position += n
            return n
        }
    }

    public companion object {
        /**
         * LHA's descriptor: a method `-lh?-`, `-lz?-` or `-pm?-` at byte 2 and a header level of
         * 0 to 3 at byte 20, the first header at the start of the input.
         */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.LHA, { header, _ -> looksLikeHeader(header) }) { source, options ->
            LhaReader(source, options.nameDecoder ?: ArchiveNameDecoder.UTF8_OR_CP437, options.limits)
        }

        private const val COMMON = 22
        private const val MAX_HEADER = 1L shl 20
        /** How far into a self-extracting archive its first header is looked for. */
        private const val SFX_SEARCH = 1L shl 20
        /** Extended headers the search for a self-extractor's first header may walk in all. */
        private const val SFX_SCAN_STEPS = 1L shl 20

        private fun looksLikeHeader(h: ByteArray): Boolean {
            if (h.size < COMMON) return false
            if (h[2] != '-'.code.toByte() || h[6] != '-'.code.toByte() || h[3] != 'l'.code.toByte() && h[3] != 'p'.code.toByte()) return false
            val kind = h[4].toInt().toChar()
            if (h[3] == 'l'.code.toByte() && kind != 'h' && kind != 'z' && kind != 'k') return false
            if (h[3] == 'p'.code.toByte() && kind != 'm') return false
            val method = h[5].toInt().toChar()
            if (!(method in '0'..'9' || method in 'a'..'z')) return false
            return when (h[20].toInt()) {
                0, 1 -> (h[0].toInt() and 0xFF) >= COMMON
                2 -> u16(h, 0) >= 26
                3 -> u16(h, 0) == 4
                else -> false
            }
        }

        private fun u16(b: ByteArray, p: Int): Int = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
        private fun u32(b: ByteArray, p: Int): Long = u16(b, p).toLong() or (u16(b, p + 2).toLong() shl 16)
        private fun u64(b: ByteArray, p: Int): Long = u32(b, p) or (u32(b, p + 4) shl 32)

        /** Seconds since the Unix epoch of a Windows FILETIME, or null for zero. */
        private fun windowsTime(filetime: Long): Long? =
            if (filetime == 0L) null else filetime.floorDiv(10_000_000L) - 11_644_473_600L
    }
}
