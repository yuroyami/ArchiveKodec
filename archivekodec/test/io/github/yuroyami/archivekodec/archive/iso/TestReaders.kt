package io.github.yuroyami.archivekodec.archive.iso

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun IsoReader(source: RandomAccessSource, limits: ArchiveLimits): IsoReader = IsoReader(source, options(limits))
fun IsoReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): IsoReader =
    IsoReader(source, options(limits, names))
