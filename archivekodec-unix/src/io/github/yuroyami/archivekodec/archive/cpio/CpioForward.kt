package io.github.yuroyami.archivekodec.archive.cpio

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * Lists cpio records read forward through a [CpioStreamSink] as [CpioReader] lists them: every link
 * of a hard-link group with the size of the group's last nonempty payload, which is what it reads.
 * A crc record whose body fails its sum refuses reads of its group, not the listing, as
 * [CpioReader] refuses them. Feed it with [sink], then call [finish].
 */
@ArchiveKodecSpi public class CpioForwardListing(options: ArchiveOpenOptions, sequence: Boolean = false) {
    private val entries = ArrayList<ArchiveEntry>()
    private val payloads = HashMap<String, Int>()
    private val members = HashMap<String, MutableList<Int>>()
    private val mismatches = HashMap<Int, ArchiveException>()

    /** True when the last archive read ended with its trailer. */
    public var endedWithTrailer: Boolean = false
        private set

    /** The sink to write the archive to. */
    public val sink: CpioStreamSink

    init {
        lateinit var parser: CpioStreamSink
        parser = CpioStreamSink(object : CpioStreamVisitor {
            override fun onEntry(entry: ArchiveEntry) {
                endedWithTrailer = false
                val index = entries.size
                entries += entry
                val key = parser.currentLinkKey ?: return
                val group = members.getOrPut(key) { ArrayList() }
                if (group.isNotEmpty() && (entries[group[0]].unixMode ?: 0) and 0xF000 != (entry.unixMode ?: 0) and 0xF000) {
                    throw ArchiveFormatException("cpio: conflicting hard-link file types", entry.dataOffset, entry.name)
                }
                group += index
                if (entry.size > 0 || payloads[key] == null) payloads[key] = index
            }

            override fun onData(entry: ArchiveEntry, bytes: ByteArray, offset: Int, length: Int) {}
        }, options)
        // A directory's body is summed before the sink reports the directory, so it is the next index.
        parser.onChecksumMismatch = { entry, error ->
            val index = if (entries.lastOrNull() === entry) entries.size - 1 else entries.size
            mismatches.getOrPut(index) { error }
        }
        parser.sequence = sequence
        parser.onTrailer = { endedWithTrailer = true }
        sink = parser
    }

    /** What [finish] returns: the entries, where each reads its data from, and the reads refused. */
    public class Result internal constructor(
        public val entries: List<ArchiveEntry>,
        /** For each entry, the index of the entry whose data it reads: its own, or its group's payload. */
        public val payloads: IntArray,
        /** For each entry, the failure that refuses its reads, or null. */
        public val refusals: Array<ArchiveException?>,
    )

    /** Check the archive ended cleanly and return the listing. */
    public fun finish(): Result {
        sink.finish()
        // The trailer of a single archive ends the sink without the sequence callback.
        if (!sink.sequence && sink.endedAtTrailer) endedWithTrailer = true
        val from = IntArray(entries.size) { it }
        val refusals = arrayOfNulls<ArchiveException>(entries.size)
        for ((index, error) in mismatches) refusals[index] = error
        for ((key, group) in members) {
            val payload = payloads.getValue(key)
            val size = entries[payload].size
            val failure = group.firstNotNullOfOrNull { mismatches[it] }
            for (index in group) {
                from[index] = payload
                entries[index] = entries[index].copy { this.size = size; compressedSize = size }
                if (failure != null) refusals[index] = failure
            }
        }
        return Result(entries, from, refusals)
    }
}
