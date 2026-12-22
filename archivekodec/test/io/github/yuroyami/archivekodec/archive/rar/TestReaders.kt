package io.github.yuroyami.archivekodec.archive.rar

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun RarReader(source: RandomAccessSource, limits: ArchiveLimits): RarReader = RarReader(source, options(limits))
fun RarReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): RarReader =
    RarReader(source, options(limits, names))
