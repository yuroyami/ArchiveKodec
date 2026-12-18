package io.github.yuroyami.archivekodec.base

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/**
 * An exception that reports malformed input under its own type, such as a DEFLATE stream's
 * `InflateException`. When a reader adds the entry and offset to it, the copy is an
 * [ArchiveFormatException].
 */
@ArchiveKodecSpi
public interface MalformedInputFailure
