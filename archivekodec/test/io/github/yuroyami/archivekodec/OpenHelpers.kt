package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.security.ArchiveLimits

// Short forms of ArchiveKodec.open for tests that set one or two options.

fun options(limits: ArchiveLimits = ArchiveLimits.DEFAULT, names: ArchiveNameDecoder? = null): ArchiveOpenOptions =
    ArchiveOpenOptions { this.limits = limits; nameDecoder = names }

fun ArchiveKodec.open(bytes: ByteArray, limits: ArchiveLimits): ArchiveReader = open(bytes, options(limits))
fun ArchiveKodec.open(bytes: ByteArray, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ArchiveReader =
    open(bytes, options(limits, names))
fun ArchiveKodec.open(bytes: ByteArray, formats: FormatRegistry, format: String? = null, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT): ArchiveReader =
    open(bytes, options.copy { this.formats = formats; this.format = format?.let(::ArchiveFormat) })

fun ArchiveKodec.open(source: RandomAccessSource, limits: ArchiveLimits): ArchiveReader = open(source, options(limits))
fun ArchiveKodec.open(source: RandomAccessSource, names: ArchiveNameDecoder, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ArchiveReader =
    open(source, options(limits, names))
fun ArchiveKodec.open(source: RandomAccessSource, formats: FormatRegistry, format: String? = null, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT): ArchiveReader =
    open(source, options.copy { this.formats = formats; this.format = format?.let(::ArchiveFormat) })
