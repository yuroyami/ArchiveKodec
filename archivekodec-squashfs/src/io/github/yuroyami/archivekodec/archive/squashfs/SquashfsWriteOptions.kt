package io.github.yuroyami.archivekodec.archive.squashfs

import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmField
import kotlin.jvm.JvmStatic

/** The image settings; immutable. Build with `SquashfsWriteOptions { blockSize = 65536 }`. */
public class SquashfsWriteOptions private constructor(builder: Builder) {
    /** The compressor; [SquashfsWriter.Compression.GZIP] by default. */
    public val compression: SquashfsWriter.Compression = builder.compression

    /**
     * The compressor's encoder options, or null for `mksquashfs`'s defaults: `DeflateOptions`
     * (gzip, level 9), `LzmaOptions` (LZMA and xz; for xz its filters are the branch filters
     * to try on each block), `Lz4Options` (level 1; 3 and up are LZ4HC), `ZstdOptions` (level
     * 15), or `LevelOptions`. LZO takes none.
     */
    public val compressorOptions: CodecOptions? = builder.compressorOptions

    /** The data block size, a power of two from 4 KiB to 1 MiB; 128 KiB by default. */
    public val blockSize: Int = builder.blockSize

    /** The image time in the superblock, in seconds since 1970 (`-mkfs-time`); 0 by default. */
    public val modificationTime: Long = builder.modificationTime

    /** Pack small files and tails into fragment blocks; true by default (false is `-no-fragments`). */
    public val fragments: Boolean = builder.fragments

    /** Pack the tail of every file, not only of files smaller than a block (`-always-use-fragments`); false by default. */
    public val alwaysFragments: Boolean = builder.alwaysFragments

    /** Store a file that repeats an earlier one's content once (`-no-duplicates` turns this off); true by default. */
    public val deduplicate: Boolean = builder.deduplicate

    /** Write the export table that NFS needs (`-no-exports` turns this off); true by default. */
    public val exportTable: Boolean = builder.exportTable

    /** Store blocks of zeros as holes (`-no-sparse` turns this off); true by default. */
    public val sparse: Boolean = builder.sparse

    /** Compress the inode, directory, id, xattr and lookup tables (`-noI` turns this off); true by default. */
    public val compressMetadata: Boolean = builder.compressMetadata

    /** Compress data blocks (`-noD` turns this off); true by default. */
    public val compressData: Boolean = builder.compressData

    /** Compress fragment blocks (`-noF` turns this off); true by default. */
    public val compressFragments: Boolean = builder.compressFragments

    /** Pad the image with zeros to a multiple of 4 KiB, as `mksquashfs` does unless `-nopad`; true by default. */
    public val padding: Boolean = builder.padding

    /**
     * Refuse an entry whose metadata SquashFS cannot hold, instead of dropping it. [SquashfsWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    /** The codec registry where the compressor is looked up before the writer's own `METHODS`; null for those alone. */
    public val codecs: CodecRegistry? = builder.codecs

    init {
        require(blockSize in 4096..(1 shl 20) && blockSize and (blockSize - 1) == 0) {
            "SquashFS block size must be a power of two from 4 KiB to 1 MiB, not $blockSize"
        }
        require(modificationTime in 0..0xFFFFFFFFL) { "SquashFS image time must be within 0..4294967295 seconds, not $modificationTime" }
    }

    /** Mutable settings; [build] takes a snapshot. */
    public class Builder public constructor() {
        /** See [SquashfsWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [SquashfsWriteOptions.codecs]; initially null. */
        public var codecs: CodecRegistry? = null
        /** See [SquashfsWriteOptions.compression]. */
        public var compression: SquashfsWriter.Compression = SquashfsWriter.Compression.GZIP
        /** See [SquashfsWriteOptions.compressorOptions]. */
        public var compressorOptions: CodecOptions? = null
        /** See [SquashfsWriteOptions.blockSize]. */
        public var blockSize: Int = 131_072
        /** See [SquashfsWriteOptions.modificationTime]. */
        public var modificationTime: Long = 0
        /** See [SquashfsWriteOptions.fragments]. */
        public var fragments: Boolean = true
        /** See [SquashfsWriteOptions.alwaysFragments]. */
        public var alwaysFragments: Boolean = false
        /** See [SquashfsWriteOptions.deduplicate]. */
        public var deduplicate: Boolean = true
        /** See [SquashfsWriteOptions.exportTable]. */
        public var exportTable: Boolean = true
        /** See [SquashfsWriteOptions.sparse]. */
        public var sparse: Boolean = true
        /** See [SquashfsWriteOptions.compressMetadata]. */
        public var compressMetadata: Boolean = true
        /** See [SquashfsWriteOptions.compressData]. */
        public var compressData: Boolean = true
        /** See [SquashfsWriteOptions.compressFragments]. */
        public var compressFragments: Boolean = true
        /** See [SquashfsWriteOptions.padding]. */
        public var padding: Boolean = true

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException for a block size that is not a power of two from
         *   4 KiB to 1 MiB, or an image time outside 32 unsigned bits.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): SquashfsWriteOptions = SquashfsWriteOptions(this)
    }

    /** These settings with [configure] applied on top. */
    public fun copy(configure: Builder.() -> Unit): SquashfsWriteOptions = Builder().also {
        it.strict = strict
        it.codecs = codecs
        it.compression = compression
        it.compressorOptions = compressorOptions
        it.blockSize = blockSize
        it.modificationTime = modificationTime
        it.fragments = fragments
        it.alwaysFragments = alwaysFragments
        it.deduplicate = deduplicate
        it.exportTable = exportTable
        it.sparse = sparse
        it.compressMetadata = compressMetadata
        it.compressData = compressData
        it.compressFragments = compressFragments
        it.padding = padding
    }.apply(configure).build()

    override fun toString(): String = "SquashfsWriteOptions(strict=$strict, compression=$compression, options=$compressorOptions, blockSize=$blockSize, " +
        "modificationTime=$modificationTime, fragments=$fragments, alwaysFragments=$alwaysFragments, deduplicate=$deduplicate, " +
        "exportTable=$exportTable, sparse=$sparse, compressMetadata=$compressMetadata, compressData=$compressData, " +
        "compressFragments=$compressFragments, padding=$padding)"

    /** The defaults and builder-based construction. */
    public companion object {
        /** gzip at level 9, 128 KiB blocks, fragments, deduplication, the export table, padding. */
        @JvmField
        public val DEFAULT: SquashfsWriteOptions = Builder().build()

        /**
         * Configure settings, for example `SquashfsWriteOptions { compression = SquashfsWriter.Compression.XZ }`.
         * @throws IllegalArgumentException as [Builder.build] does.
         */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public operator fun invoke(configure: Builder.() -> Unit): SquashfsWriteOptions = Builder().apply(configure).build()
    }
}
