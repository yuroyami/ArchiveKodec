package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmField

/**
 * HFS+ and HFSX volume reader (Apple Technical Note TN1150), for a plain image such as a
 * partition `dmg2img` or `hdiutil convert -format UDTO` wrote, or one wrapped in an HFS
 * volume. [DmgReader] lists the HFS+ partition of a `.dmg` the same way.
 *
 * Folders are listed with a trailing slash before their contents, depth first in catalog
 * order. Names are the catalog's UTF-16 names as stored (decomposed, as HFS+ keeps them), with
 * a `/` in a name shown as `:`, as macOS shows it. A nonempty resource fork is listed after its
 * file as `file:rsrc`, with [ArchiveEntry.streamOf] naming the file, as WIM's alternate data
 * streams are. Files compressed with `decmpfs` (zlib, LZVN or LZFSE, in the attribute or in the
 * resource fork) read decompressed, and their resource fork is not listed. Hard links are
 * listed as ordinary files reading their `iNode` file's data; symbolic links read as their
 * target. Owners, modes, device numbers, the four dates and inline extended attributes are
 * exposed. The private hard-link folders and the journal files are not listed.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class HfsReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits

    private class Listing(val entries: List<ArchiveEntry>, val volume: HfsVolume)

    private val ownedSource = ReaderSource<Listing>(source)

    override val format: ArchiveFormat = ArchiveFormat.HFS

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "HfsReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = listing().entries

    private fun listing(): Listing = ownedSource.metadata {
        val volume = HfsVolume(ownedSource.source, limits)
        Listing(volume.entries.issuedBy(this, options), volume)
    }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listed = listing().entries.resolveIssued(this, entry, "HFS")
        requireByteArraySize(listed.size, listed.dataOffset)
        val out = ByteArrayBuilder(minOf(listed.size, 1L shl 20).toInt().coerceAtLeast(16), listed.size.toInt().coerceAtLeast(16))
        read(listed, { b, o, n -> out.append(b, o, n) }, limits)
        return out.takeByteArray()
    }

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val listing = listing()
        val listed = listing.entries.resolveIssued(this, entry, "HFS")
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            listing.volume.read(listing.volume.items[listed.slotIn(this)], listed.size, sink, limits)
        }
    }

    public companion object {
        /**
         * HFS+'s descriptor: `H+` or `HX` at byte 1024, or an HFS volume header that embeds one.
         * Given a 512-byte header, detection reads byte 1024 only when those bytes, the start of
         * the boot blocks, are zeros or start with the `LK` boot block signature.
         */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.HFS, { header, source ->
            (header.size >= 1536 || header.size == 512 && (header.all { it.toInt() == 0 } || header[0] == 'L'.code.toByte() && header[1] == 'K'.code.toByte())) &&
                HfsVolume.detect(source)
        }) { source, options ->
            HfsReader(source, options)
        }
    }
}
