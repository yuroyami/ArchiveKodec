package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun DmgReader(source: RandomAccessSource, limits: ArchiveLimits): DmgReader = DmgReader(source, options(limits))

fun HfsReader(source: RandomAccessSource, limits: ArchiveLimits): HfsReader = HfsReader(source, options(limits))
