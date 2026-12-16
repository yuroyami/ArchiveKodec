package io.github.yuroyami.archivekodec.archive.cpio

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.DuplicateNames
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.PathGuard
import kotlin.jvm.JvmOverloads
import io.github.yuroyami.archivekodec.archive.isRootDirectory
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * Writes a cpio archive to a [ByteSink] one member at a time, so the archive and its members
 * never sit in memory whole: [CpioWriter.Dialect.NEWC] or [CpioWriter.Dialect.ODC], with the
 * same records as [CpioWriter] writes. [CpioWriter.Dialect.CRC] is not offered, because its
 * header holds a sum of the body, which a stream has not read yet. Not thread-safe.
 *
 * The writer is fail-stop: once a call has handed any byte to the sink and then fails, for a
 * failure of the data source, the sink, or data of the wrong size, the archive in the sink is
 * incomplete, and every later put or [finish] rethrows that same exception without writing. A
 * failure before anything is written, such as a refused argument or name, leaves the writer
 * usable. A source read that returns 0, or more than was asked, is refused with
 * [ArchiveFormatException].
 */
public class CpioStreamWriter @JvmOverloads public constructor(
    private val sink: ByteSink,
    private val dialect: CpioWriter.Dialect = CpioWriter.Dialect.NEWC,
) {
    private var finished = false
    private val failure = FailStop()
    private val out = failure.tracking(sink)

    init {
        require(dialect != CpioWriter.Dialect.CRC) { "cpio: the crc dialect needs each body's sum before the body; use CpioWriter" }
    }

    /**
     * Write a regular file of [size] bytes read from [data], which must hold exactly that many.
     *
     * @throws ArchiveFormatException for an invalid name, a value an odc field cannot hold, or
     *   when [data] holds a different number of bytes than [size].
     * @throws ArchiveException for a failure of [data] or the sink, or the failure that stopped the writer.
     */
    @Throws(ArchiveException::class)
    @JvmOverloads
    public fun putFile(name: String, size: Long, data: ByteSource, mode: Int = 0x81A4, modificationTime: Long = 0, uid: Long = 0, gid: Long = 0): Unit = failure.guardedWrite {
        require(mode in 0..0xFFFF && (mode and 0xF000 == 0 || mode and 0xF000 == 0x8000)) { "cpio: mode must be permission bits or a regular file mode" }
        // newc holds 8 hex digits, odc 11 octal digits.
        val maxSize = if (dialect == CpioWriter.Dialect.ODC) 0x1FFFFFFFFL else 0xFFFFFFFFL
        require(size in 0..maxSize) { "cpio: size must fit the ${dialect.name.lowercase()} size field (at most $maxSize)" }
        val buffer = ByteArray(minOf(size, 64L * 1024).toInt().coerceAtLeast(1))
        record(name, mode or 0x8000, size, modificationTime, uid, gid)
        var copied = 0L
        while (true) {
            val n = data.read(buffer, 0, buffer.size)
            if (n < 0) break
            FailStop.checkRead(n, buffer.size, "cpio", name)
            if (copied + n > size) throw ArchiveFormatException("cpio: '$name' holds more than its declared $size bytes", entryName = name)
            out.write(buffer, 0, n)
            copied += n
        }
        if (copied != size) throw ArchiveFormatException("cpio: '$name' holds $copied bytes, not its declared $size", entryName = name)
        pad(size)
    }

    /** Write a directory. @throws ArchiveFormatException for an invalid name. */
    @Throws(ArchiveException::class)
    @JvmOverloads
    public fun putDirectory(name: String, mode: Int = 0x1ED, modificationTime: Long = 0, uid: Long = 0, gid: Long = 0): Unit = failure.guardedWrite {
        require(mode in 0..0xFFF) { "cpio: mode must contain only permission bits" }
        record(name, mode or 0x4000, 0, modificationTime, uid, gid)
    }

    /** Write a symbolic link to [target]. @throws ArchiveFormatException for an invalid name. */
    @Throws(ArchiveException::class)
    @JvmOverloads
    public fun putSymbolicLink(name: String, target: String, modificationTime: Long = 0, uid: Long = 0, gid: Long = 0): Unit = failure.guardedWrite {
        val bytes = target.encodeToByteArray()
        require(bytes.isNotEmpty() && 0.toByte() !in bytes) { "cpio: a link target must be nonempty without NUL" }
        record(name, 0xA1FF, bytes.size.toLong(), modificationTime, uid, gid)
        out.write(bytes, 0, bytes.size)
        pad(bytes.size.toLong())
    }

    /**
     * Write the trailer that ends the archive. Later calls do nothing once it was written, and
     * rethrow the failure if writing it, or an earlier call, failed.
     */
    @Throws(ArchiveException::class)
    public fun finish(): Unit = failure.guardedWrite {
        if (finished) return@guardedWrite
        finished = true
        val trailer = CpioWriter.trailer(dialect)
        out.write(trailer, 0, trailer.size)
    }

    private fun record(name: String, mode: Int, size: Long, modificationTime: Long, uid: Long, gid: Long) {
        check(!finished) { "the cpio stream is finished" }
        require(modificationTime in 0..0xFFFFFFFFL && uid in 0..0xFFFFFFFFL && gid in 0..0xFFFFFFFFL) {
            "cpio: metadata must fit an unsigned 32-bit field"
        }
        val encoded = CpioWriter.encodeName(name)
        val head = CpioWriter.recordHead(dialect, encoded,
            longArrayOf(0, mode.toLong(), uid, gid, 1, modificationTime, size, 0, 0, 0, 0, encoded.size + 1L, 0))
        out.write(head, 0, head.size)
    }

    private fun pad(size: Long) {
        val padding = CpioWriter.dataPadding(dialect, size)
        if (padding > 0) out.write(ByteArray(padding), 0, padding)
    }
}

/**
 * Reads a cpio archive forward from a [ByteSource], one record at a time, without seeking:
 * newc, crc, odc and old binary cpio, as [CpioReader] reads them. [next] moves to the next
 * record, skipping whatever of the current one was not read, and [read] streams its data.
 * A crc record's sum is checked once its body has passed, read or skipped.
 *
 * Each record is reported with the body it stores. [CpioReader] gives every link of a hard-link
 * group the group's data, but newc stores it with the last link, which a forward reader has
 * not reached at the earlier ones, so those read as empty here. Names are checked as
 * [ArchiveLimits.rejectUnsafeNames] says. Not thread-safe.
 *
 * The reader is fail-stop: once [next], [read] or a [data] source throws, the reader is
 * failed and every later call to them rethrows that same exception. It reads forward and
 * cannot rewind, so after a refused or damaged record it cannot tell where the next header
 * starts. A refused name or a crc sum mismatch is such a failure too; to list past unsafe
 * names, turn [ArchiveLimits.rejectUnsafeNames] off and check each [ArchiveEntry.name]
 * yourself, with [PathGuard] for example.
 * A size refusal is the one exception: when [read] or a [data] source refuses a record because
 * what is left of it exceeds [ArchiveLimits.maxUncompressedBytes], nothing was consumed, so the
 * reader stays usable and [next] skips it.
 *
 * Decoders write to a [ByteSink] rather than offer a source; to read a compressed archive
 * forward, decode it into a [CpioStreamSink].
 */
public class CpioStreamReader @JvmOverloads public constructor(
    source: ByteSource,
    private val limits: ArchiveLimits = ArchiveLimits.DEFAULT,
    private val nameDecoder: ArchiveNameDecoder = ArchiveNameDecoder.UTF8,
) {
    private val input = SourceBuffer(source)
    private var remaining = 0L
    private var padding = 0L
    private var started = false
    private var ended = false
    private var count = 0
    private var expectedSum: Long? = null
    private var sum = 0L
    private var sumOffset = 0L
    private val duplicates = if (limits.rejectDuplicateNames) DuplicateNames() else null
    private val failure = FailStop()
    private var linkKey: String? = null
    private var archive = 0

    private var sumEntry: ArchiveEntry? = null
    private var sumSize = 0L

    /** When set, a crc record whose body does not match its sum is reported here instead of failing the reader. */
    internal var onMismatch: ((ArchiveEntry, ArchiveFormatException) -> Unit)? = null

    /** The largest body a directory may claim; [CpioStreamSink] lowers it to fit its lookahead. */
    internal var directoryBodyLimit: Long = Long.MAX_VALUE

    /** True once [next] returned null because the input ended, rather than at a trailer. */
    internal var atInputEnd: Boolean = false
        private set

    /**
     * For [CpioStreamSink]: the hard-link group of [current], as its device and inode, or null
     * when the record has a single link. Groups are scoped to one archive of a sequence.
     */
    @InternalArchiveKodecApi public val currentLinkKey: String? get() = linkKey

    /** The entry [next] returned last, or null before the first and after the end. */
    public var current: ArchiveEntry? = null
        private set

    /**
     * Move to the next record and return it, or null at the trailer or the end of the input.
     * After any exception the reader is failed and later calls rethrow it.
     *
     * @throws ArchiveFormatException for a damaged or truncated header, or a crc sum mismatch.
     * @throws io.github.yuroyami.archivekodec.security.ArchivePathException for an unsafe name, when the limits reject them.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException past [ArchiveLimits.maxEntries].
     */
    @Throws(ArchiveException::class)
    public fun next(): ArchiveEntry? = failure.guarded { nextRecord() }

    private fun nextRecord(): ArchiveEntry? {
        consume(remaining, null)
        skip(padding)
        padding = 0
        current = null
        linkKey = null
        if (ended) return null
        val pos = input.streamPosition
        if (!input.ensure(1)) {
            if (!started) throw ArchiveFormatException("cpio: missing header", 0)
            ended = true
            atInputEnd = true
            return null
        }
        started = true
        input.ensure(6)
        val prefix = input.buffer.copyOfRange(input.position, input.position + minOf(6, input.available))
        val record = when {
            isBinaryCpioMagic(prefix) -> binary(pos, prefix[0] == 0xc7.toByte())
            prefix.size < 6 -> throw ArchiveFormatException("cpio: truncated header magic", pos)
            else -> when (prefix.decodeToString()) {
                "070701", "070702" -> newc(pos, prefix[5] == '2'.code.toByte())
                "070707" -> odc(pos)
                else -> throw ArchiveFormatException("cpio: unrecognized header magic", pos)
            }
        }
        if (record == null) { ended = true; return null }
        current = record
        return record
    }

    /** newc and crc: 110-byte header, name and body each padded to four bytes. */
    private fun newc(pos: Long, crc: Boolean): ArchiveEntry? {
        val h = header(110)
        fun field(i: Int): Long = number(h, 6 + i * 8, 8, 16, pos)
        val mode = field(1)
        val mtime = field(5)
        val size = field(6)
        val nameSize = field(11)
        val checksum = if (crc) field(12) else null
        val owner = CpioOwner.lenient { CpioOwner(field(2), field(3), field(9), field(10)) }
        if (field(4) > 1) linkKey = "$archive:n:${field(7)}:${field(8)}:${field(0)}"
        val name = name(pos + 110, nameSize)
        skip(align4(pos + 110 + nameSize) - (pos + 110 + nameSize))
        return start(name, pos + 110, size, mode, mtime, checksum, pos + 102, align4(size) - size, owner)
    }

    /** odc: 76-byte octal header, no padding. */
    private fun odc(pos: Long): ArchiveEntry? {
        val h = header(76)
        fun field(offset: Int, width: Int = 6) = number(h, offset, width, 8, pos)
        val mode = field(18)
        val mtime = field(48, 11)
        val nameSize = field(59)
        val size = field(65, 11)
        val owner = CpioOwner.lenient { field(42).let { rdev -> CpioOwner(field(24), field(30), rdev / 256, rdev % 256) } }
        if (field(36) > 1) linkKey = "$archive:o:${field(6)}:${field(12)}"
        val name = name(pos + 76, nameSize)
        return start(name, pos + 76, size, mode, mtime, null, pos, 0, owner)
    }

    /** Old binary cpio: thirteen 16-bit words, name and body each padded to two bytes. */
    private fun binary(pos: Long, littleEndian: Boolean): ArchiveEntry? {
        val h = header(26)
        fun word(i: Int): Long {
            val a = h[2 * i].toInt() and 0xFF
            val b = h[2 * i + 1].toInt() and 0xFF
            return (if (littleEndian) (b shl 8) or a else (a shl 8) or b).toLong()
        }
        val mode = word(3)
        val mtime = (word(8) shl 16) or word(9)
        val nameSize = word(10)
        val size = (word(11) shl 16) or word(12)
        if (word(6) > 1) linkKey = "$archive:o:${word(1)}:${word(2)}"
        val name = name(pos + 26, nameSize)
        skip(nameSize and 1)
        return start(name, pos + 26, size, mode, mtime, null, pos, size and 1, CpioOwner(word(4), word(5), word(7) / 256, word(7) % 256))
    }

    private fun start(
        nameBytes: ByteArray, nameStart: Long, size: Long, mode: Long, mtime: Long, checksum: Long?, checksumOffset: Long, pad: Long,
        owner: CpioOwner,
    ): ArchiveEntry? {
        if (nameBytes.contentEquals(TRAILER)) {
            linkKey = null
            if (size != 0L) throw ArchiveFormatException("cpio: trailer has a data body", nameStart, "TRAILER!!!")
            if (checksum != null && checksum != 0L) throw ArchiveFormatException("cpio: byte-sum checksum mismatch (expected $checksum, got 0)", checksumOffset, "TRAILER!!!")
            return null
        }
        limits.checkEntryCount(++count)
        val name = nameDecoder.decodeStoredName(nameBytes, nameStart)
        val isDirectory = (mode and 0xF000L) == 0x4000L
        val entry = ArchiveEntry(name, if (isDirectory) 0L else size, isDirectory) {
            lastModifiedEpochSeconds = mtime
            unixMode = mode.toInt()
            owner.applyTo(this, mode)
        }.withNameBytes(nameBytes).locatedAt(input.streamPosition)
        if (isDirectory) linkKey = null
        if (limits.rejectUnsafeNames && !PathGuard.isRootDirectory(entry)) PathGuard.sanitize(entry.name)
        duplicates?.add(entry)
        // A directory's stored body is skipped and reports no data, as CpioReader reports it.
        remaining = size
        padding = pad
        expectedSum = checksum
        sum = 0
        sumOffset = checksumOffset
        sumEntry = entry
        sumSize = size
        if (isDirectory && size > directoryBodyLimit) {
            throw ArchiveUnsupportedException("cpio: directory '$name' has a body of $size bytes", nameStart, name)
        }
        if (isDirectory || (checksum != null && size == 0L)) consume(size, null)
        return entry
    }

    /**
     * Stream the current record's data, or the part not read yet, to [sink]; return the bytes
     * written. [limits] bound the record's size: a record larger than they allow is refused
     * before anything is consumed, and [next] can skip it. After any other exception the reader
     * is failed and later calls rethrow it.
     * @throws ArchiveException for a truncated archive, a crc sum mismatch or a sink failure.
     */
    @Throws(ArchiveException::class)
    @JvmOverloads
    public fun read(sink: ByteSink, limits: ArchiveLimits = this.limits): Long {
        failure.check()
        val entry = current ?: throw IllegalStateException("no current entry; call next() first")
        if (entry.isDirectory) return 0
        // A refused size consumes nothing: the reader stays usable and next() skips the record.
        limits.checkOutputSize(remaining)
        return failure.guarded { consume(remaining, sink) }
    }

    /**
     * The current record's data as a source, for a decoder or another writer. A failure of the
     * source fails the reader, as one of [read] does. Like [read], it refuses an entry larger
     * than the reader's [ArchiveLimits.maxUncompressedBytes], leaving the reader usable.
     */
    public fun data(): ByteSource = ByteSource { into, offset, length ->
        failure.check()
        if (current == null) throw IllegalStateException("no current entry; call next() first")
        // The same size rule as read, and like it, a refusal consumes nothing.
        limits.checkOutputSize(remaining)
        failure.guarded { dataRead(into, offset, length) }
    }

    private fun dataRead(into: ByteArray, offset: Int, length: Int): Int {
        val entry = current ?: throw IllegalStateException("no current entry; call next() first")
        return if (remaining == 0L || entry.isDirectory) -1 else {
            val n = minOf(remaining, length.toLong()).toInt()
            var copied = 0
            consume(n.toLong()) { b, o, count -> b.copyInto(into, offset + copied, o, o + count); copied += count }
            n
        }
    }

    /** Pass [count] body bytes to [sink], or drop them, summing them for a crc record. */
    private fun consume(count: Long, sink: ByteSink?): Long {
        var left = count
        while (left > 0) {
            if (!input.ensure(1)) throw ArchiveFormatException("cpio: '${current?.name}' is truncated", input.streamPosition, current?.name)
            val n = minOf(left, input.available.toLong()).toInt()
            if (expectedSum != null) for (i in input.position until input.position + n) sum += input.buffer[i].toLong() and 0xFF
            sink?.write(input.buffer, input.position, n)
            input.position += n
            left -= n
            remaining -= n
        }
        val expected = expectedSum
        if (remaining == 0L && expected != null) {
            expectedSum = null
            val actual = sum and 0xFFFFFFFFL
            if (actual != expected) {
                val mismatch = ArchiveFormatException("cpio: byte-sum checksum mismatch (expected $expected, got $actual)", sumOffset, sumEntry?.name)
                val deferred = onMismatch
                if (deferred != null && sumSize > 0) deferred(sumEntry!!, mismatch) else throw mismatch
            }
        }
        return count
    }

    private fun header(size: Int): ByteArray {
        val h = ByteArray(size)
        input.readFully(h, 0, size, "cpio header")
        return h
    }

    private fun name(offset: Long, length: Long): ByteArray {
        if (length < 1) throw ArchiveFormatException("cpio: empty name field", offset)
        if (length > 64 * 1024) throw ArchiveFormatException("cpio: name field of $length bytes is too long", offset)
        val bytes = ByteArray(length.toInt())
        input.readFully(bytes, 0, bytes.size, "cpio name")
        if (bytes.last().toInt() != 0) throw ArchiveFormatException("cpio: missing name terminator", offset)
        return bytes.copyOf(bytes.indexOf(0))
    }

    private fun skip(count: Long) {
        var left = count
        while (left > 0) {
            if (!input.ensure(1)) throw ArchiveFormatException("cpio: archive is truncated", input.streamPosition)
            val n = minOf(left, input.available.toLong()).toInt()
            input.position += n
            left -= n
        }
    }

    private fun align4(v: Long): Long = (v + 3) and -4L

    /**
     * After a trailer, skip zero padding to the next archive of a sequence, as the kernel reads an
     * initramfs. Returns true when another archive starts, false at the end of the input, and
     * null when the input ran short ([CpioStreamSink] signals that with [Starved]); a later call
     * goes on where this one stopped.
     */
    internal fun resumeAfterTrailer(): Boolean? = failure.guarded {
        check(ended) { "no trailer to resume after" }
        try {
            while (true) {
                if (!input.ensure(1)) return@guarded false
                if (input.buffer[input.position].toInt() != 0) break
                input.position++
            }
        } catch (_: Starved) {
            return@guarded null
        }
        if (input.streamPosition and 3L != 0L) throw ArchiveFormatException("initramfs: cpio header is not four-byte aligned", input.streamPosition)
        ended = false
        archive++
        true
    }

    private fun number(b: ByteArray, off: Int, len: Int, radix: Int, headerOffset: Long): Long {
        var v = 0L
        for (i in off until off + len) {
            val c = b[i].toInt() and 255
            val d = when (c) {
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

    private companion object {
        val TRAILER = "TRAILER!!!".encodeToByteArray()
    }
}

/** Hears about the entries a [CpioStreamSink] finds, and their data, as the bytes arrive. */
public interface CpioStreamVisitor {
    /** A new entry begins; its data, if any, follows through [onData]. */
    @Throws(ArchiveException::class)
    public fun onEntry(entry: ArchiveEntry)

    /** The next piece of the current entry's data. The array is reused after this returns. */
    @Throws(ArchiveException::class)
    public fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int)
}

/** The queue of a [CpioStreamSink] ran dry before the input ended. */
internal class Starved : Throwable()

/**
 * Reads a cpio archive from bytes pushed into it, the push-side partner of [CpioStreamReader]:
 * write the archive to this sink in any pieces, for instance as the output of
 * `Codecs.GZIP.decompress(source, sink, limits)`, and the [visitor] hears about each record and
 * its data as they arrive. Call [finish] after the last byte. It reads what [CpioStreamReader]
 * reads, refuses the same and reports records the same way, earlier links of a newc hard-link
 * group included. Memory stays near one header and one pushed piece: the sink holds pushed bytes
 * until they make a whole header, a name of up to 64 KiB included. A directory whose header
 * claims a body of more than 32 KiB is refused with [ArchiveUnsupportedException]; archivers
 * write directories without a body. Not thread-safe.
 *
 * Bytes after the trailer are ignored, as [CpioReader] ignores them. Like [CpioStreamReader] the
 * sink is fail-stop: once [write] or [finish] throws, including for an exception from the
 * [visitor], every later [write] or [finish] rethrows that same exception.
 */
public class CpioStreamSink @JvmOverloads public constructor(
    private val visitor: CpioStreamVisitor,
    limits: ArchiveLimits = ArchiveLimits.DEFAULT,
    nameDecoder: ArchiveNameDecoder = ArchiveNameDecoder.UTF8,
) : ByteSink {
    private var queue = ByteArray(LOOKAHEAD)
    private var head = 0
    private var tail = 0
    private var finishing = false
    private var resuming = false
    private val reader = CpioStreamReader(ByteSource { into, offset, length -> take(into, offset, length) }, limits, nameDecoder)
        .also { it.directoryBodyLimit = 32L * 1024 }
    private var entry: ArchiveEntry? = null
    private var left = 0L
    private var ended = false
    private val piece = ByteArray(64 * 1024)
    private val failure = FailStop()

    /** Read every archive of a sequence, skipping zero padding between them, as an initramfs holds them. */
    internal var sequence: Boolean = false

    /** Called after each trailer when [sequence] is on. */
    internal var onTrailer: (() -> Unit)? = null

    /** True once the sink ended at a trailer, not at the end of the input. */
    internal var endedAtTrailer: Boolean = false
        private set

    /**
     * For a reader that refuses a damaged entry only when it is read, as [CpioReader] does: when
     * set, a crc record with a body that does not match its sum is reported here, after its data
     * passed, instead of failing the sink. A record without a body still fails it.
     */
    @InternalArchiveKodecApi public var onChecksumMismatch: ((ArchiveEntry, ArchiveFormatException) -> Unit)?
        get() = reader.onMismatch
        set(value) { reader.onMismatch = value }

    /** The hard-link group of the entry [CpioStreamVisitor.onEntry] was last called with; see [CpioStreamReader.currentLinkKey]. */
    @InternalArchiveKodecApi public val currentLinkKey: String? get() = reader.currentLinkKey

    override fun write(bytes: ByteArray, offset: Int, length: Int): Unit = failure.guarded {
        if (ended) return@guarded
        append(bytes, offset, length)
        drive()
    }

    /**
     * Check that the archive ended cleanly, reading what the sink still holds.
     * @throws ArchiveFormatException for a truncated archive, or the failure that stopped the sink.
     */
    @Throws(ArchiveException::class)
    public fun finish(): Unit = failure.guarded {
        finishing = true
        drive()
    }

    private fun append(bytes: ByteArray, offset: Int, length: Int) {
        if (queue.size - tail < length) {
            val held = tail - head
            if (queue.size < held + length) queue = queue.copyOf(maxOf(queue.size * 2, held + length))
            queue.copyInto(queue, 0, head, tail)
            head = 0
            tail = held
        }
        bytes.copyInto(queue, tail, offset, offset + length)
        tail += length
    }

    private fun take(into: ByteArray, offset: Int, length: Int): Int {
        val held = tail - head
        if (held == 0) {
            if (finishing) return -1
            if (resuming) throw Starved()
            throw IllegalStateException("cpio: a record needs more than ${LOOKAHEAD / 1024} KiB before its data")
        }
        val n = minOf(held, length)
        queue.copyInto(into, offset, head, head + n)
        head += n
        if (head == tail) { head = 0; tail = 0 }
        return n
    }

    private fun drive() {
        while (!ended) {
            val current = entry
            if (current != null && left > 0) {
                val held = tail - head
                if (held == 0 && !finishing) return
                val n = reader.data().read(piece, 0, minOf(left, piece.size.toLong()).let { if (finishing) it.toInt() else minOf(it.toInt(), held) })
                if (n < 0) throw ArchiveFormatException("cpio: '${current.name}' is truncated", null, current.name)
                left -= n
                visitor.onData(current, piece, 0, n)
                continue
            }
            if (resuming) {
                when (reader.resumeAfterTrailer()) {
                    null -> return
                    false -> { ended = true; return }
                    true -> resuming = false
                }
            }
            if (!finishing && tail - head < LOOKAHEAD) return
            val next = reader.next()
            if (next == null) {
                entry = null
                if (sequence && !reader.atInputEnd) {
                    onTrailer?.invoke()
                    resuming = true
                    continue
                }
                endedAtTrailer = !reader.atInputEnd
                ended = true
                return
            }
            entry = next
            left = if (next.isDirectory) 0 else next.size
            visitor.onEntry(next)
        }
    }

    private companion object {
        /** Enough for a header, a 64 KiB name and the padding around them. */
        const val LOOKAHEAD = 128 * 1024
    }
}
