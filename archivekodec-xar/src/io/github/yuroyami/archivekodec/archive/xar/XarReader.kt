package io.github.yuroyami.archivekodec.archive.xar

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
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
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmField

/**
 * XAR reader, for `.xar` archives and macOS installer packages (`.pkg`). A 28-byte header
 * gives the size of a zlib-compressed XML table of contents; member data lies in the heap that
 * follows it. The table's checksum is verified when the header names SHA-1, MD5, SHA-224,
 * SHA-256, SHA-384 or SHA-512.
 *
 * Member data may be stored or encoded as `application/x-gzip` (zlib, or gzip), `x-bzip2`,
 * `x-lzma` (xz, as Apple's xar writes it, or `.lzma`, as libarchive does), `x-xz` and
 * `x-lzfse`. Each read checks the size and the archived (encoded) and extracted checksums
 * where they are SHA-1, MD5, SHA-224, SHA-256, SHA-384 or SHA-512; other checksum styles
 * (none that Apple's xar or libarchive write) go unchecked. A checksum
 * mismatch is always an error.
 *
 * Directories are listed with a trailing slash before their contents. A symbolic link is listed
 * with its link mode and [ArchiveEntry.linkTarget], and reads as its target text. Of a set of
 * hard links the first listed carries the data; the rest are listed as hard links to it and read
 * the same data. FIFOs, devices and sockets are listed with their modes and read as empty.
 * Owners, modes and the three times are exposed; extended attributes (`ea`) of at most 1 MiB
 * each are decoded into [ArchiveEntry.xattrs] while listing. Signatures are not verified.
 * [limits] caps the listing count, the table of contents and supplies the default policy for
 * each read.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class XarReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits

    /** Where a member's bytes are, or its link text. [owner] is the item whose data a hard link reads. */
    private class Item(val data: Data?, val target: ByteArray?)

    private class Data(
        val offset: Long, val length: Long, val size: Long, val encoding: String,
        val archivedStyle: String?, val archived: ByteArray?, val extractedStyle: String?, val extracted: ByteArray?,
    )

    private class Listing(val entries: List<ArchiveEntry>, val items: List<Item>)

    private val ownedSource = ReaderSource<Listing>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    override val format: ArchiveFormat = ArchiveFormat.XAR

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "XarReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = listing().entries

    private fun listing(): Listing = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, "XAR")
        val item = listing.items[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            val data = item.data
            when {
                item.target != null -> item.target.copyOf()
                data == null -> ByteArray(0)
                else -> {
                    requireByteArraySize(data.size, data.offset)
                    val out = ByteArrayBuilder(minOf(data.size, 1L shl 20).toInt(), data.size.toInt())
                    decode(data, { b, o, n -> out.append(b, o, n) }, limits)
                    out.takeByteArray()
                }
            }
        }
    }

    /** Stream a member's data through its decoder to [sink]; memory is the decoder's, not the member's. */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, "XAR")
        val item = listing.items[listed.slotIn(this)]
        val data = item.data
        if (item.target != null || data == null) return super.read(listed, sink, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            decode(data, sink, limits)
        }
    }

    private fun decode(data: Data, sink: ByteSink, limits: ArchiveLimits): Long {
        source.requireRange(data.offset, data.length)
        limits.checkRatio(data.length, data.size)
        val archivedDigest = data.archivedStyle?.let { XarDigest.of(it) }
        val extractedDigest = data.extractedStyle?.let { XarDigest.of(it) }
        var written = 0L
        val counting = ByteSink { b, o, n ->
            if (written + n > data.size) fail("${data.encoding} data decodes to more than its declared ${data.size} B", data.offset)
            extractedDigest?.update(b, o, n)
            written += n
            sink.write(b, o, n)
        }
        val input = RangeSource(source, data.offset, data.offset + data.length, archivedDigest)
        val capped = if (data.size < limits.maxUncompressedBytes) limits.copy { maxUncompressedBytes = data.size } else limits
        val decoder = decoderFor(data)
        if (decoder == null) {
            val piece = ByteArray(minOf(data.length, 1L shl 20).toInt().coerceAtLeast(1))
            while (true) {
                val n = input.read(piece, 0, piece.size)
                if (n < 0) break
                counting.write(piece, 0, n)
            }
        } else {
            decoder.decompress(input, counting, capped)
        }
        input.drain()
        if (written != data.size) fail("${data.encoding} data decodes to $written B, not the declared ${data.size} B", data.offset)
        check(archivedDigest, data.archived, "archived", data.offset)
        check(extractedDigest, data.extracted, "extracted", data.offset)
        return written
    }

    private fun check(digest: XarDigest?, expected: ByteArray?, what: String, offset: Long) {
        if (digest == null || expected == null) return
        if (!digest.digest().contentEquals(expected)) fail("$what checksum does not match", offset)
    }

    /** The decoder for [data]'s encoding, or null for stored data. */
    private fun decoderFor(data: Data): Decoder? {
        val style = data.encoding.lowercase()
        fun head(n: Int): ByteArray = if (data.length >= n) source.readFully(data.offset, n) else ByteArray(0)
        return when {
            style.isEmpty() || style == "application/octet-stream" || style == "none" -> null
            style.endsWith("gzip") || style.endsWith("zlib") -> {
                val h = head(2)
                if (h.size == 2 && h[0] == 0x1F.toByte() && h[1] == 0x8B.toByte()) FlateCodecs.GZIP else FlateCodecs.ZLIB
            }
            style.endsWith("bzip2") -> Bzip2Codecs.BZIP2
            style.endsWith("x-xz") -> LzmaCodecs.XZ
            style.endsWith("x-lzma") -> {
                val h = head(6)
                if (h.size == 6 && XZ_MAGIC.indices.all { h[it] == XZ_MAGIC[it] }) LzmaCodecs.XZ else LzmaCodecs.LZMA
            }
            style.endsWith("lzfse") -> LzfseCodecs.LZFSE
            else -> throw ArchiveUnsupportedException("XAR: data encoding ${data.encoding} is not supported", data.offset)
        }
    }

    private fun codecOf(encoding: String): CodecId {
        val style = encoding.lowercase()
        return when {
            style.isEmpty() || style == "application/octet-stream" || style == "none" -> CodecId.STORE
            style.endsWith("gzip") || style.endsWith("zlib") -> CodecId.ZLIB
            style.endsWith("bzip2") -> CodecId.BZIP2
            style.endsWith("x-xz") -> CodecId.XZ
            style.endsWith("x-lzma") -> CodecId.LZMA
            style.endsWith("lzfse") -> Lzfse.ID
            else -> CodecId(
                style.substringAfterLast('/').filter { it in 'a'..'z' || it in '0'..'9' || it in "._+-" }.trimStart('.', '_', '+', '-').ifEmpty { "unknown" },
            )
        }
    }

    // ---- Table of contents ----

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("XAR: $message", offset)

    /** One `<file>` element, before hard links are resolved. */
    private class Record(
        val id: String?, val path: String, val type: String, val linkAttribute: String?,
        val data: Data?, val target: String?, val element: XmlElement,
    )

    private fun parse(): Listing {
        val size = source.size
        if (size < HEADER) fail("archive is shorter than its header", 0)
        val header = source.readFully(0, HEADER)
        if (!header.hasMagic()) fail("missing xar! signature", 0)
        val headerSize = u16(header, 4)
        if (headerSize < HEADER) fail("header size $headerSize is less than $HEADER", 4)
        val tocLength = u64(header, 8)
        val tocSize = u64(header, 16)
        val algorithm = u32(header, 24)
        if (tocLength < 0 || headerSize + tocLength > size) fail("table of contents lies outside the archive", 8)
        if (tocSize < 0 || tocSize > limits.maxDecoderMemory || tocSize > limits.maxUncompressedBytes || tocSize > Int.MAX_VALUE - 8) {
            throw DecompressionBombException("XAR: a $tocSize B table of contents exceeds the reader's limits", 16, null, null)
        }
        val heap = headerSize + tocLength
        val compressedToc = source.readFullyChecked(headerSize.toLong(), tocLength)
        val toc = FlateCodecs.ZLIB.decompress(compressedToc, limits.copy { maxUncompressedBytes = tocSize })
        if (toc.size.toLong() != tocSize) fail("table of contents is ${toc.size} B, not the declared $tocSize B", headerSize.toLong())
        val root = XarXml(toc.decodeToString(), maxMemory = limits.maxDecoderMemory).parse()
        if (root.name != "xar") fail("table of contents root is <${root.name}>, not <xar>")
        val tocElement = root.child("toc") ?: fail("table of contents has no <toc>")

        // The table's checksum, kept in the heap where <toc><checksum> says.
        val style = when (algorithm.toInt()) {
            0 -> null
            1 -> "sha1"
            2 -> "md5"
            3 -> if (headerSize >= HEADER + 36) source.readFully(HEADER.toLong(), 36).decodeToString().substringBefore('\u0000') else "sha256"
            4 -> "sha512"
            else -> throw ArchiveUnsupportedException("XAR: table of contents checksum algorithm $algorithm is not supported", 24)
        }
        if (style != null) {
            val digest = XarDigest.of(style)
            val checksum = tocElement.child("checksum")
            if (digest != null && checksum != null) {
                val offset = number(checksum.childText("offset"), "checksum offset")
                val length = number(checksum.childText("size"), "checksum size")
                if (length > 64) fail("table of contents checksum of $length B is too long")
                source.requireRange(heap + offset, length)
                val stored = source.readFully(heap + offset, length.toInt())
                digest.update(compressedToc, 0, compressedToc.size)
                if (!digest.digest().contentEquals(stored)) fail("table of contents checksum does not match", heap + offset)
            }
        }

        // Paths and decoded extended attributes the listing keeps, charged to maxDecoderMemory:
        // a long directory name repeats in each child's path, and many <ea> may name one stream.
        var retained = 0L
        fun charge(bytes: Long) {
            retained += bytes
            if (retained > limits.maxDecoderMemory) {
                throw DecompressionBombException("xar: the listing's paths and attributes exceed the decoder memory limit ${limits.maxDecoderMemory} B")
            }
        }

        // Every <file>, depth first, each before its children.
        val records = ArrayList<Record>()
        val pending = ArrayList<Pair<XmlElement, String>>()
        for (child in tocElement.children.asReversed()) if (child.name == "file") pending.add(child to "")
        while (pending.isNotEmpty()) {
            val (element, prefix) = pending.removeAt(pending.size - 1)
            limits.checkEntryCount(records.size + 1)
            val nameElement = element.child("name") ?: fail("a <file> has no <name>")
            val name = if (nameElement.attributes["enctype"] == "base64") base64(nameElement.text.trim()).decodeToString() else nameElement.text
            if (name.isEmpty()) fail("a <file> has an empty name")
            val typeElement = element.child("type")
            val type = typeElement?.text?.trim() ?: "file"
            charge(4L * (prefix.length + name.length))
            val path = prefix + name
            val target = if (type == "symlink") element.child("link")?.text ?: "" else null
            records.add(Record(element.attributes["id"], path, type, typeElement?.attributes?.get("link"), element.child("data")?.let { data(it, heap) }, target, element))
            for (child in element.children.asReversed()) if (child.name == "file") pending.add(child to "$path/")
        }

        // A hard link names the id of its "original"; the first listed of each set carries the data.
        val byId = HashMap<String, Int>()
        records.forEachIndexed { index, record -> if (record.id != null && record.id !in byId) byId[record.id] = index }
        val groupOf = IntArray(records.size) { -1 }
        records.forEachIndexed { index, record ->
            val link = record.linkAttribute
            if (record.type == "hardlink" && link != null && link != "original") {
                val original = byId[link]
                if (original != null && original != index) groupOf[index] = original
            }
        }
        val firstOfGroup = HashMap<Int, Int>()
        records.forEachIndexed { index, record ->
            val group = if (groupOf[index] >= 0) groupOf[index] else if (record.linkAttribute == "original") index else -1
            if (group >= 0 && group !in firstOfGroup) firstOfGroup[group] = index
        }

        val entries = ArrayList<ArchiveEntry>(records.size)
        val items = ArrayList<Item>(records.size)
        records.forEachIndexed { index, record ->
            val group = if (groupOf[index] >= 0) groupOf[index] else if (record.linkAttribute == "original") index else -1
            val first = if (group >= 0) firstOfGroup.getValue(group) else index
            val linked = group >= 0 && first != index
            val data = if (group >= 0) records[group].data ?: record.data else record.data
            val element = record.element
            val directory = record.type == "directory"
            val target = record.target?.encodeToByteArray()
            val fileType = when (record.type) {
                "directory" -> 0x4000
                "symlink" -> 0xA000
                "fifo" -> 0x1000
                "character special" -> 0x2000
                "block special" -> 0x6000
                "socket" -> 0xC000
                else -> 0x8000
            }
            val hasData = !directory && target == null && fileType == 0x8000
            val memberData = if (hasData) data else null
            val size = target?.size?.toLong() ?: memberData?.size ?: 0L
            val entry = ArchiveEntry(if (directory) "${record.path}/" else record.path, size, directory) {
                compressedSize = target?.size?.toLong() ?: memberData?.length ?: 0L
                codec = if (memberData != null) codecOf(memberData.encoding) else CodecId.STORE
                element.childText("mode")?.toIntOrNull(8)?.let { unixMode = (it and 0xFFF) or fileType }
                if (unixMode == null && fileType != 0x8000) unixMode = fileType
                uid = element.childText("uid")?.toLongOrNull()
                gid = element.childText("gid")?.toLongOrNull()
                ownerName = element.childText("user")
                groupName = element.childText("group")
                time(element.childText("mtime"))?.let { lastModified = it }
                time(element.childText("atime"))?.let { lastAccessed = it }
                time(element.childText("ctime"))?.let { statusChanged = it }
                if (fileType == 0x2000 || fileType == 0x6000) {
                    val device = element.child("device")
                    deviceMajor = device?.childText("major")?.toLongOrNull()
                    deviceMinor = device?.childText("minor")?.toLongOrNull()
                }
                if (target != null) {
                    isSymbolicLink = true
                    linkTarget = record.target
                }
                if (linked) {
                    isHardLink = true
                    linkTarget = records[first].path
                }
                val attributes = extendedAttributes(element, heap, ::charge)
                if (attributes.isNotEmpty()) xattrs = attributes
            }.locatedAt(memberData?.offset ?: heap)
            entries.add(entry)
            items.add(Item(memberData, target))
        }
        return Listing(entries.issuedBy(this, options), items)
    }

    private fun data(element: XmlElement, heap: Long): Data {
        val offset = number(element.childText("offset"), "data offset")
        val length = number(element.childText("length"), "data length")
        val size = number(element.childText("size"), "data size")
        val archived = element.child("archived-checksum")
        val extracted = element.child("extracted-checksum") ?: element.child("unarchived-checksum")
        return Data(
            heap + offset, length, size, element.child("encoding")?.attributes?.get("style") ?: "application/octet-stream",
            archived?.attributes?.get("style"), archived?.text?.trim()?.let { hex(it) },
            extracted?.attributes?.get("style"), extracted?.text?.trim()?.let { hex(it) },
        ).also { if (it.offset < heap) fail("data offset is negative") }
    }

    private fun extendedAttributes(element: XmlElement, heap: Long, charge: (Long) -> Unit): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        for (ea in element.children) {
            if (ea.name != "ea") continue
            val name = ea.childText("name") ?: continue
            val data = data(ea, heap)
            if (data.size > MAX_ATTRIBUTE) continue
            charge(data.size + 2L * name.length)
            val out = ByteArrayBuilder(data.size.toInt().coerceAtLeast(1), data.size.toInt())
            decode(data, { b, o, n -> out.append(b, o, n) }, limits)
            result[name] = out.takeByteArray()
        }
        return result
    }

    private fun number(text: String?, what: String): Long {
        val value = text?.toLongOrNull() ?: fail("$what is missing or not a number")
        if (value < 0) fail("$what is negative")
        return value
    }

    private fun hex(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val hi = text[2 * i].digitToIntOrNull(16) ?: return null
            val lo = text[2 * i + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun base64(text: String): ByteArray {
        val out = ByteArrayBuilder(text.length)
        var bits = 0
        var count = 0
        for (c in text) {
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+' -> 62
                '/' -> 63
                '=', ' ', '\n', '\r', '\t' -> continue
                else -> fail("base64 name has an invalid character")
            }
            bits = (bits shl 6) or v
            count += 6
            if (count >= 8) {
                count -= 8
                out.append(((bits ushr count) and 0xFF).toByte())
            }
        }
        return out.takeByteArray()
    }

    /** `YYYY-MM-DDThh:mm:ss`, optionally with fractional seconds and a `Z`, in UTC. */
    private fun time(text: String?): ArchiveTime? {
        if (text == null || text.length < 19 || text[4] != '-' || text[7] != '-' || text[10] != 'T' || text[13] != ':' || text[16] != ':') return null
        fun field(from: Int, to: Int): Int? = text.substring(from, to).takeIf { s -> s.all { it in '0'..'9' } }?.toInt()
        val year = field(0, 4) ?: return null
        val month = field(5, 7) ?: return null
        val day = field(8, 10) ?: return null
        val hour = field(11, 13) ?: return null
        val minute = field(14, 16) ?: return null
        val second = field(17, 19) ?: return null
        if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 60) return null
        var nanos = 0
        if (text.length > 20 && text[19] == '.') {
            val digits = text.substring(20).takeWhile { it in '0'..'9' }.take(9)
            if (digits.isNotEmpty()) nanos = digits.padEnd(9, '0').toInt()
        }
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val days = era * 146_097L + doe - 719_468
        return ArchiveTime(days * 86_400 + hour * 3600 + minute * 60 + second, nanos)
    }

    /** The bytes `[position, end)` of the archive, fed to [digest] as they are read. */
    private class RangeSource(private val source: RandomAccessSource, private var position: Long, private val end: Long, private val digest: XarDigest?) : ByteSource {
        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= end) return -1
            if (length == 0) return 0
            val n = minOf(length.toLong(), end - position).toInt()
            source.readFullyInto(position, into, n, offset)
            digest?.update(into, offset, n)
            position += n
            return n
        }

        /** Read what the decoder left, so the archived checksum covers every byte. */
        fun drain() {
            if (digest == null) return
            val piece = ByteArray(minOf(end - position, 64L * 1024).toInt().coerceAtLeast(1))
            while (true) if (read(piece, 0, piece.size) < 0) break
        }
    }

    public companion object {
        /** XAR's descriptor: `xar!` and a header size of at least 28 bytes. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.XAR, { header, _ ->
            header.size >= HEADER && header.hasMagic() && u16(header, 4) >= HEADER
        }) { source, options -> XarReader(source, options) }

        private const val HEADER = 28
        private const val MAX_ATTRIBUTE = 1L shl 20
        private val XZ_MAGIC = byteArrayOf(0xFD.toByte(), '7'.code.toByte(), 'z'.code.toByte(), 'X'.code.toByte(), 'Z'.code.toByte(), 0)

        private fun ByteArray.hasMagic(): Boolean =
            this[0] == 'x'.code.toByte() && this[1] == 'a'.code.toByte() && this[2] == 'r'.code.toByte() && this[3] == '!'.code.toByte()

        private fun u16(b: ByteArray, p: Int): Int = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
        private fun u32(b: ByteArray, p: Int): Long = (u16(b, p).toLong() shl 16) or u16(b, p + 2).toLong()
        private fun u64(b: ByteArray, p: Int): Long = (u32(b, p) shl 32) or u32(b, p + 4)
    }
}
