package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * A reader whose entries share decodes, such as the files of one 7z folder (a solid block).
 * archivekodec-parallel reads the entries of one group on one reader, in order, so each group is
 * decoded once, and different groups on different readers at once.
 */
@InternalArchiveKodecApi public interface DecodeGroups {
    /** The group of [entry], one of this reader's own; -1 when it shares no decode. */
    @Throws(ArchiveException::class)
    public fun decodeGroup(entry: ArchiveEntry): Int
}
