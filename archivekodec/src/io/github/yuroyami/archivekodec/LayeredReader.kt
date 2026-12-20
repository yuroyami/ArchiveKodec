package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamSink
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamVisitor
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.tar.TarStreamSink
import io.github.yuroyami.archivekodec.archive.tar.TarStreamVisitor
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.security.DecompressionBombException

/**
 * Ends a decode pass early. It is an [ArchiveException], so a decoder or sink that declares only
 * those passes it on, and one that wraps it keeps it as the cause; [stoppedBy] finds it either way.
 */
internal class StopPass : ArchiveException("decode pass stopped", null, null, null)

/** True if [error] is [stop], or wraps it. */
internal fun stoppedBy(error: Throwable, stop: StopPass): Boolean {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth++ < 16) {
        if (current === stop) return true
        current = current.cause
    }
    return false
}

/**
 * A TAR or cpio archive inside a compression layer too large to hold decoded, read forward by
 * decoding the layer again for each pass: [entries] lists in one pass, [read] decodes up to the
 * entry and stops after it, and [readEach] reads every wanted entry in one pass. Memory stays near
 * the decoder's window and one header. Reads resolve links as [io.github.yuroyami.archivekodec.archive.tar.TarReader]
 * and [io.github.yuroyami.archivekodec.archive.cpio.CpioReader] do.
 */
internal class LayeredReader(
    private val stream: () -> ByteSource,
    private val owned: RandomAccessSource?,
    private val decoder: Decoder,
    override val format: ArchiveFormat,
    private val nameDecoder: ArchiveNameDecoder,
    override val limits: ArchiveLimits,
) : ArchiveReader {
    /**
     * The listing, and for each entry where its data comes from: null for its own, an index for
     * another entry's (a hard link), a [ByteArray] for a TAR symbolic link's stored target, or a
     * [String] for a TAR hard link to no earlier member.
     */
    private class Listing(val entries: List<ArchiveEntry>, val sources: Array<Any?>, val refusals: Array<ArchiveException?>)

    private var listing: Listing? = null
    private var closed = false

    /**
     * List now, while [ArchiveKodec.open] can still fall back to a whole decode when the forward
     * parser refuses the archive, and so a damaged layer fails the open as a whole decode does.
     */
    fun listNow() {
        listing()
    }

    override fun entries(): List<ArchiveEntry> = listing().entries

    private fun listing(): Listing {
        if (closed) throw ArchiveClosedException("${format.id}: reader is closed")
        listing?.let { return it }
        val entries = ArrayList<ArchiveEntry>()
        val sources = ArrayList<Any?>()
        val groups = HashMap<String, Int>() // cpio link group -> index of its payload so far
        val members = HashMap<String, MutableList<Int>>() // cpio link group -> its members
        val mismatches = HashMap<Int, ArchiveFormatException>() // cpio crc sums that failed
        val lastByName = HashMap<String, Int>() // TAR: the last non-directory member of each name
        var retained = 0L // TAR: names and targets kept, charged to maxDecoderMemory as TarReader does
        pass(Int.MAX_VALUE, mismatch = { index, error -> mismatches.getOrPut(index) { error } }) { index, entry, link ->
            when (format) {
                ArchiveFormat.TAR -> {
                    retained += 6L * entry.name.length + 6L * (entry.linkTarget?.length ?: 0)
                    if (retained > limits.maxDecoderMemory) {
                        throw DecompressionBombException("TAR: the listing's names exceed the decoder memory limit ${limits.maxDecoderMemory} B")
                    }
                    when {
                        entry.isSymbolicLink -> { entries += entry; sources += link }
                        entry.isHardLink -> {
                            // As TarReader lists it: the last earlier non-directory member of that name, with its size.
                            val target = entry.linkTarget.orEmpty()
                            val at = lastByName[target] ?: -1
                            entries += if (at < 0) entry else entry.copy { size = entries[at].size }
                            sources += if (at < 0) target else sources[at] ?: at
                        }
                        else -> { entries += entry; sources += null }
                    }
                    if (!entry.isDirectory) lastByName[entry.name] = entries.size - 1
                }
                else -> {
                    entries += entry
                    sources += null
                    val key = link?.decodeToString()
                    if (key != null) {
                        val group = members.getOrPut(key) { ArrayList() }
                        if (group.isNotEmpty() && (entries[group[0]].unixMode ?: 0) and 0xF000 != (entry.unixMode ?: 0) and 0xF000) {
                            throw ArchiveFormatException("cpio: conflicting hard-link file types", entry.dataOffset, entry.name)
                        }
                        group += index
                        if (entry.size > 0 || groups[key] == null) groups[key] = index
                    }
                }
            }
            null
        }
        // A cpio link lists and reads its group's last nonempty payload, as CpioReader does, and
        // fails to read when any record of the group failed its sum.
        val refusals = arrayOfNulls<ArchiveException>(entries.size)
        for ((index, error) in mismatches) refusals[index] = error
        for ((key, group) in members) {
            val payload = groups.getValue(key)
            val size = entries[payload].size
            val failure = group.firstNotNullOfOrNull { mismatches[it] }
            for (index in group) {
                if (index != payload) sources[index] = payload
                entries[index] = entries[index].copy { this.size = size; compressedSize = size }
                if (failure != null) refusals[index] = failure
            }
        }
        return Listing(entries.issuedBy(this, limits), sources.toTypedArray(), refusals).also { listing = it }
    }

    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        val out = ByteArrayBuilder(minOf(entry.size, 1L shl 16).toInt().coerceAtLeast(16))
        read(entry, ByteSink { bytes, offset, length ->
            if (out.size.toLong() + length > Int.MAX_VALUE - 8) throw ArchiveSizeException("${format.id}: '${entry.name}' does not fit in a ByteArray", null, entry.name)
            out.append(bytes, offset, length)
        }, limits)
        return out.takeByteArray()
    }

    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, format.id.uppercase())
        val index = listed.slotIn(this)
        return withEntryContext(listed.name, listed.dataOffset) {
            listing.refusals[index]?.let { throw it }
            when (val source = listing.sources[index]) {
                is ByteArray -> {
                    limits.checkOutputSize(source.size.toLong())
                    if (source.isNotEmpty()) sink.write(source.copyOf(), 0, source.size)
                    source.size.toLong()
                }
                is String -> throw ArchiveFormatException("TAR: hard link names '$source', which is not an earlier member", listed.dataOffset, listed.name)
                else -> {
                    val from = source as Int? ?: index
                    val counted = Counted(sink, limits, listed)
                    pass(from) { at, _, _ -> if (at == from) counted else null }
                    counted.written
                }
            }
        }
    }

    override fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks) {
        val listing = listing()
        val wanted = listing.entries.inArchiveOrder(entries)
        var next = 0
        while (next < wanted.size) {
            // A run of entries that read their own data goes through one pass; an entry that reads
            // another's data, which may lie behind or ahead, is read alone.
            val first = wanted[next]
            if (listing.sources[first.slotIn(this)] != null || listing.refusals[first.slotIn(this)] != null) {
                val sink = sinks.open(first)
                if (sink != null) sinks.done(first, read(first, sink, limits))
                next++
                continue
            }
            var end = next
            while (end < wanted.size && wanted[end].slotIn(this).let { listing.sources[it] == null && listing.refusals[it] == null }) end++
            val run = wanted.subList(next, end)
            val slots = HashMap<Int, ArchiveEntry>()
            for (entry in run) slots[entry.slotIn(this)] = entry
            var open: Pair<ArchiveEntry, Counted>? = null
            fun done() {
                open?.let { (entry, counted) -> sinks.done(entry, counted.written) }
                open = null
            }
            val last = run.last().slotIn(this)
            pass(last, onEnd = { done() }) { at, _, _ ->
                done()
                val entry = slots[at] ?: return@pass null
                val sink = sinks.open(entry) ?: return@pass null
                Counted(sink, limits, entry).also { open = entry to it }
            }
            done()
            next = end
        }
    }

    /** A sink that enforces a read's output limit and counts what passed. */
    private inner class Counted(private val sink: ByteSink, private val limits: ArchiveLimits, private val entry: ArchiveEntry) : ByteSink {
        var written = 0L
            private set

        init { limits.checkOutputSize(entry.size) }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            limits.checkOutputSize(written + length)
            sink.write(bytes, offset, length)
            written += length
        }
    }

    /**
     * Decode from the start, calling [onEntry] with each entry's index, the entry and its link
     * (a TAR link's stored target, or a cpio hard-link group key), and passing the entry's data to
     * the sink it returns. [onEnd] hears when the data of the last entry opened has ended. The
     * pass stops at the entry after [last].
     */
    private fun pass(
        last: Int, onEnd: () -> Unit = {}, mismatch: ((Int, ArchiveFormatException) -> Unit)? = null,
        onEntry: (Int, ArchiveEntry, ByteArray?) -> ByteSink?,
    ) {
        if (closed) throw ArchiveClosedException("${format.id}: reader is closed")
        val stop = StopPass()
        var index = -1
        var sink: ByteSink? = null
        fun begin(entry: ArchiveEntry, link: ByteArray?) {
            if (++index > last) throw stop
            sink = onEntry(index, entry, link)
        }
        val parser: ByteSink
        val finish: () -> Unit
        if (format == ArchiveFormat.TAR) {
            lateinit var tar: TarStreamSink
            tar = TarStreamSink(object : TarStreamVisitor {
                override fun onEntry(entry: ArchiveEntry) = begin(entry, tar.currentLinkBytes)
                override fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int) { sink?.write(bytes, offset, length) }
            }, limits, nameDecoder)
            parser = tar
            finish = tar::finish
        } else {
            lateinit var cpio: CpioStreamSink
            cpio = CpioStreamSink(object : CpioStreamVisitor {
                override fun onEntry(entry: ArchiveEntry) = begin(entry, cpio.currentLinkKey?.encodeToByteArray())
                override fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int) { sink?.write(bytes, offset, length) }
            }, limits, nameDecoder)
            // The listing pass records each mismatch; later passes pass over them, and reads refuse those entries first.
            cpio.onChecksumMismatch = { _, error -> mismatch?.invoke(index, error) }
            parser = cpio
            finish = cpio::finish
        }
        try {
            decoder.decompress(stream(), parser, limits)
            finish()
        } catch (error: ArchiveException) {
            if (stoppedBy(error, stop)) return
            throw error
        }
        onEnd()
    }

    override fun close() {
        if (closed) return
        closed = true
        listing = null
        owned?.close()
    }

    override fun toString(): String = "LayeredReader(format=${format.id}, decoder=${decoder.id}, source=${owned ?: "bytes"})"
}
