package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.EntryCursors
import io.github.yuroyami.archivekodec.archive.EntryCursor
import io.github.yuroyami.archivekodec.archive.readSharing
import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamReader
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.tar.TarStreamReader
import io.github.yuroyami.archivekodec.archive.tar.tarLinkKey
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

/** These limits for decoding a compression layer: its size is not one call's output. */
internal fun ArchiveLimits.forLayer(): ArchiveLimits =
    if (maxUncompressedBytes == Long.MAX_VALUE) this else copy { maxUncompressedBytes = Long.MAX_VALUE }

/**
 * A TAR or cpio archive inside a compression layer too large to hold decoded. Everything goes
 * through a [Cursor], a decoder that stands at one entry: a read of a later entry goes on from
 * there, and only a read of an earlier one starts the layer again. Memory stays near the windows of
 * the two decoders that [EntryCursors] keeps. Reads resolve links as [io.github.yuroyami.archivekodec.archive.tar.TarReader]
 * and [io.github.yuroyami.archivekodec.archive.cpio.CpioReader] do.
 */
internal class LayeredReader(
    private val stream: () -> ByteSource,
    private val owned: RandomAccessSource?,
    private val decoder: Decoder,
    override val format: ArchiveFormat,
    private val options: ArchiveOpenOptions,
) : ArchiveReader, DecodeGroups {
    override val limits: ArchiveLimits = options.limits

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
        if (closed) throw ArchiveClosedException("${format.name}: reader is closed")
        listing?.let { return it }
        val entries = ArrayList<ArchiveEntry>()
        val sources = ArrayList<Any?>()
        val groups = HashMap<String, Int>() // cpio link group -> index of its payload so far
        val members = HashMap<String, MutableList<Int>>() // cpio link group -> its members
        val mismatches = HashMap<Int, ArchiveFormatException>() // cpio crc sums that failed
        val lastByName = HashMap<String, Int>() // TAR: the last non-directory member of each name
        var retained = 0L // TAR: names and targets kept, charged to maxDecoderMemory as TarReader does
        val cursor = Cursor()
        cursor.onMismatch = { index, error -> mismatches.getOrPut(index) { error } }
        while (cursor.next()) {
            val entry = cursor.entry!!
            val index = cursor.index
            when (format) {
                ArchiveFormat.TAR -> {
                    retained += 6L * entry.name.length + 6L * (entry.linkTarget?.length ?: 0)
                    if (retained > limits.maxDecoderMemory) {
                        throw DecompressionBombException("TAR: the listing's names exceed the decoder memory limit ${limits.maxDecoderMemory} B")
                    }
                    when {
                        entry.isSymbolicLink -> { entries += entry; sources += cursor.linkTarget }
                        entry.isHardLink -> {
                            // As TarReader lists it: the last earlier non-directory member of that name, with its size.
                            val target = entry.linkTarget.orEmpty()
                            val at = lastByName[tarLinkKey(target)] ?: -1
                            entries += if (at < 0) entry else entry.copy { size = entries[at].size }
                            sources += if (at < 0) target else sources[at] ?: at
                        }
                        else -> { entries += entry; sources += null }
                    }
                    if (!entry.isDirectory) lastByName[tarLinkKey(entry.name)] = entries.size - 1
                }
                else -> {
                    entries += entry
                    sources += null
                    val key = cursor.linkGroup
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
        }
        // The layer's own checks come after the archive's end.
        cursor.finish()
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
        return Listing(entries.issuedBy(this, options), sources.toTypedArray(), refusals).also { listing = it }
    }

    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        val out = ByteArrayBuilder(minOf(entry.size, 1L shl 16).toInt().coerceAtLeast(16))
        read(entry, ByteSink { bytes, offset, length ->
            if (out.size.toLong() + length > Int.MAX_VALUE - 8) throw ArchiveSizeException("${format.name}: '${entry.name}' does not fit in a ByteArray", null, entry.name)
            out.append(bytes, offset, length)
        }, limits)
        return out.takeByteArray()
    }

    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, format.name.uppercase())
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
                    limits.checkOutputSize(listed.size)
                    cursors.visit(source as Int? ?: index) { it.read(sink, limits) }
                }
            }
        }
    }

    override fun open(entry: ArchiveEntry, limits: ArchiveLimits): ByteSource {
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, format.name.uppercase())
        val index = listed.slotIn(this)
        val source = listing.sources[index]
        if (listing.refusals[index] != null || source is ByteArray || source is String) return ByteSource.of(read(entry, limits))
        limits.checkOutputSize(listed.size)
        return EntrySource(listed, cursors.take(source as Int? ?: index))
    }

    /** One entry's data, read from a cursor that this source has to itself until the data ends. */
    private inner class EntrySource(private val entry: ArchiveEntry, private var cursor: Cursor?) : ByteSource {
        private val data = cursor!!.data()
        private var closed = false

        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (closed || this@LayeredReader.closed) throw ArchiveClosedException("${format.name}: the source of '${entry.name}' is closed")
            val from = cursor ?: return -1
            val n = withEntryContext(entry.name, entry.dataOffset) { data.read(into, offset, length) }
            if (n < 0) {
                cursor = null
                cursors.keep(from)
            }
            return n
        }

        override fun close() {
            closed = true
            cursor?.close()
            cursor = null
        }
    }

    /**
     * One pass, in the order the data is stored. Entries that share data, as hard links do, are
     * open together and get it from one decode.
     */
    override fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks) {
        val listing = listing()
        fun payload(entry: ArchiveEntry): Int = entry.slotIn(this).let { listing.sources[it] as? Int ?: it }
        val wanted = listing.entries.inArchiveOrder(entries).sortedBy { payload(it) }
        readSharing(wanted, limits, sinks) { a, b -> payload(a) == payload(b) }
    }

    /** Every entry that has data comes from the one layer. */
    override fun decodeGroup(entry: ArchiveEntry): Int {
        val listing = listing()
        val index = listing.entries.resolveIssued(this, entry, format.name.uppercase()).slotIn(this)
        val source = listing.sources[index]
        return if (entry.isDirectory || source is ByteArray || source is String) -1 else 0
    }

    private val cursors = EntryCursors { Cursor() }

    /** A forward pass over the decoded layer. */
    private inner class Cursor : EntryCursor {
        private val layer: ByteSource
        private val tar: TarStreamReader?
        private val cpio: CpioStreamReader?

        override var index = -1
            private set

        /** Hears of a crc record that fails its sum; reads ignore it, since the listing refuses them. */
        var onMismatch: ((Int, ArchiveFormatException) -> Unit)? = null

        init {
            if (closed) throw ArchiveClosedException("${format.name}: reader is closed")
            val compressed = stream()
            var taken = 0L
            val counted = object : ByteSource by compressed {
                override fun read(into: ByteArray, offset: Int, length: Int): Int =
                    compressed.read(into, offset, length).also { if (it > 0) taken += it }
            }
            val decoding = decoder.source(counted, limits.forLayer())
            var decoded = 0L
            // The entries are the output, each under the limits; the layer answers to checkSkipped.
            layer = object : ByteSource by decoding {
                override fun read(into: ByteArray, offset: Int, length: Int): Int {
                    val n = decoding.read(into, offset, length)
                    if (n > 0) decoded += n
                    limits.checkSkipped(taken, decoded)
                    return n
                }
            }
            // Each read has checked its entry's size against its own limits.
            val forward = options.copy { limits = options.limits.forLayer() }
            tar = if (format == ArchiveFormat.TAR) TarStreamReader(layer, forward) else null
            cpio = if (tar == null) CpioStreamReader(layer, forward) else null
            // A directory's sum is checked before the reader hands the entry out.
            cpio?.onMismatch = { _, error -> onMismatch?.invoke(if (cpio.current == null) index + 1 else index, error) }
        }

        /** A TAR symbolic link's target as the archive stores it. */
        val linkTarget: ByteArray? get() = tar?.currentLinkBytes

        /** The hard-link group of a cpio member, or null for a member with one name. */
        val linkGroup: String? get() = cpio?.currentLinkKey

        val entry: ArchiveEntry? get() = if (tar != null) tar.current else cpio!!.current

        override fun next(): Boolean {
            if ((if (tar != null) tar.next() else cpio!!.next()) == null) return false
            index++
            return true
        }

        fun read(sink: ByteSink, limits: ArchiveLimits): Long = if (tar != null) tar.read(sink, limits) else cpio!!.read(sink, limits)

        fun data(): ByteSource = if (tar != null) tar.data() else cpio!!.data()

        /** Decode what follows the archive, so the layer's last checks run too, and close. */
        fun finish() {
            val rest = ByteArray(1 shl 16)
            while (layer.read(rest, 0, rest.size) >= 0) Unit
            close()
        }

        override fun close(): Unit = layer.close()
    }

    override fun close() {
        if (closed) return
        closed = true
        listing = null
        cursors.close()
        owned?.close()
    }

    override fun toString(): String = "LayeredReader(format=${format.name}, decoder=${decoder.id}, source=${owned ?: "bytes"})"
}
