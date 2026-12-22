@file:JvmName("ArchiveExtraction")
@file:OptIn(io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi::class)

package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.RawSink
import kotlin.jvm.JvmName

/** Receives extraction progress: bytes written so far against the total expected. */
public fun interface ProgressSink {
    /**
     * Called after each chunk is written. [bytesDone] only rises; [bytesTotal] is the sum of
     * the requested entries' listed sizes, or -1 when any of them is unknown (a ZIP entry
     * sized only by its data descriptor lists a size of -1).
     */
    public fun progress(bytesDone: Long, bytesTotal: Long)
}

/**
 * Passwords asked for while extracting, by a suspending [prompt] such as a dialog. Pass the
 * same object to the reader, as [io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions.password],
 * and to [extract]: before each encrypted entry, [extract] suspends on [prompt], on the
 * dispatcher that called it, with the
 * entry's name, and the reader then takes that answer. A null answer leaves the entry
 * without a password, so its read fails with
 * [io.github.yuroyami.archivekodec.base.ArchivePasswordException]. The prompt is asked once per
 * encrypted entry, or once for the entries of a solid block, which are decoded together; remember an answer inside it to reuse one password for a whole archive.
 * The encrypted header of a 7z archive is asked for while listing, before [extract] runs, so
 * it is not prompted for: supply that password with [ArchivePasswordProvider.of].
 */
public class PromptedPasswords(private val prompt: suspend (entryName: String) -> CharArray?) : ArchivePasswordProvider {
    private var names: Set<String> = emptySet()
    private var answer: CharArray? = null
    private var promptContext: CoroutineContext = EmptyCoroutineContext

    /** Run the prompt on the dispatcher of [context], the extraction's caller, and not on the one that does its work. */
    internal fun promptIn(context: CoroutineContext) {
        promptContext = context[ContinuationInterceptor] ?: EmptyCoroutineContext
    }

    /** Prompt for [entryName]; the answer serves every entry of [group], which share a decode. */
    internal suspend fun ask(entryName: String, group: Set<String> = setOf(entryName)) {
        forget()
        val password = withContext(promptContext) { prompt(entryName) } ?: return
        names = group
        answer = password.copyOf()
        password.fill('\u0000')
    }

    internal fun forget() {
        answer?.fill('\u0000')
        answer = null
        names = emptySet()
    }

    /** The answer [extract] collected for [entryName], or null. Readers call this. */
    override fun password(entryName: String?): CharArray? = if (entryName != null && entryName in names) answer?.copyOf() else null
}

/**
 * Extract [entries] to the sinks [into] returns, one per entry, and close each sink after
 * its entry. A null sink skips the entry, without decoding it where the format allows. Entries must come from this reader's [ArchiveReader.entries], and each one
 * selects its own listing slot: of two members with identical metadata, passing one extracts
 * only that one. An unchanged copy of a listed entry selects the first slot with equal
 * metadata that no other given entry has taken. Entries are extracted in listing order,
 * whatever order they are given in, so a solid block (a 7z folder, a cabinet folder, a solid
 * RAR5 stream) is decoded once for all the entries it holds. Directories are skipped: [into] is called for files and other members with data.
 * [limits] apply to each entry, and [maxTotalBytes] to all of them together: the extraction
 * fails with a [DecompressionBombException] before a write would pass it, or before it starts
 * when the listed sizes already do. A file that is safe alone can still fill a disk in
 * company, so set a total budget for untrusted archives.
 *
 * When an entry fails, for a decoding, integrity, limit or sink error or a cancellation,
 * its sink keeps what was written before the failure and is closed. [onFailure] is then
 * called with the entry and the error, before the error propagates, so the caller can delete
 * the partial file; the extraction stops there. Writing to a temporary name and renaming it
 * after [extract] returns is the other safe pattern. When [into] itself fails, there is no
 * sink to close: [onFailure] hears the failure, an [IOException] as an [ArchiveIOException],
 * and no later entry is extracted.
 *
 * Devices, FIFOs and sockets ([ArchiveEntry.type]) are skipped: [into] is never called for
 * them, and no special file is created.
 *
 * Symbolic links are never written through [into]. By default they are skipped, the safe
 * choice for untrusted archives: a link to `../..` followed by a file "inside" it is the
 * classic way out of an extraction folder. With [onLink], each symbolic link is passed to it
 * with its target (read from the member's data where the format keeps it there), after the
 * files before it; check the target with
 * [io.github.yuroyami.archivekodec.security.PathGuard.resolveLink] before creating anything.
 * Hard links are extracted as ordinary files holding the data of the member they name, so
 * they cannot reach outside the archive either.
 *
 * Cancelling the calling coroutine stops the extraction between entries and, for entries
 * that stream (see [ArchiveReader.read] with a sink), before each write of about 1 MiB, so a
 * large entry stays cancellable. [progress] hears about every write. With [passwords],
 * each encrypted entry, or solid block of them, first suspends on its prompt; open the reader with the same object.
 *
 * The reading, decoding and writing, with every callback but the password prompt, run on
 * [dispatcher]: by default the one for blocking IO, where the platform has one, so the calling
 * thread stays free. The reader must not be used elsewhere meanwhile.
 *
 * @throws IllegalArgumentException if an entry was not listed by this reader, or [maxTotalBytes] is negative.
 * @throws DecompressionBombException if the entries together pass [maxTotalBytes].
 * @throws ArchiveIOException if [into] or a sink reports an IO failure, such as a sink that
 *   cannot be opened.
 * @throws ArchiveException for the reading, decoding, integrity and limit failures of [ArchiveReader.read].
 * @throws kotlinx.coroutines.CancellationException when the calling coroutine is cancelled.
 */
@Throws(ArchiveException::class, CancellationException::class)
public suspend fun ArchiveReader.extract(
    entries: Collection<ArchiveEntry>,
    limits: ArchiveLimits = this.limits,
    progress: ProgressSink? = null,
    passwords: PromptedPasswords? = null,
    onLink: ((entry: ArchiveEntry, target: String) -> Unit)? = null,
    maxTotalBytes: Long = Long.MAX_VALUE,
    onFailure: ((entry: ArchiveEntry, error: Throwable) -> Unit)? = null,
    dispatcher: CoroutineDispatcher = fileDispatcher,
    into: (ArchiveEntry) -> RawSink?,
) {
    require(maxTotalBytes >= 0) { "maxTotalBytes must not be negative, not $maxTotalBytes" }
    passwords?.promptIn(currentCoroutineContext())
    withContext(dispatcher) {
        extractEach(entries, limits, progress, passwords, maxTotalBytes, onFailure, null, onLink, into)
    }
}

/** [extract] on the calling thread. [onDone] hears of each entry whose sink was closed without a failure. */
internal suspend fun ArchiveReader.extractEach(
    entries: Collection<ArchiveEntry>,
    limits: ArchiveLimits,
    progress: ProgressSink?,
    passwords: PromptedPasswords?,
    maxTotalBytes: Long,
    onFailure: ((entry: ArchiveEntry, error: Throwable) -> Unit)?,
    onDone: ((entry: ArchiveEntry) -> Unit)?,
    onLink: ((entry: ArchiveEntry, target: String) -> Unit)? = null,
    into: (ArchiveEntry) -> RawSink?,
) {
    require(maxTotalBytes >= 0) { "maxTotalBytes must not be negative, not $maxTotalBytes" }
    // The listed object itself selects its slot; equality alone cannot tell apart two members
    // with identical metadata, such as two TAR members of one name and size.
    val listing = entries().inArchiveOrder(entries)
    // Devices, FIFOs and sockets are never created: writing one as a file would be wrong, and
    // creating a device node from an archive is a privilege the caller should not hand out.
    val selected = listing.filter { entry -> !entry.isDirectory && entry.type.isExtractable() && (onLink != null || !entry.isSymbolicLink) }
    val ordered = selected.filter { !it.isSymbolicLink }
    val total = if (ordered.any { it.size < 0 }) -1L else ordered.sumOf { it.size }
    if (total > maxTotalBytes) throw DecompressionBombException("extract: the entries list $total bytes, more than the total budget of $maxTotalBytes")
    val context = currentCoroutineContext()
    val run = EntryRun(this, limits, progress, maxTotalBytes, total, onFailure, onDone, into, context)
    val groups = this as? DecodeGroups
    // A solid member's decode can ask for the password of a member before it, selected or not.
    val groupNames: Map<Int, Set<String>> =
        if (groups == null || passwords == null) emptyMap()
        else entries().filter { it.isEncrypted }.groupBy({ groups.decodeGroup(it) }, { it.name }).mapValues { it.value.toSet() }
    var i = 0
    while (i < selected.size) {
        val entry = selected[i]
        context.ensureActive()
        if (entry.isSymbolicLink) {
            onLink!!(entry, linkTarget(entry, limits, passwords))
            i++
            continue
        }
        if (entry.isEncrypted && passwords != null) {
            // The prompt suspends, so it is asked before the read, once for a group that shares a decode.
            val group = groups?.decodeGroup(entry) ?: -1
            var j = i + 1
            if (group >= 0) {
                while (j < selected.size && !selected[j].isSymbolicLink && selected[j].isEncrypted && groups!!.decodeGroup(selected[j]) == group) j++
            }
            passwords.ask(entry.name, if (group < 0) setOf(entry.name) else groupNames.getValue(group))
            try {
                run.read(selected.subList(i, j))
            } finally {
                passwords.forget()
            }
            i = j
            continue
        }
        // A run of entries without prompts goes through readEach, which decodes a solid folder once.
        var j = i + 1
        while (j < selected.size && !selected[j].isSymbolicLink && !(selected[j].isEncrypted && passwords != null)) j++
        run.read(selected.subList(i, j))
        i = j
    }
}

/** The target of the symbolic link [entry], read from its data when it is not listed, after a prompt when that is encrypted. */
internal suspend fun ArchiveReader.linkTarget(entry: ArchiveEntry, limits: ArchiveLimits, passwords: PromptedPasswords?): String {
    entry.linkTarget?.let { return it }
    if (!entry.isEncrypted || passwords == null) return read(entry, limits).decodeToString()
    passwords.ask(entry.name)
    try {
        return read(entry, limits).decodeToString()
    } finally {
        passwords.forget()
    }
}

/**
 * The entries [extract] writes through one [ArchiveReader.readEach]: it opens each sink when the
 * reader reaches the entry, counts the bytes against the total budget, and closes the sink when
 * the entry is done or fails. Entries that share their data are open together.
 */
private class EntryRun(
    private val reader: ArchiveReader,
    private val limits: ArchiveLimits,
    private val progress: ProgressSink?,
    private val maxTotalBytes: Long,
    private val total: Long,
    private val onFailure: ((entry: ArchiveEntry, error: Throwable) -> Unit)?,
    private val onDone: ((entry: ArchiveEntry) -> Unit)?,
    private val into: (ArchiveEntry) -> RawSink?,
    private val context: CoroutineContext,
) {
    private class Open(val entry: ArchiveEntry, val sink: RawSink)

    private var done = 0L
    private val buffer = Buffer()
    private val open = ArrayList<Open>()
    /** How many entries of the run finished or were skipped, to name the next one after a failure. */
    private var passed = 0
    private var reported = false

    fun read(entries: List<ArchiveEntry>) {
        passed = 0
        reported = false
        try {
            reader.readEach(entries, limits, object : EntrySinks {
                override fun open(entry: ArchiveEntry): ByteSink? {
                    context.ensureActive()
                    val sink = try {
                        into(entry)
                    } catch (error: Throwable) {
                        // Opening the sink failed, for example for a missing directory: nothing was written.
                        val failure = if (error is IOException) ArchiveIOException("opening the sink for '${entry.name}' failed: ${error.message}", error) else error
                        reported = true
                        onFailure?.invoke(entry, failure)
                        throw failure
                    }
                    if (sink == null) {
                        passed++
                        return null
                    }
                    open += Open(entry, sink)
                    return ByteSink { bytes, offset, length -> write(entry, sink, bytes, offset, length) }
                }

                override fun done(entry: ArchiveEntry, written: Long) = finish(entry)
            })
        } catch (error: Throwable) {
            val failed = open.toList()
            open.clear()
            for (one in failed) {
                try {
                    one.sink.close()
                } catch (_: IOException) {
                    // The first failure is the one that propagates.
                }
                onFailure?.invoke(one.entry, error)
            }
            if (failed.isEmpty() && !reported) entries.getOrNull(passed)?.let { onFailure?.invoke(it, error) }
            throw error
        }
    }

    private fun write(entry: ArchiveEntry, sink: RawSink, bytes: ByteArray, offset: Int, length: Int) {
        context.ensureActive()
        if (length > maxTotalBytes - done) {
            throw DecompressionBombException("extract: '${entry.name}' takes the output past the total budget of $maxTotalBytes bytes", null, entry.name, null)
        }
        buffer.write(bytes, offset, offset + length)
        try {
            sink.write(buffer, buffer.size)
        } catch (error: IOException) {
            throw ArchiveIOException("writing '${entry.name}' failed: ${error.message}", error)
        }
        done += length
        progress?.progress(done, total)
    }

    /** Flush and close the sink of [entry]; a failure to flush fails the entry, one to close is reported after. */
    private fun finish(entry: ArchiveEntry) {
        val at = open.indexOfFirst { it.entry === entry }
        if (at < 0) return
        val sink = open[at].sink
        try {
            sink.flush()
        } catch (error: IOException) {
            throw ArchiveIOException("writing '${entry.name}' failed: ${error.message}", error)
        }
        open.removeAt(at)
        passed++
        try {
            sink.close()
        } catch (error: IOException) {
            val closing = ArchiveIOException("closing the sink for '${entry.name}' failed: ${error.message}", error)
            reported = true
            onFailure?.invoke(entry, closing)
            throw closing
        }
        try {
            onDone?.invoke(entry)
        } catch (error: Throwable) {
            reported = true
            throw error
        }
    }
}

private fun EntryType.isExtractable(): Boolean =
    this == EntryType.FILE || this == EntryType.HARD_LINK || this == EntryType.SYMBOLIC_LINK

/** Where file work runs unless the caller says: the dispatcher for blocking IO, or the default one where there is none. */
internal expect val fileDispatcher: CoroutineDispatcher
