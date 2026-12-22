package io.github.yuroyami.archivekodec.archive.squashfs

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun SquashfsReader(source: RandomAccessSource, limits: ArchiveLimits): SquashfsReader = SquashfsReader(source, options(limits))
fun SquashfsReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): SquashfsReader =
    SquashfsReader(source, options(limits, names))
