package io.github.yuroyami.archivekodec.archive.ar

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.archive.asByteSource
import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.readEntryChecked
import io.github.yuroyami.archivekodec.archive.copyRangeTo
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ExternalMemberResolver
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * Unix `ar` reader (`.a` / `.deb` / `.lib`). No compression: concatenated members
 * with 60-byte ASCII headers. Handles trailing-slash short names and GNU/COFF
 * `//` long-name tables (`/offset` references) and BSD `#1/len` inline names.
 * GNU indices (`/`, `/SYM64/`), the name table (`//`) and a leading BSD ranlib
 * index are skipped as entries.
 * [limits] caps the listing count and supplies the default policy for each read.
 *
 * GNU thin archives (`!<thin>`) store only member headers and paths; their members report
 * a zero [ArchiveEntry.compressedSize] and are read through [externalMembers]. Without a
 * resolver, reading one throws [io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException].
 *
 * Owns the supplied source; close this reader to release it, including after a
 * failed operation. This reader is not thread-safe. Keep it on one thread or
 * externally serialize all access, including [close]. The list from [entries]
 * must be treated as read-only; it may share the reader's cached metadata.
 */
public class ArReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8

    /** Supplies thin-archive members, which are stored outside the archive; null refuses them. */
    public val externalMembers: ExternalMemberResolver? = options.externalMembers

    /** Listed entries, with whether each is stored outside the archive. */
    private class Directory(val entries: List<ArchiveEntry>, val external: BooleanArray)

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "ArReader(source=$ownedSource)"

    override val format: ArchiveFormat = ArchiveFormat.AR

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    private fun directory(): Directory = ownedSource.metadata {
        val external = ArrayList<Boolean>()
        val entries = parse(external)
        Directory(entries.issuedBy(this, options), external.toBooleanArray())
    }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ar")
        if (!directory.external[listed.slotIn(this)]) return readListed(listed, limits)
        limits.checkOutputSize(listed.size)
        val resolver = externalMembers ?: throw ArchiveUnsupportedException(
            "ar: thin archive member is stored outside the archive; supply an ExternalMemberResolver", entryName = listed.name)
        val bytes = resolver.resolve(listed.name)
            ?: throw ArchiveFormatException("ar: external member was not found", entryName = listed.name)
        if (bytes.size.toLong() != listed.size) {
            throw ArchiveFormatException("ar: external member has ${bytes.size} bytes, the archive says ${listed.size}", entryName = listed.name)
        }
        return bytes.copyOf()
    }

    /** Stream a member stored in the archive to [sink] in pieces of at most a MiB. */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ar")
        if (directory.external[listed.slotIn(this)]) return super.read(listed, sink, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            limits.checkRatio(listed.size, listed.size)
            ownedSource.source.copyRangeTo(listed.dataOffset, listed.size, sink, null)
        }
    }

    /** Read the member's data from the archive as the caller asks for it. */
    @Throws(ArchiveException::class)
    override fun open(entry: ArchiveEntry, limits: ArchiveLimits): ByteSource {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ar")
        if (directory.external[listed.slotIn(this)]) return super.open(listed, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(listed.size)
            limits.checkRatio(listed.size, listed.size)
            ownedSource.source.asByteSource(listed.dataOffset, listed.size)
        }
    }

    private fun readListed(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray = withEntryContext(entry.name, entry.dataOffset) {
        val source = ownedSource.source
        limits.checkOutputSize(entry.size)
        limits.checkRatio(entry.size, entry.size)
        return@withEntryContext source.readEntryChecked(entry.dataOffset, entry.size)
    }

    private fun parse(external: MutableList<Boolean>): List<ArchiveEntry> {
        val total = source.size
        val magic = if (total < 8) "" else source.readFully(0, 8).decodeToString()
        if (magic != ArHeaderState.MAGIC && magic != ArHeaderState.THIN_MAGIC) throw ArchiveFormatException("ar: invalid archive magic", 0)
        val headers = ArHeaderState(options, thin = magic == ArHeaderState.THIN_MAGIC)
        val out = ArrayList<ArchiveEntry>()
        var pos = 8L
        while (total - pos >= ArHeaderState.HEADER_SIZE) {
            var step = headers.onHeader(source.readFully(pos, ArHeaderState.HEADER_SIZE), pos) ?: break // padding, or damage: checked below
            pos += ArHeaderState.HEADER_SIZE
            if (step is ArHeaderState.Step.Name) {
                val length = step.length.toLong()
                val name = withEntryContext(step.reference, pos) { source.readFullyChecked(pos, length) }
                step = headers.onName(name, pos)
                pos += name.size
            }
            // Members are aligned to two bytes; a missing last padding byte is a truncated archive.
            pos += when (step) {
                is ArHeaderState.Step.Table -> {
                    source.requireRange(pos, step.size.toLong() + step.padding)
                    headers.onTable(source.readFullyChecked(pos, step.size.toLong()))
                    step.size.toLong() + step.padding
                }
                is ArHeaderState.Step.Skip -> {
                    source.requireRange(pos, step.size)
                    source.requireRange(pos + step.size, step.padding.toLong())
                    step.size + step.padding
                }
                is ArHeaderState.Step.Entry -> {
                    source.requireRange(pos, step.size)
                    source.requireRange(pos + step.size, step.padding.toLong())
                    out.add(step.entry.locatedAt(if (step.inline) pos else -1))
                    external.add(!step.inline)
                    step.size + step.padding
                }
                is ArHeaderState.Step.Name -> error("a name follows a header only")
            }
        }
        requirePadding(pos, total)
        return out
    }

    /** What follows the last member may only be padding; anything else is a damaged header. */
    private fun requirePadding(from: Long, total: Long) {
        var at = from
        while (at < total) {
            val piece = source.readFully(at, minOf(total - at, 64L * 1024).toInt())
            if (!piece.all(ArHeaderState::isPadding)) throw ArchiveFormatException(ArHeaderState.BAD_HEADER, from)
            at += piece.size
        }
    }

    /** The format descriptor, and the reader's internal format constants. */
    public companion object {
        /** ar's descriptor: `!<arch>` or, for a GNU thin archive, `!<thin>`. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.AR, { header, _ ->
            header.hasPrefix(0x21, 0x3C, 0x61, 0x72, 0x63, 0x68, 0x3E, 0x0A) || header.hasPrefix(0x21, 0x3C, 0x74, 0x68, 0x69, 0x6E, 0x3E, 0x0A)
        }) { source, options ->
            ArReader(source, options)
        }
    }
}
