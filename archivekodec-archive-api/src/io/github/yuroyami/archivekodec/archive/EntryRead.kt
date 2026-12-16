package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveAuthenticationException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.base.MalformedInputFailure
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.ArchivePathException
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.security.PathGuard
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/** Attach known source context without losing the failure category or original cause. */
@InternalArchiveKodecApi public inline fun <T> withEntryContext(name: String, offset: Long, operation: () -> T): T = try {
    operation()
} catch (error: ArchiveException) {
    throw error.withEntryContext(name, offset)
}

@InternalArchiveKodecApi public fun ArchiveException.withEntryContext(name: String, fallbackOffset: Long, relativeOffset: Boolean = false): ArchiveException {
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
        is ArchiveFormatException, is MalformedInputFailure -> ArchiveFormatException(text, position, label, this)
        else -> ArchiveException(text, this, position, label)
    }
}

/**
 * Check every name against [limits], then mark each listed entry as [owner]'s, so
 * [resolveIssued] accepts it and its unchanged copies. Returns a read-only snapshot,
 * so a caller cannot replace a trusted entry.
 *
 * @throws io.github.yuroyami.archivekodec.security.ArchivePathException for an unsafe
 * name when [ArchiveLimits.rejectUnsafeNames] is set, or a repeated one when
 * [ArchiveLimits.rejectDuplicateNames] is.
 */
@InternalArchiveKodecApi public fun List<ArchiveEntry>.issuedBy(owner: Any, limits: ArchiveLimits): List<ArchiveEntry> {
    if (limits.rejectUnsafeNames) {
        for (entry in this) if (!PathGuard.isRootDirectory(entry)) PathGuard.sanitize(entry.name)
    }
    if (limits.rejectDuplicateNames) {
        val names = DuplicateNames()
        for (entry in this) names.add(entry)
    }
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
@InternalArchiveKodecApi public fun List<ArchiveEntry>.resolveIssued(owner: Any, entry: ArchiveEntry, format: String): ArchiveEntry {
    val listed = getOrNull(entry.slotIn(owner))
        ?: throw ArchiveFormatException("$format: entry '${entry.name}' was not listed by this reader", null, entry.name)
    if (listed != entry) {
        throw ArchiveFormatException("$format: supplied entry metadata differs from this reader's listing", listed.dataOffset, listed.name)
    }
    return listed
}

/**
 * Tracks listed names for [ArchiveLimits.rejectDuplicateNames]: a name may repeat only when
 * every entry with it is a directory. Holds one map entry per distinct name, which
 * [ArchiveLimits.maxEntries] bounds.
 */
@InternalArchiveKodecApi public class DuplicateNames {
    // Name -> whether every entry with it so far was a directory.
    private val seen = HashMap<String, Boolean>()

    /** @throws io.github.yuroyami.archivekodec.security.ArchivePathException if [entry]'s name repeats. */
    public fun add(entry: ArchiveEntry) {
        val previous = seen[entry.name]
        if (previous != null && !(previous && entry.isDirectory)) {
            throw io.github.yuroyami.archivekodec.security.ArchivePathException("archive: the name '${entry.name}' repeats", entry.name)
        }
        seen[entry.name] = entry.isDirectory
    }
}
