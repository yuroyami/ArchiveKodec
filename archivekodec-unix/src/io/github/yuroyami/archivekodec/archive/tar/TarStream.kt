package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveWriter
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.jvm.JvmOverloads

/**
 * Writes a TAR entry by entry to a [ByteSink], reading each entry's data as it goes, so neither
 * the archive nor any member has to fit in memory. It writes what [TarWriter] writes. Call
 * [finish] to write the end records. For a `.tar.gz`, give it the sink of a compressor
 * (`Codecs.GZIP.encoder(sink)`) and finish that after this writer.
 *
 * The writer is fail-stop: once a call has handed any byte to the sink and then fails, for a
 * failure of the data source, the sink, or data that ends early, the archive in the sink is
 * incomplete, and every later [put] or [finish] rethrows that same exception without writing. A
 * failure before anything is written, such as a refused name, leaves the writer
 * usable. A source read that returns 0, or more than was asked, is refused with
 * [ArchiveFormatException].
 *
 * Threads: not thread-safe, and single use. It does not close the sink it was given (docs/threads.md).
 */
public class TarStreamWriter(sink: ByteSink, private val options: TarWriteOptions) : ArchiveWriter {
    /** A writer with [TarWriteOptions.DEFAULT], which drops what TAR cannot hold. */
    public constructor(sink: ByteSink) : this(sink, TarWriteOptions.DEFAULT)

    private var finished = false
    private val failure = FailStop()
    private val out = failure.tracking(sink)
    private val buffer = ByteArray(64 * 1024)

    /**
     * Write [entry] as [TarWriter] describes: memory stays at a 64 KiB buffer whatever the entry's
     * size. Everything is checked before a byte is written, so a refused entry leaves the archive
     * as it was.
     *
     * @throws ArchiveFormatException for an invalid name or link target, a socket, a source of
     *   unknown size, or, when the writer is strict, metadata TAR drops; and, after the header is
     *   written, for data that ends before or runs past its size, or a nonzero byte in a hole,
     *   which stops the writer.
     * @throws IllegalStateException after [finish], or when the entry's data source was read already.
     * @throws ArchiveException when the source or the sink fails, or the failure that stopped the writer.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun put(entry: EntrySpec): Unit = failure.guardedWrite {
        check(!finished) { "the TAR stream is finished" }
        TarEntryWriter.write(entry, TarEntryWriter.plan(entry, options.strict), buffer, out)
    }

    /**
     * Write the two zero records that end the archive. Later calls do nothing once they were
     * written, and rethrow the failure if writing them, or an earlier call, failed.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun finish(): Unit = failure.guardedWrite {
        if (finished) return@guardedWrite
        finished = true
        out.write(ByteArray(TarWriter.END_SIZE), 0, TarWriter.END_SIZE)
    }
}

/**
 * Reads a TAR forward from a [ByteSource], one entry at a time, without seeking: [next] moves
 * to the next entry, skipping whatever of the current one's data was not read, and [read]
 * streams the current entry's data. It understands ustar, GNU long names and links, and pax
 * paths, link paths, sizes and times. A sparse member reads with zeros for its holes, as from
 * [TarReader]. Names are
 * checked as [ArchiveOpenOptions.rejectUnsafeNames] says. Not thread-safe.
 *
 * The reader is fail-stop: once [next], [read] or a [data] source throws, the reader is
 * failed and every later call to them rethrows that same exception. It reads forward and
 * cannot rewind, so after a refused or damaged entry it cannot tell where the next header
 * starts. A refused name is such a failure too; to list past unsafe names,
 * leave [ArchiveOpenOptions.rejectUnsafeNames] off and check each [ArchiveEntry.name] yourself,
 * with [io.github.yuroyami.archivekodec.security.PathGuard] for example.
 * A size refusal is the one exception: when [read] or a [data] source refuses an entry because
 * what is left of it exceeds [ArchiveLimits.maxUncompressedBytes], nothing was consumed, so the
 * reader stays usable and [next] skips it.
 *
 * For a `.tar.gz` and the like, give it the decoder's source, such as `Codecs.GZIP.source(input)`.
 *
 * Threads: not thread-safe, and single use. It does not close the source it was given (docs/threads.md).
 */
public class TarStreamReader public constructor(
    source: ByteSource,
    options: ArchiveOpenOptions,
) {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: ByteSource) : this(source, ArchiveOpenOptions.DEFAULT)

    private val limits: ArchiveLimits = options.limits
    private val input = SourceBuffer(source)

    /** Bytes of the current entry left to read, its stored bytes left in the archive, and what to skip after them. */
    private var remaining = 0L
    private var stored = 0L
    private var padding = 0L
    private var sparse: SparseCursor? = null
    private var ended = false
    /** A symbolic link's target, served as its data as TarReader reads it, and how much was. */
    private var linkData: ByteArray? = null
    private var linkServed = 0

    /** The entry [next] returned last, or null before the first and after the end. */
    public var current: ArchiveEntry? = null
        private set

    /** The target of [current] as the archive stores it, for a symbolic link; null otherwise. */
    @ArchiveKodecSpi public val currentLinkBytes: ByteArray? get() = linkData

    private val headers = TarHeaderState(options)
    private val failure = FailStop()

    /**
     * Move to the next entry and return it, or null at the end of the archive. After any
     * exception the reader is failed and later calls rethrow it.
     *
     * @throws ArchiveFormatException for a damaged or truncated header.
     * @throws ArchiveUnsupportedException for a sparse format or a pax header that this reader does not support.
     * @throws io.github.yuroyami.archivekodec.security.ArchivePathException for a name that the options refuse.
     * @throws DecompressionBombException past [ArchiveLimits.maxEntries].
     */
    @Throws(ArchiveException::class)
    public fun next(): ArchiveEntry? = failure.guarded { nextEntry() }

    private fun nextEntry(): ArchiveEntry? {
        skip(stored + padding)
        remaining = 0
        stored = 0
        padding = 0
        sparse = null
        current = null
        linkData = null
        if (ended) return null
        val record = ByteArray(BLOCK)
        while (true) {
            val at = input.streamPosition
            if (!headers.inMember && !input.ensure(BLOCK) && restIsZero()) { ended = true; return null } // a TAR may lack its end records
            input.readFully(record, 0, BLOCK, "TAR header")
            when (val step = headers.onRecord(record, at)) {
                TarHeaderState.Step.End -> { ended = true; return null }
                TarHeaderState.Step.More -> Unit
                is TarHeaderState.Step.Metadata -> {
                    val dataAt = input.streamPosition
                    val data = ByteArray(step.size)
                    input.readFully(data, 0, data.size, "TAR metadata record")
                    skip(step.padding.toLong())
                    headers.onMetadata(step.type, data, dataAt)
                }
                is TarHeaderState.Step.Skip -> skip(step.bytes)
                is TarHeaderState.Step.Entry -> {
                    stored = step.stored
                    padding = step.skipAfter
                    sparse = step.sparse?.let { SparseCursor(it) }
                    remaining = step.sparse?.realSize ?: step.stored
                    linkData = if (step.entry.isSymbolicLink) step.linkBytes else null
                    linkServed = 0
                    current = step.entry
                    return step.entry
                }
            }
        }
    }

    /** True when nothing but zeros is left of a last, partial record. */
    private fun restIsZero(): Boolean {
        for (i in 0 until input.available) if (input.buffer[input.position + i].toInt() != 0) return false
        return true
    }

    private fun checkSize(limits: ArchiveLimits) {
        limits.checkOutputSize(remaining)
        // Holes cost no input, so a sparse member is measured against all of the archive read so far.
        if (sparse != null) limits.checkRatio(maxOf(stored, input.streamPosition), remaining)
    }

    /**
     * Stream the current entry's data, or the part not read yet, to [sink]; return the bytes
     * written. [limits] bound the entry's size: an entry larger than they allow is refused
     * before anything is consumed, and [next] can skip it. After any other exception the reader
     * is failed and later calls rethrow it.
     * @throws ArchiveException for a truncated archive or a sink failure.
     */
    @Throws(ArchiveException::class)
    @JvmOverloads
    public fun read(sink: ByteSink, limits: ArchiveLimits = this.limits): Long {
        failure.check()
        val entry = current ?: throw IllegalStateException("no current entry; call next() first")
        checkSize(limits)
        return failure.guarded { copyTo(sink, entry) }
    }

    private fun copyTo(sink: ByteSink, entry: ArchiveEntry): Long {
        var written = 0L
        linkData?.let { link ->
            if (linkServed < link.size) sink.write(link, linkServed, link.size - linkServed)
            written += link.size - linkServed
            linkServed = link.size
        }
        while (remaining > 0) {
            val hole = sparse?.hole ?: 0L
            val n: Int
            if (hole > 0) {
                n = minOf(hole, ZEROS.size.toLong()).toInt()
                sink.write(ZEROS.copyOf(n), 0, n)
            } else {
                n = piece(entry)
                sink.write(input.buffer, input.position, n)
                input.position += n
                stored -= n
            }
            sparse?.advance(n)
            remaining -= n
            written += n
        }
        return written
    }

    /** How many bytes of the current run of stored data the buffer holds, filled if it was empty. */
    private fun piece(entry: ArchiveEntry): Int {
        if (!input.ensure(1)) throw ArchiveFormatException("TAR: '${entry.name}' is truncated", input.streamPosition, entry.name)
        return minOf(sparse?.run ?: remaining, input.available.toLong()).toInt()
    }

    /**
     * The current entry's data as a source, for a decoder or another writer. A failure of the
     * source fails the reader, as one of [read] does. Like [read], it refuses an entry larger
     * than the reader's [ArchiveLimits.maxUncompressedBytes], leaving the reader usable.
     */
    public fun data(): ByteSource = ByteSource { into, offset, length ->
        failure.check()
        if (current == null) throw IllegalStateException("no current entry; call next() first")
        // The same size rule as read, and like it, a refusal consumes nothing.
        checkSize(limits)
        failure.guarded { dataRead(into, offset, length) }
    }

    private fun dataRead(into: ByteArray, offset: Int, length: Int): Int =
        when {
            current == null -> throw IllegalStateException("no current entry; call next() first")
            linkData.let { it != null && linkServed < it.size } -> {
                val link = linkData!!
                val n = minOf(length, link.size - linkServed)
                link.copyInto(into, offset, linkServed, linkServed + n)
                linkServed += n
                n
            }
            remaining == 0L -> -1
            else -> {
                val hole = sparse?.hole ?: 0L
                val n: Int
                if (hole > 0) {
                    n = minOf(hole, length.toLong()).toInt()
                    into.fill(0, offset, offset + n)
                } else {
                    n = minOf(piece(current!!), length)
                    input.buffer.copyInto(into, offset, input.position, input.position + n)
                    input.position += n
                    stored -= n
                }
                sparse?.advance(n)
                remaining -= n
                n
            }
        }

    private fun skip(count: Long) {
        var left = count
        while (left > 0) {
            if (!input.ensure(1)) throw ArchiveFormatException("TAR: archive is truncated", input.streamPosition)
            val n = minOf(left, input.available.toLong()).toInt()
            input.position += n
            left -= n
        }
    }

    private companion object {
        const val BLOCK = 512
        val ZEROS = ByteArray(1 shl 16)
    }
}

/** Hears about the entries a [TarStreamSink] finds, and their data, as the bytes arrive. */
public interface TarStreamVisitor {
    /** A new entry begins; its data, if any, follows through [onData]. */
    @Throws(ArchiveException::class)
    public fun onEntry(entry: ArchiveEntry)

    /** The next piece of the current entry's data. The array is reused after this returns. */
    @Throws(ArchiveException::class)
    public fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int)
}

/**
 * Reads a TAR from bytes pushed into it, the push-side partner of [TarStreamReader]: write the
 * archive to this sink in any pieces, for instance as the output of
 * `Codecs.GZIP.decompress(source, sink, limits)`, and the [visitor] hears about each entry
 * and its data as they arrive. Memory stays near one header and the metadata records, whatever
 * the archive's size. The holes of a sparse member arrive as zeros. Call [finish] after the last byte, to check that the archive was complete.
 * It reads what [TarStreamReader] reads and refuses the same. Not thread-safe.
 *
 * Like [TarStreamReader], the sink is fail-stop: once [write] or [finish] throws, including
 * for an exception from the [visitor], the sink is failed and every later [write] or [finish]
 * rethrows that same exception, since it cannot tell where the next header starts. To list
 * past unsafe names, leave [ArchiveOpenOptions.rejectUnsafeNames] off and check each
 * [ArchiveEntry.name] in [TarStreamVisitor.onEntry] yourself.
 */
public class TarStreamSink public constructor(
    private val visitor: TarStreamVisitor,
    options: ArchiveOpenOptions,
) : ByteSink {
    /** Report to [visitor] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(visitor: TarStreamVisitor) : this(visitor, ArchiveOpenOptions.DEFAULT)

    private val limits: ArchiveLimits = options.limits
    private val headers = TarHeaderState(options)
    private val header = ByteArray(512)
    private var headerFill = 0
    private var metadata: ByteArray? = null
    private var metadataType = ' '
    private var metadataFill = 0
    private var metadataPadding = 0
    private var metadataAt = 0L
    private var entry: ArchiveEntry? = null
    /** The current entry's stored bytes still to come, then the bytes to skip. */
    private var data = 0L
    private var skip = 0L
    private var sparse: SparseCursor? = null
    private var position = 0L
    private var ended = false
    private val failure = FailStop()

    /** The stored link target of the entry [TarStreamVisitor.onEntry] was last called with, for a link; null otherwise. */
    @ArchiveKodecSpi public var currentLinkBytes: ByteArray? = null
        private set

    override fun write(bytes: ByteArray, offset: Int, length: Int): Unit = failure.guarded { push(bytes, offset, length) }

    private fun push(bytes: ByteArray, offset: Int, length: Int) {
        var at = offset
        val end = offset + length
        while (at < end) {
            val n: Int
            when {
                ended -> return // after the end records, padding to the record size may follow
                data > 0 -> {
                    n = minOf(sparse?.run ?: data, (end - at).toLong()).toInt()
                    visitor.onData(entry!!, bytes, at, n)
                    data -= n
                    sparse?.let { it.advance(n); holes(it) }
                }
                skip > 0 -> n = minOf(skip, (end - at).toLong()).toInt().also { skip -= it }
                metadata != null -> {
                    val record = metadata!!
                    n = minOf(record.size - metadataFill, end - at)
                    bytes.copyInto(record, metadataFill, at, at + n)
                    metadataFill += n
                    if (metadataFill == record.size) {
                        headers.onMetadata(metadataType, record, metadataAt)
                        metadata = null
                        skip = metadataPadding.toLong()
                    }
                }
                else -> {
                    n = minOf(512 - headerFill, end - at)
                    bytes.copyInto(header, headerFill, at, at + n)
                    headerFill += n
                    if (headerFill == 512) {
                        headerFill = 0
                        onHeader(position + n - 512)
                    }
                }
            }
            at += n
            position += n
        }
    }

    /** Report the hole that [cursor] stands at, if any, as zeros. */
    private fun holes(cursor: SparseCursor) {
        while (cursor.hole > 0) {
            val n = minOf(cursor.hole, 1L shl 16).toInt()
            visitor.onData(entry!!, ByteArray(n), 0, n)
            cursor.advance(n)
        }
    }

    private fun onHeader(at: Long) {
        when (val step = headers.onRecord(header, at)) {
            TarHeaderState.Step.End -> ended = true
            TarHeaderState.Step.More -> Unit
            is TarHeaderState.Step.Metadata -> {
                metadata = ByteArray(step.size)
                metadataType = step.type
                metadataFill = 0
                metadataPadding = step.padding
                metadataAt = at + 512
                if (step.size == 0) { headers.onMetadata(step.type, ByteArray(0), metadataAt); metadata = null; skip = step.padding.toLong() }
            }
            is TarHeaderState.Step.Skip -> skip = step.bytes
            is TarHeaderState.Step.Entry -> {
                // An entry's data must fit the limits, as for TarStreamReader.read.
                limits.checkOutputSize(step.sparse?.realSize ?: step.stored)
                if (step.sparse != null) limits.checkRatio(maxOf(step.stored, at), step.sparse.realSize)
                entry = step.entry
                currentLinkBytes = step.linkBytes
                visitor.onEntry(step.entry)
                // A symbolic link's data is its target, as TarReader and TarStreamReader give it.
                val link = step.linkBytes
                if (step.entry.isSymbolicLink && link != null && link.isNotEmpty()) visitor.onData(step.entry, link, 0, link.size)
                data = step.stored
                skip = step.skipAfter
                sparse = step.sparse?.let { SparseCursor(it) }?.also { holes(it) }
            }
        }
    }

    /**
     * Check that the archive ended cleanly: no entry, record or header was cut short.
     * @throws ArchiveFormatException for a truncated archive, or the failure that stopped the sink.
     */
    @Throws(ArchiveException::class)
    public fun finish(): Unit = failure.guarded {
        if (data > 0) throw ArchiveFormatException("TAR: '${entry?.name}' is truncated", position, entry?.name)
        if (!ended && ((headerFill != 0 && (0 until headerFill).any { header[it].toInt() != 0 }) || headers.inMember || metadata != null || skip > 0)) throw ArchiveFormatException("TAR: archive is truncated", position)
    }
}
