@file:OptIn(ExperimentalJsExport::class)
@file:JsExport

/**
 * `archivekodec/tar`: TAR archives (ustar, pax and GNU), importing only `archivekodec-unix`. A
 * `.tar.gz` is a gzip member holding a TAR: decompress it with `archivekodec/gzip` first.
 */
package io.github.yuroyami.archivekodec.js.subpath.tar

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.js.Archive
import io.github.yuroyami.archivekodec.js.DEFAULT_MAX_BYTES
import io.github.yuroyami.archivekodec.js.ZipMember
import io.github.yuroyami.archivekodec.js.kinded
import io.github.yuroyami.archivekodec.js.limits
import org.khronos.webgl.Uint8Array
import io.github.yuroyami.archivekodec.js.bytes
import io.github.yuroyami.archivekodec.js.toUint8

/** Open the TAR archive in [data]; each member read produces at most [maxBytes] bytes. */
public fun open(data: Uint8Array, maxBytes: Double = DEFAULT_MAX_BYTES): Archive =
    kinded { Archive(TarReader(ByteArrayRandomAccessSource(data.bytes()), ArchiveOpenOptions { limits = limits(maxBytes) })) }

/** Write [members] as a TAR archive, in the order given. */
public fun write(members: Array<ZipMember>): Uint8Array =
    kinded { TarWriter.write(members.map { EntrySpec.file(it.name, it.data.bytes()) }).toUint8() }
