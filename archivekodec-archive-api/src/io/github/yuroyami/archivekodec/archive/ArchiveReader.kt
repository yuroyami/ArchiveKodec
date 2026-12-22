@file:JvmName("ArchiveReaders")

package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.security.ExtractionBudget
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmName
import kotlin.native.HiddenFromObjC

/**
 * Read side of a container. [entries] lists members from the header alone and touches
 * no payload, which is "browse without extract". [read] materialises one entry's
 * uncompressed bytes under the bomb [ArchiveLimits].
 *
 * Built-in readers take ownership of their supplied [RandomAccessSource]. Close
 * the reader to release it, including after a listing or read failure. Readers
 * are not thread-safe, even with a thread-safe source: keep each reader on one
 * thread or externally serialize all operations, including [close].
 *
 * Custom readers return an open [ArchiveFormat] identifier. Register their probe
 * and factory in [FormatRegistry] with a [FormatSpec] using the same identifier;
 * factories receive [ArchiveOpenOptions] and must honor its policy and ownership
 * contract. Supply the registry to [io.github.yuroyami.archivekodec.ArchiveKodec.open].
 *
 * Calling a reader is stable. Implementing one requires opting in to
 * [ArchiveKodecImplementationApi], because members may be added to this interface.
 *
 * Threads: not thread-safe; use a reader from one thread at a time, `close` included. A built-in reader owns its source and closes it (docs/threads.md).
 */
@SubclassOptInRequired(ArchiveKodecImplementationApi::class)
public interface ArchiveReader {
    /** The container format this reader handles. */
    public val format: ArchiveFormat

    /** Policy for listing and the default for each read. Custom readers default to [ArchiveLimits.DEFAULT]. */
    public val limits: ArchiveLimits get() = ArchiveLimits.DEFAULT

    /**
     * List members from the header/directory only, enforcing [ArchiveLimits.maxEntries]
     * in built-in readers. The returned read-only list may be shared with the reader's
     * metadata cache. Do not cast it to a mutable collection or modify it through
     * Java collection methods; use `toMutableList()` for an independently editable list.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveClosedException if the reader is closed.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveFormatException for malformed metadata or invalid filename encoding.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException for an unsupported container dialect or directory feature.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if the entry count exceeds this reader's policy.
     * @throws io.github.yuroyami.archivekodec.security.ArchivePathException for an unsafe or repeated name when the [ArchiveOpenOptions] refuse them.
     * @throws ArchiveException if the source or a custom filename decoder reports another archive failure.
     */
    @Throws(ArchiveException::class)
    public fun entries(): List<ArchiveEntry>

    /**
     * Read one entry's uncompressed bytes, using this reader's policy unless [limits] overrides it.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveClosedException if the reader is closed.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveFormatException for invalid entry metadata, truncated data or a failed integrity check.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException for an unsupported encryption scheme, an unavailable codec or an unsupported format feature.
     * @throws io.github.yuroyami.archivekodec.base.ArchivePasswordException if a member is encrypted and no password, or a wrong one, was supplied.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException if encrypted data fails its authentication code.
     *   Built-in readers report malformed or truncated compressed data as an [io.github.yuroyami.archivekodec.base.ArchiveFormatException]
     *   whose cause is the codec's own exception, such as [io.github.yuroyami.archivekodec.codec.deflate.InflateException].
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if an output or compression-ratio limit is exceeded.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     * @throws ArchiveException if listing or reading the underlying source reports another archive failure.
     */
    @Throws(ArchiveException::class)
    public fun read(entry: ArchiveEntry, limits: ArchiveLimits = this.limits): ByteArray

    /**
     * Read with this reader's [limits]. Also callable without an explicit policy from Java and Swift.
     * @throws ArchiveException for the listing, decoding, integrity and limit failures documented by [read].
     */
    @Throws(ArchiveException::class)
    public fun read(entry: ArchiveEntry): ByteArray = read(entry, limits)

    /**
     * Read one entry's uncompressed bytes into [sink] in chunks rather than one array, and
     * return the number written. [limits] are checked before every write.
     *
     * The built-in readers stream: the input is read as the decoder needs it and the output
     * written as it is produced, so neither side has to fit in memory (raise
     * [ArchiveLimits.maxUncompressedBytes] above its 16 GiB default for a larger output). TAR,
     * ar, cpio and ISO 9660 copy stored data in pieces of at most a MiB. ZIP streams every
     * built-in method whose sizes are in the central directory, decrypting ZipCrypto and
     * WinZip AES on the way; a WinZip AES member's authentication code is checked over the
     * whole ciphertext before anything is decrypted. SquashFS writes a file a block at a time
     * and WIM a resource a chunk at a time. CAB streams a file of a folder larger than 8 MiB
     * (stored, MSZIP or LZX) by decoding the folder through its window and writing the file's
     * range; smaller folders decode whole and stay cached for the files after. 7z streams a
     * file of a folder whose coders form a chain (BCJ and delta filters, one decoder, AES or
     * not), solid folders included, decoding the folder up to the file; use [readEach] to read
     * many files of a solid folder in one decode. RAR streams stored and compressed members from
     * the unpacker's window. A CRC-32, a cpio byte sum or a WIM SHA-1 computed over the output is
     * checked at the end, after the data was written. Members a reader cannot stream, and other
     * readers, read the whole entry first and then write it, which is also this default.
     *
     * @throws ArchiveException for the listing, decoding, integrity and limit failures documented by [read],
     *   and for failures the sink reports. Output written before a failure stays written.
     */
    @Throws(ArchiveException::class)
    public fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits = this.limits): Long {
        val bytes = read(entry, limits)
        if (bytes.isNotEmpty()) sink.write(bytes, 0, bytes.size)
        return bytes.size.toLong()
    }

    /**
     * Open [entry] to read its uncompressed bytes piece by piece, for a parser that takes a stream.
     * [limits] are checked as the bytes are read. A size or checksum that does not match fails the
     * read that reaches the end, so data is only known to be whole once a read has returned -1.
     *
     * Close the result when done with it, and before this reader; it does not close the reader.
     * Several entries may be open together, on the reader's own thread.
     *
     * Stored data is read from the archive as the caller asks for it, and ZIP members decode as
     * their codec's [io.github.yuroyami.archivekodec.codec.Decoder.source] does. Other entries
     * are read whole when they are opened, which is also this default.
     *
     * @throws ArchiveException for the listing, decoding, integrity and limit failures documented by [read].
     */
    @Throws(ArchiveException::class)
    public fun open(entry: ArchiveEntry, limits: ArchiveLimits = this.limits): ByteSource = ByteSource.of(read(entry, limits))

    /**
     * Read [entries] in archive order, each into the sink [sinks] opens for it, and tell [sinks]
     * when each is done. An entry whose sink is null is skipped. The first failure stops the pass
     * and propagates; entries already done stay done.
     *
     * Use it to read many entries of a solid archive: 7z and CAB decode each folder once for all
     * the entries in it, where reading them one by one with [read] decodes the start of a folder
     * again for each entry. A WIM with solid resources is read in the order its data is stored
     * rather than archive order, so each solid chunk is decoded once. Memory stays bounded by the decoder's window, as for [read] with a
     * sink. Other readers read each entry with [read] with a sink, which is also this default.
     *
     * Entries that share their data, as hard links do, can be open together: a reader then opens the
     * sinks of up to 64 of them and writes the data to all, so it is decoded once.
     *
     * @throws IllegalArgumentException if an entry was not listed by this reader.
     * @throws ArchiveException for the failures documented by [read] with a sink.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits = this.limits, sinks: EntrySinks) {
        for (entry in entries().inArchiveOrder(entries)) {
            val sink = sinks.open(entry) ?: continue
            sinks.done(entry, read(entry, sink, limits))
        }
    }

    /**
     * Read [entries] in archive order with this reader's [limits]; see the overload with limits.
     * @throws IllegalArgumentException if an entry was not listed by this reader.
     * @throws ArchiveException for the failures documented by [read] with a sink.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun readEach(entries: Collection<ArchiveEntry>, sinks: EntrySinks): Unit = readEach(entries, limits, sinks)

    /**
     * The first [maxBytes] bytes of [entry], or all of it when it is shorter, for example to read
     * a file header. When the prefix covers the whole entry, the read checks it as [read] does.
     * Otherwise it checks no CRC-32, since it does not see the whole entry.
     *
     * The ZIP reader stops decoding stored, DEFLATE and Deflate64 entries once it has the bytes.
     * Other entries and readers decode the entry under [limits] as [read] does and keep its start.
     *
     * @throws IllegalArgumentException if [maxBytes] is negative.
     * @throws ArchiveException for the listing, decoding and limit failures documented by [read].
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun readPrefix(entry: ArchiveEntry, maxBytes: Int, limits: ArchiveLimits = this.limits): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative, not $maxBytes" }
        if (maxBytes == 0) return ByteArray(0)
        val prefix = ByteArrayBuilder(minOf(maxBytes, 1 shl 16))
        try {
            read(entry, ByteSink { bytes, offset, length ->
                // Stop only on a byte past the prefix: an entry of exactly maxBytes runs on to the
                // reader's own size and CRC-32 checks.
                val room = maxBytes - prefix.size
                if (length > room) {
                    prefix.append(bytes, offset, room)
                    throw PrefixComplete()
                }
                prefix.append(bytes, offset, length)
            }, limits)
        } catch (_: PrefixComplete) {
            // The sink has the prefix; the rest of the entry is not needed.
        }
        return prefix.toByteArray()
    }

    /**
     * The entry named [name], or null. Names compare exactly as decoded, with no case folding or
     * path normalization. When two entries share the name, the last one wins, as Info-ZIP's
     * `unzip` extracts it, and [entries] still lists both. The ZIP reader looks names up in a map
     * built once; other readers search the listing.
     *
     * @throws ArchiveException for the listing failures documented by [entries].
     */
    @Throws(ArchiveException::class)
    public fun entry(name: String): ArchiveEntry? = entries().lastOrNull { it.name == name }

    /**
     * Read one entry and charge its size to [budget], an archive-wide total shared across
     * reads. The decode runs with its output ceiling lowered to the budget's remaining bytes,
     * so it stops as soon as the budget would be passed. A failed read charges nothing.
     * In Kotlin, `reader.read(entry, budget = budget)` keeps this reader's [limits].
     *
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if the entry
     *   would pass the budget, or for any limit failure documented by [read].
     * @throws ArchiveException for the listing, decoding and integrity failures documented by [read].
     */
    @Throws(ArchiveException::class)
    public fun read(entry: ArchiveEntry, limits: ArchiveLimits = this.limits, budget: ExtractionBudget): ByteArray {
        val remaining = budget.remainingBytes
        if (remaining >= limits.maxUncompressedBytes) return read(entry, limits).also { budget.charge(it.size.toLong()) }
        val bytes = try {
            read(entry, limits.copy { maxUncompressedBytes = remaining })
        } catch (e: DecompressionBombException) {
            throw DecompressionBombException(
                "${e.message} (read under an extraction budget with $remaining B of ${budget.maxBytes} B left)",
                e.offset, e.entryName, e,
            )
        }
        budget.charge(bytes.size.toLong())
        return bytes
    }

    /**
     * Release the underlying source and cached metadata. Built-in readers mark
     * themselves closed before attempting source cleanup; repeated calls are
     * no-ops, including after cleanup throws. Subsequent [entries] and [read]
     * calls throw [io.github.yuroyami.archivekodec.base.ArchiveClosedException].
     *
     * The default is for resource-free custom readers. Custom implementations
     * retaining a source or handle must override this method to release it.
     *
     * @throws ArchiveException if closing the underlying source reports an archive failure.
     */
    @Throws(ArchiveException::class)
    public fun close() {}
}

/** Ends a prefix read once the sink has its bytes. */
internal class PrefixComplete : RuntimeException()

/**
 * A view that closes this reader, suitable for standard Kotlin resource cleanup
 * and Java try-with-resources. It shares ownership with this reader.
 * Java calls `ArchiveReaders.asAutoCloseable(reader)`.
 *
 * Kept out of Objective-C so [ArchiveReader.close] retains its NSError contract;
 * Kotlin/Native's AutoCloseable.close has a different throws filter.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
public fun ArchiveReader.asAutoCloseable(): AutoCloseable = AutoCloseable { close() }

/**
 * Execute [block] and close this reader on normal or exceptional return. A close
 * failure is suppressed on a primary block failure, as in standard Kotlin [use].
 * A nullable receiver is passed to [block] and needs no cleanup when null.
 *
 * @throws ArchiveException if cleanup fails after a successful block.
 * @throws Throwable if [block] throws; cleanup failures are then suppressed on that failure.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@Throws(ArchiveException::class)
public inline fun <T : ArchiveReader?, R> T.use(block: (T) -> R): R =
    AutoCloseable { this?.close() }.use { block(this) }

/**
 * Where [ArchiveReader.readEach] writes each entry: [open] gives the sink for an entry, or null
 * to skip it, and [done] hears when the entry was written whole, with the byte count.
 */
public fun interface EntrySinks {
    /** The sink for [entry], or null to skip it. */
    public fun open(entry: ArchiveEntry): ByteSink?

    /** Called once [entry] was written whole to the sink [open] gave, with the [written] byte count. */
    public fun done(entry: ArchiveEntry, written: Long) {}
}

/** The most sinks [ArchiveReader.readEach] holds open at once for entries that share data. */
@ArchiveKodecSpi public const val MAX_SHARED_SINKS: Int = 64

/** One sink that writes to each of [sinks]. */
@ArchiveKodecSpi public fun sharedSink(sinks: List<ByteSink>): ByteSink =
    sinks.singleOrNull() ?: ByteSink { bytes, offset, length -> for (sink in sinks) sink.write(bytes, offset, length) }

/**
 * [ArchiveReader.readEach] over [ordered], this reader's own entries: neighbours for which [shared]
 * is true hold the same data, so they are open together and one [ArchiveReader.read] writes to all.
 */
@ArchiveKodecSpi public fun ArchiveReader.readSharing(
    ordered: List<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks, shared: (ArchiveEntry, ArchiveEntry) -> Boolean,
) {
    var next = 0
    while (next < ordered.size) {
        val first = ordered[next]
        var end = next + 1
        while (end < ordered.size && end - next < MAX_SHARED_SINKS && shared(first, ordered[end])) end++
        val open = ordered.subList(next, end).mapNotNull { entry -> sinks.open(entry)?.let { entry to it } }
        next = end
        if (open.isEmpty()) continue
        val written = read(open[0].first, sharedSink(open.map { it.second }), limits)
        for ((entry, _) in open) sinks.done(entry, written)
    }
}

/**
 * [selection] in the order of this listing, each matched to its listed slot: by identity first,
 * so two members with equal metadata stay apart.
 * @throws IllegalArgumentException if an entry is not in the listing.
 */
/**
 * The slots of a listing by entry, built in one pass, so matching n entries costs n lookups,
 * not n scans. Equal entries share a bucket, where identity picks first.
 */
internal class EntrySlots(private val listing: List<ArchiveEntry>) {
    private val slots = HashMap<ArchiveEntry, MutableList<Int>>()

    init {
        for ((index, entry) in listing.withIndex()) slots.getOrPut(entry) { ArrayList(1) }.add(index)
    }

    /**
     * The slot of [entry]: the listed object itself, else the first equal entry not yet
     * [chosen], else the first equal entry when [anyEqual], else -1.
     */
    fun find(entry: ArchiveEntry, chosen: BooleanArray, anyEqual: Boolean = false): Int {
        val candidates = slots[entry] ?: return -1
        for (slot in candidates) if (listing[slot] === entry) return slot
        for (slot in candidates) if (!chosen[slot]) return slot
        return if (anyEqual) candidates.first() else -1
    }
}

@ArchiveKodecSpi
public fun List<ArchiveEntry>.inArchiveOrder(selection: Collection<ArchiveEntry>): List<ArchiveEntry> {
    val listing = this
    val chosen = BooleanArray(listing.size)
    var missing = 0
    val slots = EntrySlots(listing)
    for (entry in selection) {
        val slot = slots.find(entry, chosen)
        if (slot < 0) missing++ else chosen[slot] = true
    }
    require(missing == 0) { "$missing of the entries were not listed by this reader" }
    return listing.filterIndexed { index, _ -> chosen[index] }
}
