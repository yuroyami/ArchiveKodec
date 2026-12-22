package io.github.yuroyami.archivekodec.archive.cab

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun CabReader(source: RandomAccessSource, limits: ArchiveLimits): CabReader = CabReader(source, options(limits))
fun CabReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): CabReader =
    CabReader(source, options(limits, names))
