package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.EncoderSession
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * Writes an archive one entry at a time, whatever its format. The stream writers
 * (`ZipStreamWriter`, `TarStreamWriter`, `ArStreamWriter`, `CpioStreamWriter` and
 * `SevenZipStreamWriter`) write each entry as it is put. A format that needs every entry before
 * its first byte, such as ISO 9660 or SquashFS, has a `writer(sink, options)` function on its
 * writer object: that one keeps the entries and writes them all in [finish].
 *
 * This copies an archive to another format:
 * ```
 * for (entry in reader.entries()) writer.put(entry.toSpec(reader.open(entry)))
 * writer.finish()
 * ```
 *
 * A writer is used once. It does not close the sink it was given.
 *
 * Threads: not thread-safe (docs/threads.md).
 */
public interface ArchiveWriter {
    /**
     * Write [entry], or keep it for [finish]. Its data source is read once, here or in [finish].
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveFormatException for an entry the format
     *   cannot hold, or, when the writer is strict, one with metadata the format would drop.
     * @throws IllegalArgumentException for a value that does not fit its field.
     * @throws IllegalStateException after [finish].
     * @throws ArchiveException for a failure of the data or the sink.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun put(entry: EntrySpec)

    /**
     * Write what ends the archive. Nothing is readable before this returns. Later calls do nothing.
     * @throws ArchiveException for a failure of the sink, or an earlier failure of the writer.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun finish()
}

/**
 * An archive compressed whole, such as a `.tar.gz`: [archive] writes into [compressor], and
 * [finish] finishes both, the archive first.
 * ```
 * val gzip = Codecs.GZIP.encoder(sink)
 * val writer = CompressedArchiveWriter(TarStreamWriter(gzip), gzip)
 * ```
 */
public class CompressedArchiveWriter(private val archive: ArchiveWriter, private val compressor: EncoderSession) : ArchiveWriter {
    private var finished = false

    /** Write [entry] with the archive's writer. Throws as that writer does. */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun put(entry: EntrySpec): Unit = archive.put(entry)

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun finish() {
        archive.finish()
        if (finished) return
        compressor.finish()
        finished = true
    }
}

/** An [ArchiveWriter] for a format that needs all its entries at once: [write] gets them in [finish]. */
@ArchiveKodecSpi
public class CollectingArchiveWriter(private val write: (List<EntrySpec>) -> Unit) : ArchiveWriter {
    private val entries = ArrayList<EntrySpec>()
    private var finished = false
    private val failure = FailStop()

    override fun put(entry: EntrySpec) {
        failure.check()
        check(!finished) { "the archive writer is finished" }
        entries += entry
    }

    override fun finish() {
        failure.guarded {
            if (finished) return
            finished = true
            write(entries)
            entries.clear()
        }
    }
}
