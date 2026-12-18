package io.github.yuroyami.archivekodec.parallel

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.StagedArchiveWrite
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.security.ExtractionBudget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** An entry of an archive and its data, as [ParallelArchives.read] gives them. */
public class ReadEntry(
    /** The entry, as the first reader listed it. */
    public val entry: ArchiveEntry,
    /** Its data. */
    public val data: ByteArray,
)

/**
 * Archives read on several readers at once, one per worker over the same bytes.
 *
 * Entries that share a decode stay together: the files of one 7z folder (solid block) are
 * read in order by one worker, so each folder is decoded once, and different folders by
 * different workers. ZIP entries, and those of any other format, are each read alone.
 *
 * Archives are written from a [StagedArchiveWrite], such as `ZipWriter.staged` or
 * `SevenZipWriter.staged` give: the pieces (ZIP entries, 7z folders) are encoded at once and
 * then assembled, the same bytes as the writer's one-thread output.
 */
public object ParallelArchives {
    /**
     * The archive [staged] describes: its pieces encoded at once, at most [parallelism] at a time,
     * then assembled. The bytes are those of [StagedArchiveWrite.writeInOrder], and so of the
     * writer that made [staged], except where the writer draws random bytes per piece (7z AES
     * IVs): those are drawn in whatever order the pieces run. A piece that fails cancels the others and its error is thrown;
     * when several fail, which one is thrown depends on timing. [staged] is used up either way.
     *
     * @throws IllegalArgumentException if [parallelism] is not positive, or as a piece throws it.
     * @throws ArchiveException as the writer throws it for a piece or the assembly.
     */
    public suspend fun write(
        staged: StagedArchiveWrite,
        parallelism: Int = ParallelCodecs.DEFAULT_PARALLELISM,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): ByteArray {
        require(parallelism > 0) { "parallelism must be positive, not $parallelism" }
        val permits = Semaphore(parallelism)
        coroutineScope {
            (0 until staged.pieceCount).map { index ->
                async(dispatcher) { permits.withPermit { staged.encodePiece(index) } }
            }.awaitAll()
        }
        return withContext(dispatcher) { staged.assemble() }
    }

    /**
     * The data of the [selected] entries of the archive [data] in [format], in listing order.
     *
     * Each worker opens its own reader on [data] with [options]; the password provider in
     * [options] may therefore be asked once per worker, and from several threads. Each entry
     * is read under the reader's limits, and [budget], when given, caps the total: the readers
     * charge a running total as each entry finishes, and [budget] is charged the sum at the end.
     * If any entry fails, the selected entries are read again on one reader in order, so the
     * result, or the error, is the one a loop of [ArchiveReader.read] gives.
     *
     * @throws IllegalArgumentException if [parallelism] is not positive.
     * @throws ArchiveException as [ArchiveReader.entries] and [ArchiveReader.read] throw them.
     */
    public suspend fun read(
        format: FormatSpec,
        data: ByteArray,
        options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT,
        budget: ExtractionBudget? = null,
        parallelism: Int = ParallelCodecs.DEFAULT_PARALLELISM,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        selected: (ArchiveEntry) -> Boolean = { it.type == EntryType.FILE },
    ): List<ReadEntry> {
        require(parallelism > 0) { "parallelism must be positive, not $parallelism" }
        return withContext(dispatcher) {
            val first = format.open(ByteArrayRandomAccessSource(data), options)
            try {
                val listed = first.entries()
                val chosen = listed.indices.filter { selected(listed[it]) }
                val groups = groups(first, listed, chosen)
                val parallel = if (groups.size < 2 || parallelism == 1) null else try {
                    readGroups(format, data, options, budget?.remainingBytes, groups, listed.size, parallelism, dispatcher)
                } catch (_: ArchiveException) {
                    null
                }
                if (parallel != null) {
                    budget?.charge(parallel.sumOf { it.size.toLong() })
                    chosen.mapIndexed { i, index -> ReadEntry(listed[index], parallel[i]) }
                } else {
                    // The one-thread reading, whose result or error is the reference.
                    chosen.map { index ->
                        val entry = listed[index]
                        ReadEntry(entry, if (budget == null) first.read(entry) else first.read(entry, budget = budget))
                    }
                }
            } finally {
                first.close()
            }
        }
    }

    /** The chosen entry indices in groups that share a decode, each group in listing order. */
    private fun groups(reader: ArchiveReader, listed: List<ArchiveEntry>, chosen: List<Int>): List<List<Int>> {
        val shared = reader as? DecodeGroups ?: return chosen.map { listOf(it) }
        val out = ArrayList<MutableList<Int>>()
        val byGroup = HashMap<Int, MutableList<Int>>()
        for (index in chosen) {
            val group = shared.decodeGroup(listed[index])
            if (group < 0) {
                out += mutableListOf(index)
            } else {
                byGroup.getOrPut(group) { mutableListOf<Int>().also { out += it } } += index
            }
        }
        return out
    }

    /** The data of every grouped entry, in listing order. */
    private suspend fun readGroups(
        format: FormatSpec,
        data: ByteArray,
        options: ArchiveOpenOptions,
        budget: Long?,
        groups: List<List<Int>>,
        listedCount: Int,
        parallelism: Int,
        dispatcher: CoroutineDispatcher,
    ): List<ByteArray> {
        val results = arrayOfNulls<ByteArray>(listedCount)
        val lock = Mutex()
        var nextGroup = 0
        var total = 0L
        val workers = minOf(parallelism, groups.size)
        coroutineScope {
            (0 until workers).map {
                async(dispatcher) {
                    val reader = format.open(ByteArrayRandomAccessSource(data), options)
                    try {
                        val entries = reader.entries()
                        if (entries.size != listedCount) throw ArchiveFormatException("a second reader listed ${entries.size} entries, not $listedCount")
                        while (true) {
                            val group = lock.withLock { if (nextGroup < groups.size) groups[nextGroup++] else null } ?: break
                            for (index in group) {
                                val left = if (budget == null) null else lock.withLock { budget - total }
                                val bytes = if (left == null) {
                                    reader.read(entries[index])
                                } else {
                                    reader.read(entries[index], budget = ExtractionBudget(maxOf(0, left)))
                                }
                                if (budget != null) {
                                    lock.withLock {
                                        // Another worker may have charged meanwhile, so the sum is checked here.
                                        if (bytes.size > budget - total) {
                                            throw DecompressionBombException("archive output passes the budget of $budget B")
                                        }
                                        total += bytes.size
                                    }
                                }
                                results[index] = bytes
                            }
                        }
                    } finally {
                        reader.close()
                    }
                }
            }.awaitAll()
        }
        return groups.flatten().sorted().map { results[it]!! }
    }
}
