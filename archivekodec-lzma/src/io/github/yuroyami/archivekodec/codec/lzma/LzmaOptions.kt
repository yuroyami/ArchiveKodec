package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Settings of the LZMA, LZMA2, xz and lzip encoders: xz's presets. Create one with
 * `LzmaOptions { level = 9 }`.
 *
 * - [level] 6: `xz -6`, an 8 MiB dictionary, a binary-tree match finder and the optimal parser.
 *   Levels 0 to 3 use a hash chain and the fast parser (dictionaries 256 KiB to 4 MiB), 4 to 9
 *   the binary tree and the optimal parser (4 MiB to 64 MiB). The lzip encoder follows lzip's
 *   levels instead: from 1 up the optimal parser, with dictionaries of 1 MiB to 32 MiB.
 * - [extreme] false: `xz -e` searches longer for each level, for a little smaller output.
 * - [filters] none: for xz only, [XzFilter]s applied before LZMA2, at most three, as
 *   `xz --x86 --lzma2` or `xz --delta=dist=2 --lzma2`.
 * - [blockSize] 0: for xz only, `xz --block-size`: above 0, the input is cut into blocks of
 *   that many bytes, each decodable on its own. At 0, `compress` writes one block and a session
 *   blocks of 2 MiB.
 *
 * Without options, `compress` uses preset 6, as `xz` does, and a streaming session preset 3,
 * which bounds its memory near 20 MiB; pass `LzmaOptions()` to a session for preset 6.
 *
 * The dictionary is never larger than the input rounded up to a size the format can declare,
 * so a small input needs little memory to decode at any level. Encoding holds the input and,
 * for levels 4 to 9, 8 bytes per byte of the dictionary; a streaming session made with these
 * options holds its dictionary three times over as well.
 *
 * Instances are immutable.
 */
public class LzmaOptions private constructor(builder: Builder) : CodecOptions {
    /** The preset, 0 to 9, numbered as xz's. */
    public val level: Int = builder.level

    /** Whether to search as `xz --extreme` does. */
    public val extreme: Boolean = builder.extreme

    /** Filters before LZMA2 in xz blocks, in the order they apply when encoding; empty for none. */
    public val filters: List<XzFilter> = builder.filters.toList()

    /** The xz block size in bytes, or 0 for xz's default. */
    public val blockSize: Int = builder.blockSize

    init {
        require(level in LEVELS) { "LZMA level $level is outside $LEVELS" }
        require(filters.size <= 3) { "xz takes at most three filters before LZMA2, not ${filters.size}" }
        require(blockSize >= 0) { "block size must not be negative, not $blockSize" }
    }

    internal val preset: LzmaPreset get() = LzmaPreset.of(level, extreme)

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [LzmaOptions.level]; initially 6. */
        public var level: Int = 6

        /** See [LzmaOptions.extreme]; initially false. */
        public var extreme: Boolean = false

        /** See [LzmaOptions.filters]; initially empty. */
        public var filters: List<XzFilter> = emptyList()

        /** See [LzmaOptions.blockSize]; initially 0. */
        public var blockSize: Int = 0

        internal constructor(source: LzmaOptions) : this() {
            level = source.level
            extreme = source.extreme
            filters = source.filters
            blockSize = source.blockSize
        }

        /** Snapshot the settings. */
        public fun build(): LzmaOptions = LzmaOptions(this)
    }

    /** Copy these settings and apply [configure]. */
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): LzmaOptions = Builder(this).apply(configure).build()

    /** Compare every setting. */
    override fun equals(other: Any?): Boolean = other is LzmaOptions && level == other.level && extreme == other.extreme &&
        filters == other.filters && blockSize == other.blockSize

    /** Hash every setting. */
    override fun hashCode(): Int = ((level * 2 + if (extreme) 1 else 0) * 31 + filters.hashCode()) * 31 + blockSize

    /** Describe every setting. */
    override fun toString(): String = "LzmaOptions(level=$level, extreme=$extreme, filters=$filters, blockSize=$blockSize)"

    /** Defaults and builder-based construction. */
    public companion object {
        /** The levels [level] takes. */
        @JvmField public val LEVELS: IntRange = 0..9

        /** Level 6, not extreme. */
        @JvmField public val DEFAULT: LzmaOptions = Builder().build()

        /** Build options, for example `LzmaOptions { level = 9; extreme = true }`. */
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): LzmaOptions = Builder().apply(configure).build()
    }
}
