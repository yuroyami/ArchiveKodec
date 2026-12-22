package io.github.yuroyami.archivekodec.archive.ar

import io.github.yuroyami.archivekodec.archive.NameChecks
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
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
import io.github.yuroyami.archivekodec.security.PathGuard
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmOverloads

/** The largest GNU `//` name table [ArStreamReader] reads, in bytes. GNU `ar` writes a few kilobytes. */
internal const val MAX_NAME_TABLE: Long = 16L * 1024 * 1024

/** The longest member name the ar readers take: a BSD name or a long-name table entry. */
internal const val MAX_NAME: Int = 64 * 1024

/**
 * Writes a Unix `ar` archive to a [ByteSink] one member at a time, so the archive and its
 * members never sit in memory whole. It keeps and drops what [ArWriter] does. Names longer than
 * 16 bytes, or with a space, are stored inline after the header as BSD and macOS `ar` write them,
 * which GNU `ar` also reads. A GNU `//` name table and a symbol index would have to come before
 * every member, so the constructor refuses [ArWriteOptions.symbols] and [ArWriteOptions.thin]
 * with IllegalArgumentException.
 *
 * The writer is fail-stop: once a call has handed any byte to the sink and then fails, for a
 * failure of the data source, the sink, or data of the wrong size, the archive in the sink is
 * incomplete, and every later [put] or [finish] rethrows that same exception without
 * writing. A failure before anything is written, such as a refused name, leaves the
 * writer usable. A source read that returns 0, or more than was asked, is refused with
 * [ArchiveFormatException].
 *
 * Threads: not thread-safe, and single use. It does not close the sink it was given (docs/threads.md).
 */
public class ArStreamWriter @Throws(IllegalArgumentException::class) constructor(sink: ByteSink, private val options: ArWriteOptions) : ArchiveWriter {
    /** A writer with [ArWriteOptions.DEFAULT]. */
    public constructor(sink: ByteSink) : this(sink, ArWriteOptions.DEFAULT)

    private var started = false
    private var finished = false
    private val failure = FailStop()
    private val out = failure.tracking(sink)
    private val buffer = ByteArray(64 * 1024)

    init {
        require(options.symbols.isEmpty() && !options.thin) { "ar: a symbol index or a thin archive needs every member first; use ArWriter" }
    }

    /**
     * Write [entry], reading its data as it goes.
     *
     * @throws ArchiveFormatException for an entry [ArWriter] refuses, or a source of unknown size;
     *   and, after the header is written, for data that ends before or runs past its size, which
     *   stops the writer.
     * @throws IllegalStateException after [finish], or when the entry's data source was read already.
     * @throws ArchiveException for a failure of the data or the sink, or the failure that stopped the writer.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun put(entry: EntrySpec): Unit = failure.guardedWrite {
        check(!finished) { "the ar stream is finished" }
        val member = ArWriter.member(entry, options)
        start()
        val head = member.bsdHead()
        out.write(head, 0, head.size)
        entry.copyData("ar", buffer, out)
        if (member.bsdSize and 1 != 0L) out.write(ArWriter.PADDING, 0, 1)
    }

    /**
     * End the archive. ar has no end record, so this only writes the magic of an empty archive.
     * Later calls do nothing, unless writing, or an earlier call, failed: then they rethrow it.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun finish(): Unit = failure.guardedWrite {
        if (finished) return@guardedWrite
        finished = true
        start()
    }

    private fun start() {
        if (started) return
        started = true
        val magic = "!<arch>\n".encodeToByteArray()
        out.write(magic, 0, magic.size)
    }
}

/**
 * Reads a Unix `ar` archive forward from a [ByteSource], one member at a time, without
 * seeking: [next] moves to the next member, skipping whatever of the current one was not
 * read, and [read] streams the current member's data. It lists what [ArReader] lists: short,
 * GNU `//` table and BSD `#1/` names, skipping symbol indexes. GNU thin archives, whose data
 * lives outside the archive, are refused with [ArchiveUnsupportedException]. Names are checked
 * as [ArchiveOpenOptions.rejectUnsafeNames] says. A GNU `//` name table is held in memory and is
 * refused with [ArchiveFormatException] past 16 MiB; GNU `ar` writes tables of a few kilobytes.
 * Not thread-safe.
 *
 * The reader is fail-stop: once [next], [read] or a [data] source throws, the reader is
 * failed and every later call to them rethrows that same exception. It reads forward and
 * cannot rewind, so after a refused or damaged member it cannot tell where the next header
 * starts. A refused name is such a failure too; to list past unsafe names, leave
 * [ArchiveOpenOptions.rejectUnsafeNames] off and check each [ArchiveEntry.name] yourself, with
 * [PathGuard] for example.
 * A size refusal is the one exception: when [read] or a [data] source refuses a member because
 * what is left of it exceeds [ArchiveLimits.maxUncompressedBytes], nothing was consumed, so the
 * reader stays usable and [next] skips it.
 *
 * To read a compressed archive, give it the decoder's source, such as `Codecs.GZIP.source(input)`.
 */
public class ArStreamReader public constructor(
    source: ByteSource,
    options: ArchiveOpenOptions,
) {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: ByteSource) : this(source, ArchiveOpenOptions.DEFAULT)

    private val limits: ArchiveLimits = options.limits
    private val headers = ArHeaderState(options, thin = false)
    private val input = SourceBuffer(source)
    private var remaining = 0L
    private var padding = 0
    private var started = false
    private var ended = false
    private val names = NameChecks(options)
    private val failure = FailStop()

    /** The entry [next] returned last, or null before the first and after the end. */
    public var current: ArchiveEntry? = null
        private set

    /**
     * Move to the next member and return it, or null at the end of the archive. After any
     * exception the reader is failed and later calls rethrow it.
     *
     * @throws ArchiveFormatException for a damaged or truncated header.
     * @throws ArchiveUnsupportedException for a thin archive.
     * @throws io.github.yuroyami.archivekodec.security.ArchivePathException for a name that the options refuse.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException past [ArchiveLimits.maxEntries].
     */
    @Throws(ArchiveException::class)
    public fun next(): ArchiveEntry? = failure.guarded { nextMember() }

    private fun nextMember(): ArchiveEntry? {
        skip(remaining + padding)
        remaining = 0
        padding = 0
        current = null
        if (ended) return null
        if (!started) {
            val magic = ByteArray(8)
            if (!input.ensure(8)) throw ArchiveFormatException("ar: invalid archive magic", 0)
            input.readFully(magic, 0, 8, "ar magic")
            when (magic.decodeToString()) {
                ArHeaderState.MAGIC -> {}
                ArHeaderState.THIN_MAGIC -> throw ArchiveUnsupportedException("ar: a thin archive's members are outside it; read it with ArReader", 0)
                else -> throw ArchiveFormatException("ar: invalid archive magic", 0)
            }
            started = true
        }
        val header = ByteArray(ArHeaderState.HEADER_SIZE)
        while (true) {
            val pos = input.streamPosition
            // As in ArReader, only padding may stand where a header should be.
            val whole = input.ensure(header.size)
            if (whole) input.buffer.copyInto(header, 0, input.position, input.position + header.size)
            var step = if (whole) headers.onHeader(header, pos) else null
            if (step == null) {
                while (input.ensure(1)) {
                    for (i in input.position until input.end) if (!ArHeaderState.isPadding(input.buffer[i])) throw ArchiveFormatException(ArHeaderState.BAD_HEADER, pos)
                    input.position = input.end
                }
                ended = true
                return null
            }
            input.position += header.size
            if (step is ArHeaderState.Step.Name) {
                val name = ByteArray(step.length)
                input.readFully(name, 0, name.size, "ar member name")
                step = headers.onName(name, pos + header.size)
            }
            when (step) {
                is ArHeaderState.Step.Table -> {
                    limits.checkOutputSize(step.size.toLong())
                    // Read in pieces, so a table that claims more than the input holds allocates only what arrives.
                    val table = ByteArrayBuilder(minOf(step.size, 64 * 1024))
                    while (table.size < step.size) {
                        if (!input.ensure(1)) throw ArchiveFormatException("ar: name table is truncated", input.streamPosition, "//")
                        val n = minOf(step.size - table.size, input.available)
                        table.append(input.buffer, input.position, n)
                        input.position += n
                    }
                    headers.onTable(table.takeByteArray())
                    skip(step.padding.toLong())
                }
                is ArHeaderState.Step.Skip -> skip(step.size + step.padding)
                is ArHeaderState.Step.Entry -> {
                    names.check(step.entry)
                    remaining = step.size
                    padding = step.padding
                    current = step.entry
                    return step.entry
                }
                is ArHeaderState.Step.Name -> error("a name follows a header only")
            }
        }
    }

    /**
     * Stream the current member's data, or the part not read yet, to [sink]; return the bytes
     * written. [limits] bound the member's size: a member larger than they allow is refused
     * before anything is consumed, and [next] can skip it. After any other exception the reader
     * is failed and later calls rethrow it.
     * @throws ArchiveException for a truncated archive or a sink failure.
     */
    @Throws(ArchiveException::class)
    @JvmOverloads
    public fun read(sink: ByteSink, limits: ArchiveLimits = this.limits): Long {
        failure.check()
        val entry = current ?: throw IllegalStateException("no current entry; call next() first")
        // A refused size consumes nothing: the reader stays usable and next() skips the member.
        limits.checkOutputSize(remaining)
        return failure.guarded { copyTo(sink, entry) }
    }

    private fun copyTo(sink: ByteSink, entry: ArchiveEntry): Long {
        var written = 0L
        while (remaining > 0) {
            if (!input.ensure(1)) throw ArchiveFormatException("ar: '${entry.name}' is truncated", input.streamPosition, entry.name)
            val n = minOf(remaining, input.available.toLong()).toInt()
            sink.write(input.buffer, input.position, n)
            input.position += n
            remaining -= n
            written += n
        }
        return written
    }

    /**
     * The current member's data as a source, for a decoder or another writer. A failure of the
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
        return when {
            remaining == 0L -> -1
            !input.ensure(1) -> throw ArchiveFormatException("ar: '${entry.name}' is truncated", input.streamPosition, entry.name)
            else -> {
                val n = minOf(remaining, input.available.toLong(), length.toLong()).toInt()
                input.buffer.copyInto(into, offset, input.position, input.position + n)
                input.position += n
                remaining -= n
                n
            }
        }
    }

    private fun skip(count: Long) {
        var left = count
        while (left > 0) {
            if (!input.ensure(1)) throw ArchiveFormatException("ar: archive is truncated", input.streamPosition)
            val n = minOf(left, input.available.toLong()).toInt()
            input.position += n
            left -= n
        }
    }
}
