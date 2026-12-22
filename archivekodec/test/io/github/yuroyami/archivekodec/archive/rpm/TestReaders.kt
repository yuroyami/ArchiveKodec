package io.github.yuroyami.archivekodec.archive.rpm

import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun RpmReader(source: RandomAccessSource, limits: ArchiveLimits): RpmReader = RpmReader(source, options(limits))
