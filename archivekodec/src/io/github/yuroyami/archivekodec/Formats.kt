package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.ar.ArReader
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.dmg.DmgReader
import io.github.yuroyami.archivekodec.archive.dmg.HfsReader
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.archive.lha.LhaReader
import io.github.yuroyami.archivekodec.archive.rar.RarReader
import io.github.yuroyami.archivekodec.archive.rpm.RpmReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.archive.xar.XarReader
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import kotlin.jvm.JvmField

/**
 * The formats built into the umbrella artifact. A format module alone offers only its own
 * descriptor, such as `TarReader.FORMAT`; combine descriptors with [FormatRegistry.of].
 */
public object Formats {
    /**
     * TAR as the facade detects it: [TarReader.FORMAT], except that a source starting with an
     * end-of-archive record of zeros and ending in a ZIP end record is left to ZIP. The last part
     * of a split ZIP archive can start in the middle of a run of zeros.
     */
    internal val TAR: FormatSpec = FormatSpec.byHeader(ArchiveFormat.TAR, { header, source ->
        TarReader.FORMAT.matches({ header }, source) &&
            !(isZeroRecord(header) && source.size > 512 && ZipReader.FORMAT.fallback?.matches(source) == true)
    }) { source, options -> TarReader.FORMAT.open(source, options) }

    /**
     * Built-in header rules; DMG (by its trailer), ISO 9660, HFS+, TAR, ZIP, ar, cpio, 7z, RAR,
     * CAB, WIM, SquashFS, XAR, RPM and LHA readers, with ZIP's footer search as a fallback;
     * and the compression layers that [ArchiveKodec.open] removes, one at most: gzip, bzip2,
     * xz, lzip, Unix compress, lzop, zstd, LZ4 and framed Snappy. A zlib stream is detected
     * but not opened. LZMA and BROTLI never sniff automatically, but can be replaced and
     * selected explicitly by id.
     */
    @JvmField
    public val REGISTRY: FormatRegistry = FormatRegistry.of(
        // A disk image is known by its trailer; its first bytes are those of a chunk, which
        // can pass for zlib, an ISO 9660 image or anything else, so it comes first.
        DmgReader.FORMAT,
        IsoReader.FORMAT,
        // An HFS+ volume's signature sits at byte 1024 after zeros that pass for an empty TAR.
        HfsReader.FORMAT,
        TAR,
        Layers.GZIP,
        // The facade reads every method it has a codec for, not only each format's own.
        ZipReader.FORMAT.withDefaultCodecs(Codecs.REGISTRY),
        Layers.XZ, Layers.ZSTD, Layers.LZIP, Layers.COMPRESS, Layers.LZOP, Layers.LZ4, Layers.SNAPPY, Layers.BZIP2,
        SevenZipReader.FORMAT.withDefaultCodecs(Codecs.REGISTRY),
        ArReader.FORMAT,
        CpioReader.FORMAT,
        RarReader.FORMAT,
        CabReader.FORMAT,
        SquashfsReader.FORMAT,
        WimReader.FORMAT,
        XarReader.FORMAT,
        RpmReader.FORMAT,
        // LHA's signature sits at byte 2 and is short, so it comes after every longer one; its
        // first two bytes can pass for a zlib header, so before zlib.
        LhaReader.FORMAT,
        Layers.ZLIB, Layers.LZMA, Layers.BROTLI,
    )
}

/** True when [header] starts with TAR's end-of-archive record: 512 bytes of zeros. */
private fun isZeroRecord(header: ByteArray): Boolean = header.size >= 512 && (0 until 512).all { header[it].toInt() == 0 }
