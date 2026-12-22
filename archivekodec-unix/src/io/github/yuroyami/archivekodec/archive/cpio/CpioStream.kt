package io.github.yuroyami.archivekodec.archive.cpio

import io.github.yuroyami.archivekodec.archive.NameChecks
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveWriter
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.PathGuard
import kotlin.jvm.JvmOverloads
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * Writes a cpio archive to a [ByteSink] one member at a time, so the archive and its members
 * never sit in memory whole: [CpioWriter.Dialect.NEWC] or [CpioWriter.Dialect.ODC], with the
 * same records as [CpioWriter] writes.
 *
 * Two things need more than one entry at a time, so [CpioWriter] has them and this writer does not:
 * [CpioWriter.Dialect.CRC], whose header holds a sum of the data that follows it, which the
 * constructor refuses with IllegalArgumentException; and hard links, since the first member of a
 * group stores how many names come later. `CpioWriter.write(entries, sink)` streams both.
 *
 * The writer is fail-stop: once a call has handed any byte to the sink and then fails, for a
 * failure of the data source, the sink, or data of the wrong size, the archive in the sink is
 * incomplete, and every later [put] or [finish] rethrows that same exception without writing. A
 * failure before anything is written, such as a refused name, leaves the writer
 * usable. A source read that returns 0, or more than was asked, is refused with
 * [ArchiveFormatException].
 *
 * Threads: not thread-safe, and single use. It does not close the sink it was given (docs/threads.md).
 */
public class CpioStreamWriter @Throws(IllegalArgumentException::class) constructor(sink: ByteSink, private val options: CpioWriteOptions) : ArchiveWriter {
    /** A writer with [CpioWriteOptions.DEFAULT], which writes newc. */
    public constructor(sink: ByteSink) : this(sink, CpioWriteOptions.DEFAULT)

    private val dialect = options.dialect
    private var finished = false
    private var count = 0L
    private val failure = FailStop()
    private val out = failure.tracking(sink)
    private val buffer = ByteArray(64 * 1024)

    init {
        require(dialect != CpioWriter.Dialect.CRC) { "cpio: the crc dialect needs each body's sum before the body; use CpioWriter" }
    }

    /**
     * Write [entry], reading its data as it goes.
     *
     * @throws ArchiveFormatException for a hard link, an entry [CpioWriter] refuses, or a source of
     *   unknown size; and, after the header is written, for data that ends before or runs past its
     *   size, which stops the writer.
     * @throws IllegalStateException after [finish], or when the entry's data source was read already.
     * @throws ArchiveException for a failure of the data or the sink, or the failure that stopped the writer.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun put(entry: EntrySpec): Unit = failure.guardedWrite {
        check(!finished) { "the cpio stream is finished" }
        if (entry.type == EntryType.HARD_LINK) {
            throw ArchiveFormatException("cpio: a hard link needs all the entries at once; use CpioWriter.write", entryName = entry.name)
        }
        val member = CpioWriter.member(entry, entry, count + 1, 1, options)
        val head = CpioWriter.recordHead(dialect, member.name, member.fields)
        count++
        out.write(head, 0, head.size)
        CpioWriter.writeData(member, buffer, out)
        CpioWriter.pad(dialect, member.size, out)
    }

    /**
     * Write the trailer that ends the archive. Later calls do nothing once it was written, and
     * rethrow the failure if writing it, or an earlier call, failed.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun finish(): Unit = failure.guardedWrite {
        if (finished) return@guardedWrite
        finished = true
        val trailer = CpioWriter.trailer(dialect)
        out.write(trailer, 0, trailer.size)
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
 * [ArchiveOpenOptions.rejectUnsafeNames] says. Not thread-safe.
 *
 * The reader is fail-stop: once [next], [read] or a [data] source throws, the reader is
 * failed and every later call to them rethrows that same exception. It reads forward and
 * cannot rewind, so after a refused or damaged record it cannot tell where the next header
 * starts. A refused name or a crc sum mismatch is such a failure too; to list past unsafe
 * names, leave [ArchiveOpenOptions.rejectUnsafeNames] off and check each [ArchiveEntry.name]
 * yourself, with [PathGuard] for example.
 * A size refusal is the one exception: when [read] or a [data] source refuses a record because
 * what is left of it exceeds [ArchiveLimits.maxUncompressedBytes], nothing was consumed, so the
 * reader stays usable and [next] skips it.
 *
 * To read a compressed archive forward, give it the decoder's source, such as
 * `Codecs.GZIP.source(input)`.
 */
public class CpioStreamReader public constructor(
    source: ByteSource,
    options: ArchiveOpenOptions,
) {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: ByteSource) : this(source, ArchiveOpenOptions.DEFAULT)

    private val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8
    private val input = SourceBuffer(source)
    private var remaining = 0L
    private var padding = 0L
    private var started = false
    private var ended = false
    private var count = 0
    /** The header of a crc record whose sum is not checked yet. */
    private var summed: CpioHeader? = null
    private var sum = 0L
    private val names = NameChecks(options)
    private val failure = FailStop()
    private var linkKey: String? = null
    private var archive = 0

    private var sumEntry: ArchiveEntry? = null

    /** When set, a crc record whose body does not match its sum is reported here instead of failing the reader. */
    @ArchiveKodecSpi public var onMismatch: ((ArchiveEntry, ArchiveFormatException) -> Unit)? = null

    /** The largest body a directory may claim; [CpioStreamSink] lowers it to fit its lookahead. */
    internal var directoryBodyLimit: Long = Long.MAX_VALUE

    /** True once [next] returned null because the input ended, rather than at a trailer. */
    internal var atInputEnd: Boolean = false
        private set

    /**
     * For [CpioStreamSink]: the hard-link group of [current], as its device and inode, or null
     * when the record has a single link. Groups are scoped to one archive of a sequence.
     */
    @ArchiveKodecSpi public val currentLinkKey: String? get() = linkKey

    /** The entry [next] returned last, or null before the first and after the end. */
    public var current: ArchiveEntry? = null
        private set

    /**
     * Move to the next record and return it, or null at the trailer or the end of the input.
     * After any exception the reader is failed and later calls rethrow it.
     *
     * @throws ArchiveFormatException for a damaged or truncated header, or a crc sum mismatch.
     * @throws io.github.yuroyami.archivekodec.security.ArchivePathException for a name that the options refuse.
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
        val bytes = ByteArray(CpioHeader.sizeAt(prefix, pos))
        input.readFully(bytes, 0, bytes.size, "cpio header")
        val header = CpioHeader.parse(bytes, pos)
        val stored = ByteArray(header.nameSize.toInt())
        input.readFully(stored, 0, stored.size, "cpio name")
        val nameBytes = header.name(stored)
        skip(header.namePadding)
        if (header.isTrailer(nameBytes)) { ended = true; return null }
        return start(header, nameBytes)
    }

    private fun start(header: CpioHeader, nameBytes: ByteArray): ArchiveEntry {
        limits.checkEntryCount(++count)
        val entry = header.entry(nameBytes, nameDecoder, input.streamPosition)
        if (!header.isDirectory && header.link != null) linkKey = "$archive:${header.link}"
        names.check(entry)
        // A directory's stored body is skipped and reports no data, as CpioReader reports it.
        remaining = header.size
        padding = header.dataPadding
        summed = header.takeIf { it.checksum != null }
        sum = 0
        sumEntry = entry
        if (header.isDirectory && header.size > directoryBodyLimit) {
            throw ArchiveUnsupportedException("cpio: directory '${entry.name}' has a body of ${header.size} bytes", header.nameStart, entry.name)
        }
        if (header.isDirectory || (summed != null && header.size == 0L)) consume(header.size, null)
        current = entry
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
            if (summed != null) for (i in input.position until input.position + n) sum += input.buffer[i].toLong() and 0xFF
            sink?.write(input.buffer, input.position, n)
            input.position += n
            left -= n
            remaining -= n
        }
        val header = summed
        if (remaining == 0L && header != null) {
            summed = null
            try {
                header.checkSum(sumEntry?.name, sum and 0xFFFFFFFFL)
            } catch (mismatch: ArchiveFormatException) {
                val deferred = onMismatch
                if (deferred != null && header.size > 0) deferred(sumEntry!!, mismatch) else throw mismatch
            }
        }
        return count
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
public class CpioStreamSink public constructor(
    private val visitor: CpioStreamVisitor,
    options: ArchiveOpenOptions,
) : ByteSink {
    /** Report to [visitor] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(visitor: CpioStreamVisitor) : this(visitor, ArchiveOpenOptions.DEFAULT)

    private var queue = ByteArray(LOOKAHEAD)
    private var head = 0
    private var tail = 0
    private var finishing = false
    private var resuming = false
    private val reader = CpioStreamReader(ByteSource { into, offset, length -> take(into, offset, length) }, options)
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
    @ArchiveKodecSpi public var onChecksumMismatch: ((ArchiveEntry, ArchiveFormatException) -> Unit)?
        get() = reader.onMismatch
        set(value) { reader.onMismatch = value }

    /** The hard-link group of the entry [CpioStreamVisitor.onEntry] was last called with; see [CpioStreamReader.currentLinkKey]. */
    @ArchiveKodecSpi public val currentLinkKey: String? get() = reader.currentLinkKey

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
