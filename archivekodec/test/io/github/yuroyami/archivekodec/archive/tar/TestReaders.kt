package io.github.yuroyami.archivekodec.archive.tar

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun TarReader(source: RandomAccessSource, limits: ArchiveLimits): TarReader = TarReader(source, options(limits))
fun TarReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): TarReader =
    TarReader(source, options(limits, names))

fun TarStreamReader(source: ByteSource, limits: ArchiveLimits, names: ArchiveNameDecoder? = null): TarStreamReader =
    TarStreamReader(source, options(limits, names))
fun TarStreamSink(visitor: TarStreamVisitor, limits: ArchiveLimits, names: ArchiveNameDecoder? = null): TarStreamSink =
    TarStreamSink(visitor, options(limits, names))
