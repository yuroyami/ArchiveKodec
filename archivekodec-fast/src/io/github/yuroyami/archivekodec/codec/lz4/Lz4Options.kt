package io.github.yuroyami.archivekodec.codec.lz4

import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** LZ4 frame block size: the most uncompressed bytes one block holds. */
public enum class Lz4BlockSize(
    /** The frame descriptor's block-size code (BD bits 4 to 6). */
    public val code: Int,
    /** Block size in bytes. */
    public val bytes: Int,
) {
    /** 64 KiB. */
    KB_64(4, 64 * 1024),

    /** 256 KiB. */
    KB_256(5, 256 * 1024),

    /** 1 MiB. */
    MB_1(6, 1024 * 1024),

    /** 4 MiB. */
    MB_4(7, 4 * 1024 * 1024),
}

/**
 * LZ4 frame settings for [Lz4.frameCompress]. Create one with
 * `Lz4Options { contentChecksum = true }`. Defaults reproduce the plain frame:
 *
 * - [blockSize] [Lz4BlockSize.MB_4].
 * - [blockChecksum] false: no xxHash32 after each block.
 * - [contentChecksum] false: no xxHash32 of the whole content.
 * - [contentSize] false: no 64-bit content size in the header.
 * - [linkedBlocks] false: each block is independent. Linked blocks may match into the
 *   previous 64 KiB of earlier blocks, which compresses small blocks better.
 * - [level] 1: the fast parser of `lz4 -1`. Levels 3 to 12 are LZ4HC's, as `lz4 -3` to `lz4 -12`.
 * - [dictionary] null: `lz4 -D`, an [Lz4Dictionary] the blocks may match into.
 *
 * Instances are immutable.
 */
public class Lz4Options private constructor(builder: Builder) : CodecOptions {
    /** Maximum block size. */
    public val blockSize: Lz4BlockSize = builder.blockSize

    /** Whether each block is followed by its xxHash32. */
    public val blockChecksum: Boolean = builder.blockChecksum

    /** Whether the frame ends with the xxHash32 of its content. */
    public val contentChecksum: Boolean = builder.contentChecksum

    /** Whether the header records the content size. */
    public val contentSize: Boolean = builder.contentSize

    /** Whether blocks may refer to data in the blocks before them. */
    public val linkedBlocks: Boolean = builder.linkedBlocks

    /**
     * The level, 1 to 12, numbered as the `lz4` tool's: 1 and 2 are the fast parser, 3 to 9
     * search a hash chain of 4 to 256 candidates per position, and 10 to 12 add an optimal
     * parser. Higher levels give smaller output and take longer; decoding speed is the same.
     */
    public val level: Int = builder.level

    /**
     * A dictionary, as `lz4 -D dict`: every block may match into its content as if it came just
     * before the frame (independent blocks each start from it; linked blocks see it before the
     * first block). A dictionary with an ID has the frame record it. Decode the frames with
     * `FastCodecs.lz4Decoder(dictionary)` or `lz4 -d -D dict`. Small inputs like the dictionary
     * gain the most.
     */
    public val dictionary: Lz4Dictionary? = builder.dictionary

    init {
        require(level in LEVELS) { "LZ4 level $level is outside $LEVELS" }
    }

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [Lz4Options.blockSize]; initially [Lz4BlockSize.MB_4]. */
        public var blockSize: Lz4BlockSize = Lz4BlockSize.MB_4

        /** See [Lz4Options.blockChecksum]; initially false. */
        public var blockChecksum: Boolean = false

        /** See [Lz4Options.contentChecksum]; initially false. */
        public var contentChecksum: Boolean = false

        /** See [Lz4Options.contentSize]; initially false. */
        public var contentSize: Boolean = false

        /** See [Lz4Options.linkedBlocks]; initially false. */
        public var linkedBlocks: Boolean = false

        /** See [Lz4Options.level]; initially 1. */
        public var level: Int = 1

        /** See [Lz4Options.dictionary]; initially null. */
        public var dictionary: Lz4Dictionary? = null

        internal constructor(source: Lz4Options) : this() {
            blockSize = source.blockSize
            blockChecksum = source.blockChecksum
            contentChecksum = source.contentChecksum
            contentSize = source.contentSize
            linkedBlocks = source.linkedBlocks
            level = source.level
            dictionary = source.dictionary
        }

        /** Snapshot the settings. */
        public fun build(): Lz4Options = Lz4Options(this)
    }

    /** Copy these settings and apply [configure]. */
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): Lz4Options = Builder(this).apply(configure).build()

    /** Compare every setting. */
    override fun equals(other: Any?): Boolean = other is Lz4Options && blockSize == other.blockSize &&
        blockChecksum == other.blockChecksum && contentChecksum == other.contentChecksum &&
        contentSize == other.contentSize && linkedBlocks == other.linkedBlocks && level == other.level &&
        dictionary == other.dictionary

    /** Hash every setting. */
    override fun hashCode(): Int = listOf(blockSize, blockChecksum, contentChecksum, contentSize, linkedBlocks, level).hashCode() +
        31 * (dictionary?.hashCode() ?: 0)

    /** Describe every setting. */
    override fun toString(): String = "Lz4Options(blockSize=$blockSize, blockChecksum=$blockChecksum, " +
        "contentChecksum=$contentChecksum, contentSize=$contentSize, linkedBlocks=$linkedBlocks, level=$level" +
        (dictionary?.let { ", dictionary=$it" } ?: "") + ")"

    /** Defaults and builder-based construction. */
    public companion object {
        /** The levels [level] takes. */
        @JvmField public val LEVELS: IntRange = 1..12

        /** 4 MiB independent blocks without checksums or content size, at level 1. */
        @JvmField public val DEFAULT: Lz4Options = Builder().build()

        /** Build options, for example `Lz4Options { blockSize = Lz4BlockSize.KB_64 }`. */
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): Lz4Options = Builder().apply(configure).build()
    }
}
