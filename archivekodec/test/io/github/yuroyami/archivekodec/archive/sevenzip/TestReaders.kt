package io.github.yuroyami.archivekodec.archive.sevenzip

import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun SevenZipReader(source: RandomAccessSource, limits: ArchiveLimits): SevenZipReader = SevenZipReader(source, options(limits))
