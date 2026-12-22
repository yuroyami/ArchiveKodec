package io.github.yuroyami.archivekodec.archive.ar

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ExternalMemberResolver
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun ArReader(source: RandomAccessSource, limits: ArchiveLimits): ArReader = ArReader(source, options(limits))
fun ArReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ArReader =
    ArReader(source, options(limits, names))
fun ArReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits, members: ExternalMemberResolver?): ArReader =
    ArReader(source, options(limits, names).copy { externalMembers = members })

fun ArStreamReader(source: ByteSource, limits: ArchiveLimits, names: ArchiveNameDecoder? = null): ArStreamReader =
    ArStreamReader(source, options(limits, names))
