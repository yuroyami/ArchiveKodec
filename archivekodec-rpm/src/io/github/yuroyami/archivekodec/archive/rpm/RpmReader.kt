package io.github.yuroyami.archivekodec.archive.rpm

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.archive.asByteSource
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.MAX_SHARED_SINKS
import io.github.yuroyami.archivekodec.archive.sharedSink
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamSink
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamVisitor
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmField

/**
 * RPM package reader (`.rpm` and `.src.rpm`, package format 3 and 4, as rpm 4.x and 6 write
 * them). A 96-byte lead, the signature header and the main header come first; the payload, a
 * cpio archive compressed with gzip, bzip2, xz, LZMA (`.lzma`), zstd or stored, follows.
 *
 * The listing comes from the main header alone, so listing decodes nothing: names from
 * `BASENAMES`, `DIRNAMES` and `DIRINDEXES` (or `OLDFILENAMES` in old packages), sizes (64-bit
 * `LONGFILESIZES` included), modes, modification times, owner and group names, device numbers
 * and symbolic link targets. Directories carry a trailing slash. `%ghost` files are not in the
 * payload and are not listed. Hard links are listed as ordinary members that read the same data,
 * as cpio's are. The header's SHA-256 or SHA-1 from the signature header is checked while
 * listing; signatures are not verified.
 *
 * Reads decode the payload from its start and parse it as cpio: newc (`070701`) and crc
 * (`070702`) through the cpio module's [CpioStreamSink], and rpm 4.12's stripped headers
 * (`07070X`, which name a header file index and hold no metadata) here. A member is checked
 * against its header size and, for MD5, SHA-1 and SHA-2 (224 to 512 bits) file digests, its digest. A symbolic
 * link reads as its target, a directory, device or FIFO as empty. Each [read] decodes the
 * payload up to its member; [readEach] reads the wanted members in one decode, in payload order.
 * Memory stays near the decoder's window and one cpio header.
 *
 * Written from the RPM file format and header tags as rpm's documentation describes them (rpm
 * is GPL), read as a description only, and from the packages rpmbuild 4.18 writes.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class RpmReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader, DecodeGroups {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8

    /** One file of the header, by its index there. */
    private class FileRecord(
        val index: Int, val path: String, val pathKey: String, val size: Long, val mode: Int, val flags: Int,
        val digest: ByteArray?, val link: ByteArray?, val group: Int,
    ) {
        /** The same for every name of the same data. */
        val key: Int get() = if (group >= 0) -1 - group else index
    }

    private class Listing(
        val entries: List<ArchiveEntry>,
        /** For each entry, its header file. */
        val records: List<FileRecord>,
        /** Every header file, ghosts included, by header index. */
        val files: List<FileRecord>,
        val byPath: Map<String, Int>,
        /** For each hard-link group, the header indices in it (non-ghost regular files). */
        val groups: List<IntArray>,
        val payloadOffset: Long,
        val decoder: Decoder?,
        val digestAlgorithm: Int,
        /** The most the payload may decode to, from the header's sizes. */
        val payloadBound: Long,
    )

    private val ownedSource = ReaderSource<Listing>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    override val format: ArchiveFormat = ArchiveFormat.RPM

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "RpmReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = listing().entries

    private fun listing(): Listing = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listed = listing().entries.resolveIssued(this, entry, "RPM")
        requireByteArraySize(listed.size, listed.dataOffset)
        val out = ByteArrayBuilder(minOf(listed.size, 1L shl 20).toInt().coerceAtLeast(16), listed.size.toInt().coerceAtLeast(16))
        read(listed, { b, o, n -> out.append(b, o, n) }, limits)
        return out.takeByteArray()
    }

    /** Stream a member's data to [sink], decoding the payload up to it. */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, "RPM")
        val record = listing.records[listed.slotIn(this)]
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            val direct = directData(record)
            if (direct != null) {
                if (direct.isNotEmpty()) sink.write(direct, 0, direct.size)
                direct.size.toLong()
            } else {
                val member = Member(record, sink, limits, listing.digestAlgorithm)
                pass(listing, { index, hasData -> if (carries(listing, record, index, hasData)) member else null }, { member.done })
                member.finish()
            }
        }
    }

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks) {
        val listing = listing()
        val wanted = listing.entries.inArchiveOrder(entries)
        // Members with no payload data go first; then a decode reads the rest in payload order, the
        // names of a hard-link group together. Only a group past MAX_SHARED_SINKS needs another one.
        val pending = HashMap<Int, ArrayDeque<ArchiveEntry>>()
        for (entry in wanted) {
            val record = listing.records[entry.slotIn(this)]
            if (directData(record) != null) {
                val sink = sinks.open(entry) ?: continue
                sinks.done(entry, read(entry, sink, limits))
                continue
            }
            pending.getOrPut(record.key) { ArrayDeque() } += entry
        }
        while (pending.isNotEmpty()) {
            val now = pending.mapValues { (_, names) -> List(minOf(names.size, MAX_SHARED_SINKS)) { names.removeFirst() } }.toMutableMap()
            pending.values.removeAll { it.isEmpty() }
            var open: Pair<List<ArchiveEntry>, Member>? = null
            fun done() {
                val (names, member) = open ?: return
                open = null
                val written = withEntryContext(names[0].name, names[0].dataOffset) { member.finish() }
                for (entry in names) sinks.done(entry, written)
            }
            withEntryContext(wanted.first().name, wanted.first().dataOffset) {
                pass(listing, { index, hasData ->
                    done()
                    val names = now[listing.files[index].key] ?: return@pass null
                    val record = listing.records[names[0].slotIn(this)]
                    if (!carries(listing, record, index, hasData)) return@pass null
                    now.remove(record.key)
                    limits.checkOutputSize(names[0].size)
                    val opened = names.mapNotNull { entry -> sinks.open(entry)?.let { entry to it } }
                    if (opened.isEmpty()) return@pass null
                    Member(record, sharedSink(opened.map { it.second }), limits, listing.digestAlgorithm).also { open = opened.map { it.first } to it }
                }, { now.isEmpty() && open?.second?.done != false })
                done()
            }
            // Wanted members the payload did not carry: report them as a single read would.
            for (entry in now.values.flatten()) {
                val sink = sinks.open(entry) ?: continue
                sinks.done(entry, read(entry, sink, limits))
            }
        }
    }

    /** 0 for an entry in the compressed payload, or -1 for one that the header describes whole. */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    override fun decodeGroup(entry: ArchiveEntry): Int {
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, "RPM")
        return if (listing.decoder == null || directData(listing.records[listed.slotIn(this)]) != null) -1 else 0
    }

    /** The data of a member that needs no payload: a link's target, or nothing. Null for a regular file with data. */
    private fun directData(record: FileRecord): ByteArray? = when {
        record.mode and 0xF000 == 0xA000 -> record.link ?: ByteArray(0)
        record.mode and 0xF000 != 0x8000 && record.mode and 0xF000 != 0 -> ByteArray(0)
        record.size == 0L -> ByteArray(0)
        else -> null
    }

    /** True if the payload record for header file [index] holds [record]'s data. */
    private fun carries(listing: Listing, record: FileRecord, index: Int, hasData: Boolean): Boolean =
        if (record.group < 0) index == record.index else hasData && listing.files[index].group == record.group

    /** A member being written: checks its size and digest. [done] once its whole size passed. */
    private class Member(private val record: FileRecord, private val sink: ByteSink, private val limits: ArchiveLimits, algorithm: Int) : ByteSink {
        private val digest = if (record.digest != null && record.digest.isNotEmpty()) RpmDigest.of(algorithm) else null
        var written = 0L
            private set
        var started = false
        val done: Boolean get() = started && written == record.size

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (written + length > record.size) {
                throw ArchiveFormatException("RPM: payload holds more than the header's ${record.size} B", null, record.path)
            }
            limits.checkOutputSize(written + length)
            digest?.update(bytes, offset, length)
            sink.write(bytes, offset, length)
            written += length
        }

        fun finish(): Long {
            if (!started) throw ArchiveFormatException("RPM: '${record.path}' is not in the payload", null, record.path)
            if (written != record.size) throw ArchiveFormatException("RPM: payload holds $written B, not the header's ${record.size} B", null, record.path)
            if (digest != null && !digest.digest().contentEquals(record.digest)) {
                throw ArchiveFormatException("RPM: file digest does not match", null, record.path)
            }
            return written
        }
    }

    /**
     * Decode the payload from its start. For each cpio record, [onRecord] hears the header file
     * index it holds and whether it has a body, and returns the sink for its data or null. The
     * pass stops at the next record once [stopAfter] is true.
     */
    private fun pass(listing: Listing, onRecord: (Int, Boolean) -> Member?, stopAfter: () -> Boolean) {
        val decoder = listing.decoder
        val stop = StopPass()
        var current: Member? = null
        fun begin(index: Int, hasData: Boolean) {
            if (stopAfter()) throw stop
            current = onRecord(index, hasData)?.also { it.started = true }
        }
        val parser = PayloadSink(listing, ::begin) { bytes, offset, length -> current?.write(bytes, offset, length) }
        val payloadLength = source.size - listing.payloadOffset
        if (payloadLength < 0) fail("payload starts past the end of the package", listing.payloadOffset)
        val decodeLimits = limits.copy { maxUncompressedBytes = listing.payloadBound }
        try {
            val input = source.asByteSource(listing.payloadOffset)
            if (decoder == null) {
                val piece = ByteArray(minOf(payloadLength, 64L * 1024).toInt().coerceAtLeast(1))
                var total = 0L
                while (true) {
                    val n = input.read(piece, 0, piece.size)
                    if (n < 0) break
                    total += n
                    if (total > listing.payloadBound) throw DecompressionBombException("RPM: payload is larger than its header's files allow", listing.payloadOffset, null, null)
                    parser.write(piece, 0, n)
                }
            } else {
                limits.checkRatio(payloadLength, listing.payloadBound.coerceAtMost(limits.maxUncompressedBytes))
                decoder.decompress(input, parser, decodeLimits)
            }
            parser.finish()
        } catch (error: ArchiveException) {
            if (stoppedBy(error, stop)) return
            throw error
        }
    }

    /**
     * The payload's cpio, newc or crc through [CpioStreamSink], or stripped (`07070X`) here. The
     * first six bytes decide. [begin] hears each record's header file index.
     */
    private inner class PayloadSink(
        private val listing: Listing,
        private val begin: (Int, Boolean) -> Unit,
        private val data: ByteSink,
    ) : ByteSink {
        private val head = ByteArray(6)
        private var headLength = 0
        private var target: ByteSink? = null
        private var cpio: CpioStreamSink? = null
        private var stripped: StrippedSink? = null

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var o = offset
            var n = length
            if (target == null) {
                val take = minOf(6 - headLength, n)
                bytes.copyInto(head, headLength, o, o + take)
                headLength += take
                o += take
                n -= take
                if (headLength < 6) return
                choose()
                target!!.write(head, 0, 6)
            }
            if (n > 0) target!!.write(bytes, o, n)
        }

        private fun choose() {
            val magic = head.decodeToString(0, headLength)
            if (magic == "07070X") {
                stripped = StrippedSink(listing, begin, data).also { target = it }
            } else if (magic == "070701" || magic == "070702") {
                val sink = CpioStreamSink(object : CpioStreamVisitor {
                    override fun onEntry(entry: ArchiveEntry) {
                        val name = entry.nameBytes ?: entry.name.encodeToByteArray()
                        val index = listing.byPath[pathKey(name)]
                            ?: throw ArchiveFormatException("RPM: payload member '${entry.name}' is not in the header", entry.dataOffset, entry.name)
                        begin(index, !entry.isDirectory && entry.size > 0)
                    }

                    override fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int) = data.write(bytes, offset, length)
                }, ArchiveOpenOptions {
                    limits = this@RpmReader.limits.copy { maxEntries = maxOf(maxEntries, listing.files.size + 1) }
                    nameDecoder = LATIN1
                })
                cpio = sink
                target = sink
            } else {
                fail("payload is not a cpio archive", listing.payloadOffset)
            }
        }

        fun finish() {
            if (target == null) fail("payload is shorter than a cpio header", listing.payloadOffset)
            cpio?.finish()
            stripped?.finish()
        }
    }

    /**
     * rpm 4.12's stripped cpio, for packages with files of 4 GiB or more: `07070X` and the header
     * file index in eight hex digits, padded to four bytes, then the body, padded to four bytes.
     * The body's size is the header's, but for the links of a hard-link group before the last,
     * which carry none. A newc `TRAILER!!!` record ends it.
     */
    private inner class StrippedSink(
        private val listing: Listing,
        private val begin: (Int, Boolean) -> Unit,
        private val data: ByteSink,
    ) : ByteSink {
        private val header = ByteArray(NEWC)
        private var headerLength = 0
        private var left = 0L
        private var pad = 0
        private var ended = false
        private val seen = IntArray(listing.groups.size)
        private val listed = BooleanArray(listing.files.size)

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            var o = offset
            val end = offset + length
            while (o < end) {
                if (ended) return
                when {
                    left > 0 -> {
                        val n = minOf(left, (end - o).toLong()).toInt()
                        data.write(bytes, o, n)
                        left -= n
                        o += n
                    }
                    pad > 0 -> {
                        val n = minOf(pad, end - o)
                        pad -= n
                        o += n
                    }
                    else -> {
                        header[headerLength++] = bytes[o++]
                        record()
                    }
                }
            }
        }

        /** Act on the header bytes so far once they make a record. */
        private fun record() {
            if (headerLength < 6) return
            val magic = header.decodeToString(0, 6)
            if (magic == "07070X") {
                if (headerLength < STRIPPED) return
                val index = hex(header, 6, 8)
                if (index < 0 || index >= listing.files.size) fail("stripped cpio record names file $index of ${listing.files.size}", listing.payloadOffset)
                if (listed[index]) fail("stripped cpio record names file $index twice", listing.payloadOffset)
                listed[index] = true
                val file = listing.files[index]
                val type = file.mode and 0xF000
                val size = when {
                    type == 0xA000 -> (file.link?.size ?: 0).toLong()
                    type == 0x8000 || type == 0 -> if (file.group >= 0 && ++seen[file.group] < listing.groups[file.group].size) 0L else file.size
                    else -> 0L
                }
                headerLength = 0
                left = size
                pad = ((4 - (size and 3)) and 3).toInt()
                begin(index, size > 0 && (type == 0x8000 || type == 0))
            } else if (magic == "070701") {
                if (headerLength < NEWC) return
                val nameSize = hex(header, 6 + 11 * 8, 8)
                if (nameSize != TRAILER.size + 1 || hex(header, 6 + 6 * 8, 8) != 0) fail("stripped cpio holds a newc record that is not the trailer", listing.payloadOffset)
                headerLength = 0
                ended = true
            } else {
                fail("stripped cpio has an unrecognized header magic", listing.payloadOffset)
            }
        }

        fun finish() {
            if (!ended) fail("stripped cpio payload is truncated", listing.payloadOffset)
        }

        private fun hex(bytes: ByteArray, at: Int, width: Int): Int {
            var value = 0L
            for (i in at until at + width) {
                val digit = (bytes[i].toInt() and 0xFF).toChar().digitToIntOrNull(16) ?: fail("stripped cpio header has a non-hex digit", listing.payloadOffset)
                value = (value shl 4) or digit.toLong()
            }
            return if (value > Int.MAX_VALUE) -1 else value.toInt()
        }
    }

    // ---- Lead and headers ----

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("RPM: $message", offset)

    /** One header structure: its index entries and data store, and where it ends. */
    private inner class Header(val start: Long, val bytes: ByteArray, private val count: Int) {
        private val storeStart = 16 + 16 * count
        val end: Long get() = start + bytes.size
        private val tags = HashMap<Int, Int>().also { map ->
            for (i in 0 until count) {
                val tag = int32(bytes, 16 + 16 * i)
                if (tag !in map) map[tag] = i
            }
        }

        fun has(tag: Int): Boolean = tag in tags

        /** The number of values [tag] declares, before any is read; null when it is absent. */
        fun countOf(tag: Int): Int? = at(tag)?.let { (type, _, count) -> if (type == STRING) 1 else count }

        private fun at(tag: Int): Triple<Int, Int, Int>? {
            val i = tags[tag] ?: return null
            val p = 16 + 16 * i
            val type = int32(bytes, p + 4)
            val offset = int32(bytes, p + 8)
            val count = int32(bytes, p + 12)
            if (offset < 0 || offset > bytes.size - storeStart) fail("tag $tag has data outside its header", start + p)
            if (count < 0 || count > bytes.size - storeStart) fail("tag $tag has a count of $count", start + p)
            return Triple(type, storeStart + offset, count)
        }

        /** An integer array tag of [width] bytes per value (1, 2, 4 or 8), each value unsigned. */
        fun numbers(tag: Int): LongArray? {
            val (type, offset, count) = at(tag) ?: return null
            val width = when (type) {
                CHAR, INT8 -> 1
                INT16 -> 2
                INT32 -> 4
                INT64 -> 8
                else -> fail("tag $tag is of type $type, not an integer", start)
            }
            if (count.toLong() * width > bytes.size - offset) fail("tag $tag runs past its header", start)
            return LongArray(count) { i ->
                var value = 0L
                for (k in 0 until width) value = (value shl 8) or (bytes[offset + i * width + k].toLong() and 0xFF)
                value
            }
        }

        fun string(tag: Int): String? = strings(tag)?.firstOrNull()

        /** A STRING, STRING_ARRAY or I18NSTRING tag, each string NUL-terminated. */
        fun strings(tag: Int): List<String>? = stringBytes(tag)?.map { it.decodeToString() }

        fun stringBytes(tag: Int): List<ByteArray>? {
            val (type, offset, count) = at(tag) ?: return null
            if (type != STRING && type != STRING_ARRAY && type != I18NSTRING) fail("tag $tag is of type $type, not a string", start)
            val n = if (type == STRING) 1 else count
            val result = ArrayList<ByteArray>(minOf(n, 1 shl 16))
            var p = offset
            repeat(n) {
                var e = p
                while (e < bytes.size && bytes[e] != 0.toByte()) e++
                if (e >= bytes.size) fail("tag $tag has an unterminated string", start)
                result += bytes.copyOfRange(p, e)
                p = e + 1
            }
            return result
        }
    }

    private fun header(at: Long, what: String): Header {
        val size = source.size
        if (at > size - 16) fail("$what header is truncated", at)
        val intro = source.readFully(at, 16)
        if ((intro[0].toInt() and 0xFF) != 0x8E || (intro[1].toInt() and 0xFF) != 0xAD || (intro[2].toInt() and 0xFF) != 0xE8) {
            fail("$what header has no header magic", at)
        }
        if (intro[3].toInt() != 1) throw ArchiveUnsupportedException("RPM: $what header is of version ${intro[3]}", at + 3)
        val count = int32(intro, 8).toLong() and 0xFFFFFFFFL
        val store = int32(intro, 12).toLong() and 0xFFFFFFFFL
        if (count > MAX_TAGS) fail("$what header has $count tags", at + 8)
        val length = 16 + 16 * count + store
        if (length > limits.maxDecoderMemory || length > MAX_HEADER) {
            throw DecompressionBombException("RPM: a $length B $what header exceeds the reader's limits", at, null, null)
        }
        val bytes = source.readFullyChecked(at, length)
        return Header(at, bytes, count.toInt())
    }

    private fun parse(): Listing {
        val size = source.size
        if (size < LEAD) fail("package is shorter than its lead", 0)
        val lead = source.readFully(0, LEAD)
        if (!lead.hasMagic()) fail("missing lead magic", 0)
        val major = lead[4].toInt() and 0xFF
        if (major != 3 && major != 4) throw ArchiveUnsupportedException("RPM: package format $major is not supported", 4)
        val signature = header(LEAD.toLong(), "signature")
        val mainStart = (signature.end + 7) and 7L.inv()
        val main = header(mainStart, "main")

        // The main header's digest, when the signature header has one.
        val sha256 = signature.string(SIG_SHA256)
        val sha1 = signature.string(SIG_SHA1)
        if (sha256 != null) {
            val digest = Sha256().apply { update(main.bytes) }.digest()
            if (!hex(digest).equals(sha256, ignoreCase = true)) fail("header SHA-256 does not match", mainStart)
        } else if (sha1 != null) {
            val digest = Sha1().apply { update(main.bytes) }.digest()
            if (!hex(digest).equals(sha1, ignoreCase = true)) fail("header SHA-1 does not match", mainStart)
        }

        val payloadOffset = main.end
        val format = main.string(TAG_PAYLOADFORMAT) ?: "cpio"
        if (format != "cpio") throw ArchiveUnsupportedException("RPM: payload format '$format' is not supported", payloadOffset)
        val decoder = decoderFor(main.string(TAG_PAYLOADCOMPRESSOR), payloadOffset)

        // File paths: compressed names, or the old full names. The count is checked first, and
        // the joined paths are charged to maxDecoderMemory before they are built: one long
        // directory name shared by every file would otherwise cost its length per file.
        limits.checkEntryCount(main.countOf(TAG_BASENAMES) ?: main.countOf(TAG_OLDFILENAMES) ?: 0)
        val paths: List<ByteArray> = main.stringBytes(TAG_BASENAMES)?.let { bases ->
            // Each name costs one byte in the header and an array here, so their count is bounded first.
            main.countOf(TAG_DIRNAMES)?.let { if (it > bases.size) fail("header has $it DIRNAMES for ${bases.size} files") }
            val dirs = main.stringBytes(TAG_DIRNAMES) ?: fail("header has BASENAMES but no DIRNAMES")
            val indexes = main.numbers(TAG_DIRINDEXES) ?: fail("header has BASENAMES but no DIRINDEXES")
            if (indexes.size != bases.size) fail("DIRINDEXES has ${indexes.size} values for ${bases.size} names")
            var joined = 0L
            for (i in bases.indices) {
                val d = indexes[i]
                if (d < 0 || d >= dirs.size) fail("DIRINDEXES names directory $d of ${dirs.size}")
                // Each path is kept as bytes, as a key and as a name: about four copies.
                joined += 4L * (dirs[d.toInt()].size + bases[i].size)
                if (joined > limits.maxDecoderMemory) {
                    throw DecompressionBombException("RPM: the file paths exceed the decoder memory limit ${limits.maxDecoderMemory} B")
                }
            }
            bases.mapIndexed { i, base ->
                val d = indexes[i]
                if (d < 0 || d >= dirs.size) fail("DIRINDEXES names directory $d of ${dirs.size}")
                dirs[d.toInt()] + base
            }
        } ?: main.stringBytes(TAG_OLDFILENAMES) ?: emptyList()
        val n = paths.size
        limits.checkEntryCount(n)
        fun numbers(tag: Int): LongArray? {
            // Checked before the array is made: a count is no larger than the header, but eight times it.
            main.countOf(tag)?.let { if (it != n) fail("tag $tag has $it values for $n files") }
            return main.numbers(tag)
        }
        fun stringBytes(tag: Int): List<ByteArray>? {
            main.countOf(tag)?.let { if (it != n) fail("tag $tag has $it values for $n files") }
            return main.stringBytes(tag)?.also { if (it.size != n) fail("tag $tag has ${it.size} values for $n files") }
        }
        fun strings(tag: Int): List<String>? = stringBytes(tag)?.map { it.decodeToString() }
        val sizes = numbers(TAG_LONGFILESIZES) ?: numbers(TAG_FILESIZES) ?: LongArray(n)
        val modes = numbers(TAG_FILEMODES) ?: LongArray(n) { 0x81A4 }
        val rdevs = numbers(TAG_FILERDEVS)
        val mtimes = numbers(TAG_FILEMTIMES)
        val digests = strings(TAG_FILEDIGESTS)
        val links = stringBytes(TAG_FILELINKTOS)
        val flags = numbers(TAG_FILEFLAGS) ?: LongArray(n)
        val users = strings(TAG_FILEUSERNAME)
        val groupNames = strings(TAG_FILEGROUPNAME)
        val devices = numbers(TAG_FILEDEVICES)
        val inodes = numbers(TAG_FILEINODES)
        val algorithm = main.numbers(TAG_FILEDIGESTALGO)?.firstOrNull()?.toInt() ?: 1

        // Hard-link groups: regular files in the payload that share a device and inode.
        val groupOf = IntArray(n) { -1 }
        val groups = ArrayList<IntArray>()
        if (inodes != null) {
            val byKey = HashMap<Long, MutableList<Int>>()
            for (i in 0 until n) {
                if ((modes[i].toInt() and 0xF000) != 0x8000 || flags[i].toInt() and FLAG_GHOST != 0) continue
                byKey.getOrPut(((devices?.get(i) ?: 0L) shl 32) or inodes[i]) { ArrayList() } += i
            }
            for (members in byKey.values) {
                if (members.size < 2) continue
                for (i in members) groupOf[i] = groups.size
                groups += members.toIntArray()
            }
        }

        val files = ArrayList<FileRecord>(n)
        val byPath = HashMap<String, Int>()
        var bound = 512L
        for (i in 0 until n) {
            val mode = modes[i].toInt() and 0xFFFF
            val key = pathKey(paths[i])
            val digest = digests?.get(i)?.let { hexBytes(it) }
            val record = FileRecord(i, paths[i].decodeToString(), key, sizes[i], mode, flags[i].toInt(), digest, links?.get(i), groupOf[i])
            files += record
            if (key !in byPath) byPath[key] = i
            bound += sizes[i].coerceAtLeast(0) + NEWC + paths[i].size + 8
            if (bound < 0) bound = Long.MAX_VALUE
        }

        val entries = ArrayList<ArchiveEntry>(n)
        val records = ArrayList<FileRecord>(n)
        val codec = codecId(decoder)
        for (record in files) {
            if (record.flags and FLAG_GHOST != 0) continue
            val nameBytes = record.pathKey.let { latin -> ByteArray(latin.length) { latin[it].code.toByte() } }
            val name = nameDecoder.decodeStoredName(nameBytes, mainStart)
            if (name.isEmpty()) continue
            val type = record.mode and 0xF000
            val directory = type == 0x4000
            val link = if (type == 0xA000) record.link ?: ByteArray(0) else null
            val size = when {
                link != null -> link.size.toLong()
                type == 0x8000 || type == 0 -> record.size
                else -> 0L
            }
            if (size < 0) fail("file '${record.path}' has a negative size")
            val i = record.index
            val entry = ArchiveEntry(if (directory) "$name/" else name, size, directory) {
                compressedSize = size
                this.codec = if (type == 0x8000 || type == 0) codec else CodecId.STORE
                unixMode = if (type == 0) record.mode or 0x8000 else record.mode
                mtimes?.let { lastModifiedEpochSeconds = it[i] }
                ownerName = users?.get(i)?.ifEmpty { null }
                groupName = groupNames?.get(i)?.ifEmpty { null }
                if ((type == 0x2000 || type == 0x6000) && rdevs != null) {
                    deviceMajor = (rdevs[i] ushr 8) and 0xFF
                    deviceMinor = rdevs[i] and 0xFF
                }
                if (link != null) {
                    isSymbolicLink = true
                    linkTarget = nameDecoder.decodeStoredName(link, mainStart)
                }
            }.withNameBytes(if (directory) nameBytes + '/'.code.toByte() else nameBytes).locatedAt(payloadOffset)
            entries += entry
            records += record
        }
        return Listing(entries.issuedBy(this, options), records, files, byPath, groups, payloadOffset, decoder, algorithm, bound)
    }

    /** The payload decoder: from the payload's own magic, else from `PAYLOADCOMPRESSOR`; null when stored. */
    private fun decoderFor(compressor: String?, offset: Long): Decoder? {
        val head = if (source.size - offset >= 6) source.readFully(offset, 6) else ByteArray(0)
        fun starts(vararg magic: Int) = head.size >= magic.size && magic.indices.all { (head[it].toInt() and 0xFF) == magic[it] }
        return when {
            starts(0x1F, 0x8B) -> FlateCodecs.GZIP
            starts(0x42, 0x5A, 0x68) -> Bzip2Codecs.BZIP2
            starts(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) -> LzmaCodecs.XZ
            starts(0x28, 0xB5, 0x2F, 0xFD) -> ZstdCodecs.ZSTD
            starts(0x30, 0x37, 0x30, 0x37, 0x30) -> null
            compressor == "lzma" -> LzmaCodecs.LZMA
            else -> throw ArchiveUnsupportedException("RPM: payload compressor '${compressor ?: "unknown"}' is not supported", offset)
        }
    }

    private fun codecId(decoder: Decoder?): CodecId = when (decoder) {
        null -> CodecId.STORE
        FlateCodecs.GZIP -> CodecId.GZIP
        Bzip2Codecs.BZIP2 -> CodecId.BZIP2
        LzmaCodecs.XZ -> CodecId.XZ
        LzmaCodecs.LZMA -> CodecId.LZMA
        else -> CodecId.ZSTD
    }

    private fun hexBytes(text: String): ByteArray? {
        if (text.isEmpty() || text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val hi = text[2 * i].digitToIntOrNull(16) ?: return null
            val lo = text[2 * i + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** Ends a decode pass early. An [ArchiveException], so decoders pass it on; [stoppedBy] finds it wrapped or not. */
    private class StopPass : ArchiveException("RPM payload pass stopped")

    private fun stoppedBy(error: Throwable, stop: StopPass): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth++ < 16) {
            if (current === stop) return true
            current = current.cause
        }
        return false
    }

    public companion object {
        /** RPM's descriptor: the lead magic `ED AB EE DB` and package format 3 or 4. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.RPM, { header, _ ->
            header.size >= LEAD && header.hasMagic() && (header[4].toInt() == 3 || header[4].toInt() == 4)
        }) { source, options -> RpmReader(source, options) }

        private const val LEAD = 96
        private const val NEWC = 110
        private const val STRIPPED = 16
        private const val MAX_TAGS = 1L shl 20
        private const val MAX_HEADER = 1L shl 30
        private val TRAILER = "TRAILER!!!".encodeToByteArray()

        // Header data types.
        private const val CHAR = 1
        private const val INT8 = 2
        private const val INT16 = 3
        private const val INT32 = 4
        private const val INT64 = 5
        private const val STRING = 6
        private const val STRING_ARRAY = 8
        private const val I18NSTRING = 9

        // Signature tags.
        private const val SIG_SHA1 = 269
        private const val SIG_SHA256 = 273

        // Main header tags.
        private const val TAG_OLDFILENAMES = 1027
        private const val TAG_FILESIZES = 1028
        private const val TAG_FILEMODES = 1030
        private const val TAG_FILERDEVS = 1033
        private const val TAG_FILEMTIMES = 1034
        private const val TAG_FILEDIGESTS = 1035
        private const val TAG_FILELINKTOS = 1036
        private const val TAG_FILEFLAGS = 1037
        private const val TAG_FILEUSERNAME = 1039
        private const val TAG_FILEGROUPNAME = 1040
        private const val TAG_FILEDEVICES = 1095
        private const val TAG_FILEINODES = 1096
        private const val TAG_DIRINDEXES = 1116
        private const val TAG_BASENAMES = 1117
        private const val TAG_DIRNAMES = 1118
        private const val TAG_PAYLOADFORMAT = 1124
        private const val TAG_PAYLOADCOMPRESSOR = 1125
        private const val TAG_LONGFILESIZES = 5008
        private const val TAG_FILEDIGESTALGO = 5011

        private const val FLAG_GHOST = 1 shl 6

        /** Names as bytes, one char each, so payload and header names compare exactly. */
        private val LATIN1 = ArchiveNameDecoder { bytes -> CharArray(bytes.size) { (bytes[it].toInt() and 0xFF).toChar() }.concatToString() }

        /** A path as the payload and the header both reduce to: without `./` or leading slashes, one char per byte. */
        private fun pathKey(bytes: ByteArray): String {
            var start = 0
            if (bytes.size >= 2 && bytes[0] == '.'.code.toByte() && bytes[1] == '/'.code.toByte()) start = 2
            while (start < bytes.size && bytes[start] == '/'.code.toByte()) start++
            var end = bytes.size
            while (end > start && bytes[end - 1] == '/'.code.toByte()) end--
            return CharArray(end - start) { (bytes[start + it].toInt() and 0xFF).toChar() }.concatToString()
        }

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1) }

        private fun ByteArray.hasMagic(): Boolean =
            (this[0].toInt() and 0xFF) == 0xED && (this[1].toInt() and 0xFF) == 0xAB && (this[2].toInt() and 0xFF) == 0xEE && (this[3].toInt() and 0xFF) == 0xDB

        private fun int32(b: ByteArray, p: Int): Int =
            ((b[p].toInt() and 0xFF) shl 24) or ((b[p + 1].toInt() and 0xFF) shl 16) or ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
    }
}
