package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.ArchiveException
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.archive.ar.ArReader
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.archive.rar.RarReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.ArchiveFormatException
import kotlin.jvm.JvmField
import kotlin.jvm.JvmStatic
import kotlin.jvm.JvmSynthetic

/**
 * Immutable ordered format descriptors. Start with [DEFAULT], or with [EMPTY] and [of] for a fixed
 * set, and derive a new registry with [with] or [plus]. New or replaced descriptors run first;
 * other descriptors retain their order. This makes a detector at an arbitrary offset able to
 * override a short built-in signature. Probe failures propagate and never trigger a fallback.
 *
 * Order is precedence: the first descriptor that matches wins. [DEFAULT] lists the built-in
 * formats in [Magic]'s order, ISO 9660 first and TAR second, because their headers can hold
 * the shorter signatures of other formats.
 *
 * Header probes share one read of up to 512 bytes. Custom probes receive the complete source
 * and should bounds-check their reads. Registries own no resources and do not modify the source.
 * Callbacks are shared and retain their own thread-safety rules; registry mutation is never
 * global. A registry of some formats runs only their probes: a TAR-only registry never looks
 * for a ZIP directory.
 */
public class FormatRegistry private constructor(private val specs: List<FormatSpec>) {
    /** Independent snapshot of descriptors in detection order. */
    public val formats: List<FormatSpec> get() = specs.toMutableList()

    /** Return a registry that tries [spec] first, replacing any descriptor with the same id. */
    public fun with(spec: FormatSpec): FormatRegistry = FormatRegistry(listOf(spec) + specs.filter { it.id != spec.id })

    /**
     * Return a registry that tries every descriptor of [other] first, in its order, then the
     * descriptors of this one that [other] does not replace.
     */
    public operator fun plus(other: FormatRegistry): FormatRegistry {
        if (other.specs.isEmpty()) return this
        val ids = other.specs.mapTo(HashSet()) { it.id }
        return FormatRegistry(other.specs + specs.filter { it.id !in ids })
    }

    /** Find a descriptor by canonical identifier, or null if unregistered. */
    public fun byId(id: ArchiveFormat): FormatSpec? = specs.firstOrNull { it.id == id }

    /** Case-insensitive ASCII identifier lookup; unknown or invalid names return null. */
    public fun byName(id: String): FormatSpec? =
        if (id.any { it.code > 127 }) null else specs.firstOrNull { it.id.id == id.lowercase() }

    /**
     * Return the first descriptor whose probe matches, or null when unrecognized. Does not
     * open, close or decode the source, and does not run [FormatSpec.fallback] probes such as
     * the ZIP footer search; [detect] does. Built-in compression descriptors may match without
     * an available container reader.
     * @throws ArchiveException if a probe or source operation fails, including an invalid source size or read count.
     */
    @Throws(ArchiveException::class)
    public fun sniff(source: RandomAccessSource): FormatSpec? {
        var header: ByteArray? = null
        val read = { header ?: readHeader(source).also { header = it } }
        return specs.firstOrNull { it.matches(read, source) }
    }

    /**
     * [sniff], then each descriptor's [FormatSpec.fallback] probe in order. This is the
     * detection [io.github.yuroyami.archivekodec.ArchiveKodec.open] uses.
     * @throws ArchiveException if a probe or source operation fails.
     */
    @Throws(ArchiveException::class)
    public fun detect(source: RandomAccessSource): FormatSpec? =
        sniff(source) ?: specs.firstOrNull { it.fallback?.matches(source) == true }

    override fun toString(): String = "FormatRegistry(${specs.joinToString { it.id.id }})"

    /** Default detection rules and registered reader factories. */
    public companion object {
        /** No formats. Build a registry for a fixed set of formats from here, or use [of]. */
        @JvmField
        public val EMPTY: FormatRegistry = FormatRegistry(emptyList())

        /** A registry of [specs] in this order; a later descriptor with the same id as an earlier one is dropped. */
        @JvmStatic
        public fun of(vararg specs: FormatSpec): FormatRegistry = FormatRegistry(specs.distinctBy { it.id })

        /**
         * Built-in header rules; TAR, ZIP, ar, cpio, 7z, RAR, ISO 9660, CAB, WIM and SquashFS
         * readers, with ZIP's footer search as a fallback; and the compression layers that
         * [io.github.yuroyami.archivekodec.ArchiveKodec.open] removes, one at most: gzip, bzip2,
         * xz, lzip, Unix compress, lzop, zstd, LZ4 and framed Snappy. A zlib stream is detected
         * but not opened. LZMA and BROTLI never sniff automatically, but can be replaced and
         * selected explicitly by id.
         */
        @JvmField
        public val DEFAULT: FormatRegistry = of(
            IsoReader.FORMAT,
            TarReader.FORMAT,
            Layers.GZIP,
            ZipReader.FORMAT.let { zip ->
                // The facade reads every method it has a codec for, not only ZIP's own.
                FormatSpec.byHeader(ArchiveFormat.ZIP, ZipReader.HEADER) { source, options ->
                    ZipReader(source, if (options.codecs == null) options.copy { codecs = CodecRegistry.DEFAULT } else options)
                }.withFallback(zip.fallback!!)
            },
            Layers.XZ, Layers.ZSTD, Layers.LZIP, Layers.COMPRESS, Layers.LZOP, Layers.LZ4, Layers.SNAPPY, Layers.BZIP2,
            SevenZipReader.FORMAT,
            ArReader.FORMAT,
            CpioReader.FORMAT,
            RarReader.FORMAT,
            CabReader.FORMAT,
            SquashfsReader.FORMAT,
            WimReader.FORMAT,
            Layers.ZLIB, Layers.LZMA, Layers.BROTLI,
        )

        /** The first 512 bytes of [source], or all of it when shorter. */
        @JvmSynthetic
        internal fun readHeader(source: RandomAccessSource): ByteArray {
            val size = source.size
            if (size < 0) throw ArchiveFormatException("negative source size $size", 0)
            if (size == 0L) return ByteArray(0)
            return source.readFully(0, minOf(size, 512L).toInt())
        }
    }
}
