package io.github.yuroyami.archivekodec.archive.wim

import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun WimReader(source: RandomAccessSource, limits: ArchiveLimits): WimReader = WimReader(source, options(limits))
