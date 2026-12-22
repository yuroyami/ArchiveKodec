package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.ArchivePathException
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.security.PathGuard
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** Attach known source context without losing the failure category or original cause. */
@ArchiveKodecSpi public inline fun <T> withEntryContext(name: String, offset: Long, operation: () -> T): T = try {
    operation()
} catch (error: ArchiveException) {
    throw error.withEntryContext(name, offset)
}

@ArchiveKodecSpi public fun ArchiveException.withEntryContext(name: String, fallbackOffset: Long, relativeOffset: Boolean = false): ArchiveException {
    if (entryName != null && offset != null || this is ArchivePathException) return this
    val known = offset
    val position = if (relativeOffset && known != null) fallbackOffset + known else known ?: fallbackOffset
    val label = entryName ?: name
    val text = "${message} (entry '$label', source offset $position)"
    return when (this) {
        is ArchiveClosedException -> ArchiveClosedException(text, position, label, this)
        is DecompressionBombException -> DecompressionBombException(text, position, label, this)
        is ArchiveUnsupportedException -> ArchiveUnsupportedException(text, position, label, this)
        is ArchiveIOException -> ArchiveIOException(text, this, position, label)
        is ArchivePasswordException -> ArchivePasswordException(text, position, label, this)
        is ArchiveAuthenticationException -> ArchiveAuthenticationException(text, position, label, this)
        is ArchiveSizeException -> ArchiveSizeException(text, position, label, this)
        is ArchiveFormatException -> ArchiveFormatException(text, position, label, this)
        else -> ArchiveException(text, this, position, label)
    }
}

/**
 * Check every name as [options] ask, then mark each listed entry as [owner]'s, so
 * [resolveIssued] accepts it and its unchanged copies. Returns a read-only snapshot,
 * so a caller cannot replace a trusted entry.
 *
 * @throws io.github.yuroyami.archivekodec.security.ArchivePathException for an unsafe
 * name when [ArchiveOpenOptions.rejectUnsafeNames] is set, or a repeated one when
 * [ArchiveOpenOptions.rejectDuplicateNames] is.
 */
@ArchiveKodecSpi public fun List<ArchiveEntry>.issuedBy(owner: Any, options: ArchiveOpenOptions): List<ArchiveEntry> {
    val names = NameChecks(options)
    for (entry in this) names.check(entry)
    val snapshot = toTypedArray()
    snapshot.forEachIndexed { index, entry -> entry.issue(owner, index) }
    return object : AbstractList<ArchiveEntry>() {
        override val size: Int get() = snapshot.size
        override fun get(index: Int): ArchiveEntry = snapshot[index]
    }
}

/**
 * Return [owner]'s listed entry for [entry]. Entries built by hand, issued by another
 * reader, or copied with changed metadata fail with an exception naming the entry.
 */
@ArchiveKodecSpi public fun List<ArchiveEntry>.resolveIssued(owner: Any, entry: ArchiveEntry, format: String): ArchiveEntry {
    val listed = getOrNull(entry.slotIn(owner))
        ?: throw ArchiveFormatException("$format: entry '${entry.name}' was not listed by this reader", null, entry.name)
    if (listed != entry) {
        throw ArchiveFormatException("$format: supplied entry metadata differs from this reader's listing", listed.dataOffset, listed.name)
    }
    return listed
}

/**
 * The name checks that [options] ask for, over the entries of one listing in order. With
 * [ArchiveOpenOptions.rejectDuplicateNames] it holds one map entry for each distinct name, which
 * [ArchiveLimits.maxEntries] bounds.
 */
@ArchiveKodecSpi public class NameChecks(options: ArchiveOpenOptions) {
    private val unsafe = options.rejectUnsafeNames
    /** Name to whether every entry with it so far was a directory; null when names may repeat. */
    private val seen = if (options.rejectDuplicateNames) HashMap<String, Boolean>() else null

    /** @throws io.github.yuroyami.archivekodec.security.ArchivePathException if [entry]'s name is refused. */
    public fun check(entry: ArchiveEntry) {
        if (unsafe && !PathGuard.isRootDirectory(entry)) PathGuard.sanitize(entry.name)
        if (seen == null) return
        val previous = seen[entry.name]
        if (previous != null && !(previous && entry.isDirectory)) {
            throw io.github.yuroyami.archivekodec.security.ArchivePathException("archive: the name '${entry.name}' repeats", entry.name)
        }
        seen[entry.name] = entry.isDirectory
    }
}
