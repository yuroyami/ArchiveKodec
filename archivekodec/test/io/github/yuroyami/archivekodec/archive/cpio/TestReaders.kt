package io.github.yuroyami.archivekodec.archive.cpio

import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of the readers of this format for tests that set one or two options.

fun CpioReader(source: RandomAccessSource, limits: ArchiveLimits): CpioReader = CpioReader(source, options(limits))
fun CpioReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): CpioReader =
    CpioReader(source, options(limits, names))

fun InitramfsReader(source: RandomAccessSource, limits: ArchiveLimits): InitramfsReader = InitramfsReader(source, options(limits))
fun InitramfsReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): InitramfsReader =
    InitramfsReader(source, options(limits, names))
fun InitramfsReader(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits, codecs: CodecRegistry): InitramfsReader =
    InitramfsReader(source, options(limits, names).copy { this.codecs = codecs })

fun CpioStreamReader(source: ByteSource, limits: ArchiveLimits, names: ArchiveNameDecoder? = null): CpioStreamReader =
    CpioStreamReader(source, options(limits, names))
fun CpioStreamSink(visitor: CpioStreamVisitor, limits: ArchiveLimits, names: ArchiveNameDecoder? = null): CpioStreamSink =
    CpioStreamSink(visitor, options(limits, names))
