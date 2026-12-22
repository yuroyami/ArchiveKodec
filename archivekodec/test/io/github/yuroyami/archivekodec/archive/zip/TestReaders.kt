package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun ZipReader(source: RandomAccessSource, limits: ArchiveLimits): ZipReader = ZipReader(source, options(limits))
fun ZipReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ZipReader =
    ZipReader(source, options(limits, names))
fun ZipReader(source: RandomAccessSource, codecs: CodecRegistry): ZipReader = ZipReader(source, ArchiveLimits.DEFAULT, codecs)
fun ZipReader(source: RandomAccessSource, limits: ArchiveLimits, codecs: CodecRegistry): ZipReader =
    ZipReader(source, options(limits).copy { this.codecs = codecs })
fun ZipReader(source: RandomAccessSource, names: ArchiveNameDecoder, codecs: CodecRegistry): ZipReader =
    ZipReader(source, options(names = names).copy { this.codecs = codecs })
fun ZipReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits, codecs: CodecRegistry): ZipReader =
    ZipReader(source, options(limits, names).copy { this.codecs = codecs })

fun ZipStreamReader(source: ByteSource, limits: ArchiveLimits, names: ArchiveNameDecoder? = null): ZipStreamReader =
    ZipStreamReader(source, options(limits, names))
fun ZipStreamReader(source: ByteSource, limits: ArchiveLimits = ArchiveLimits.DEFAULT, names: ArchiveNameDecoder? = null, codecs: CodecRegistry): ZipStreamReader =
    ZipStreamReader(source, options(limits, names).copy { this.codecs = codecs })
