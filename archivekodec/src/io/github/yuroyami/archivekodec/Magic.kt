package io.github.yuroyami.archivekodec

import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.RandomAccessSource

/**
 * Magic-byte format sniffer. It reads a header, or the first 512 bytes of a
 * [RandomAccessSource], and returns the matching [ArchiveFormat]. ISO 9660's signature is
 * at byte 32769: the source overload reads those 5 bytes too when the first 512 are zeros
 * or end in a boot signature, and the header overload finds it only in a header at least
 * 32774 bytes long. Likewise HFS+'s signature at byte 1024, read when the first 512 bytes are
 * zeros or HFS boot blocks, and a DMG's trailer, read when the first bytes can start a disk
 * image. Raw Snappy and
 * Brotli have no identifying magic bytes. LZMA-alone headers are too weak to
 * identify reliably here, so this object never returns BROTLI or LZMA.
 * SNAPPY identifies the standard framed stream header. A match identifies a format
 * candidate; readers and codecs validate its complete structure and payload.
 * This object runs the header probes of [Formats.REGISTRY], in its order, and no
 * fallback probe. Use [FormatRegistry] or
 * [io.github.yuroyami.archivekodec.ArchiveKodec.sniff] with a registry for custom
 * probes, including formats whose signatures occur beyond the header.
 */
public object Magic {

    /** Identify a format from the supplied header bytes, or return [ArchiveFormat.UNKNOWN]. No payload is decoded. */
    @JvmStatic
    public fun sniff(header: ByteArray): ArchiveFormat = detect(header, ByteArrayRandomAccessSource(header))

    /**
     * Sniff up to 512 bytes, filling partial reads without taking source ownership.
     * Inconsistent sizes, premature EOF and invalid read counts are format errors.
     *
     * @throws ArchiveFormatException if the source range or returned read count is invalid.
     * @throws ArchiveException if the supplied source reports an IO or lifecycle failure.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun sniff(source: RandomAccessSource): ArchiveFormat {
        val header = FormatRegistry.readHeader(source)
        if (header.isEmpty()) return ArchiveFormat.UNKNOWN
        return detect(header, source)
    }

    private fun detect(header: ByteArray, source: RandomAccessSource): ArchiveFormat =
        Formats.REGISTRY.formats.firstOrNull { it.matches({ header }, source) }?.id ?: ArchiveFormat.UNKNOWN
}
