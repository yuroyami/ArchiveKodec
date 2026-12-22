package io.github.yuroyami.archivekodec.archive.lha

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun LhaReader(source: RandomAccessSource, limits: ArchiveLimits): LhaReader = LhaReader(source, options(limits))
fun LhaReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): LhaReader =
    LhaReader(source, options(limits, names))
