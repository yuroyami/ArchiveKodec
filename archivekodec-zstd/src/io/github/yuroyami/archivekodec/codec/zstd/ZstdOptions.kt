package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Settings of the zstd encoder: zstd's levels. Create one with `ZstdOptions { level = 19 }`.
 *
 * - [level] 3: `zstd -3`. Levels -7 to -1 are `zstd --fast=7` to `--fast=1`: a hash table, the
 *   literals stored raw, faster and larger the lower they go. 1 to 4 use one or two hash
 *   tables, 5 to 12 a hash chain with up to two steps of lazy matching, 13 to 15 a binary tree,
 *   and 16 to 22 the binary tree with an optimal parser. Each level picks its window and table
 *   sizes from the input's size, as `zstd -N` does; 0 means 3.
 *
 * - [longDistance] false: `zstd --long`, long-distance matching over a window of 128 MiB.
 *
 * - [dictionary] null: `zstd -D`, a [ZstdDictionary] the frames may refer back to.
 *
 * Without [longDistance] the window never passes 8 MiB, the most RFC 8878 asks a decoder to
 * support, so levels 20 to 22 differ from 19 only for inputs larger than that. Encoding holds the
 * input and the level's tables: a few MiB at most up to level 19.
 *
 * Instances are immutable.
 */
public class ZstdOptions private constructor(builder: Builder) : CodecOptions {
    /** The level, -7 to 22, numbered as zstd's. */
    public val level: Int = builder.level

    /**
     * Long-distance matching, as `zstd --long` (`--long=27`): the window grows to 128 MiB (or the
     * input's size, when smaller) and matches of 64 bytes or more are found anywhere in it, which
     * pays on large inputs with distant repeats. A frame whose window passes 8 MiB decodes only
     * where the decoder allows that window: `zstd -d` does up to 128 MiB, and ArchiveKodec's
     * streaming decoder does while `ArchiveLimits.maxDecoderMemory` (256 MiB by default) is at
     * least the window.
     */
    public val longDistance: Boolean = builder.longDistance

    /**
     * A dictionary, as `zstd -D dict`: its content primes the match finder, and a formatted
     * dictionary's entropy tables and repeat offsets start the frame, which names its ID. Decode
     * the frames with `ZstdCodecs.decoder(dictionary)` or `zstd -d -D dict`. Small inputs of the
     * kind the dictionary was trained on gain the most.
     */
    public val dictionary: ZstdDictionary? = builder.dictionary

    init {
        require(level in LEVELS) { "zstd level $level is outside $LEVELS" }
    }

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [ZstdOptions.level]; initially 3. */
        public var level: Int = DEFAULT_LEVEL

        /** See [ZstdOptions.longDistance]; initially false. */
        public var longDistance: Boolean = false

        /** See [ZstdOptions.dictionary]; initially null. */
        public var dictionary: ZstdDictionary? = null

        internal constructor(source: ZstdOptions) : this() {
            level = source.level
            longDistance = source.longDistance
            dictionary = source.dictionary
        }

        /** Snapshot the settings. */
        public fun build(): ZstdOptions = ZstdOptions(this)
    }

    /** Copy these settings and apply [configure]. */
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): ZstdOptions = Builder(this).apply(configure).build()

    /** Compare every setting. */
    override fun equals(other: Any?): Boolean =
        other is ZstdOptions && level == other.level && longDistance == other.longDistance && dictionary == other.dictionary

    /** Hash every setting. */
    override fun hashCode(): Int = 31 * level + (if (longDistance) 1 else 0) + 961 * (dictionary?.hashCode() ?: 0)

    /** Describe every setting. */
    override fun toString(): String =
        "ZstdOptions(level=$level, longDistance=$longDistance" + (dictionary?.let { ", dictionary=$it" } ?: "") + ")"

    /** Defaults and builder-based construction. */
    public companion object {
        internal const val DEFAULT_LEVEL = 3

        /** The levels [level] takes. */
        @JvmField public val LEVELS: IntRange = -7..22

        /** Level 3. */
        @JvmField public val DEFAULT: ZstdOptions = Builder().build()

        /** Build options, for example `ZstdOptions { level = 19 }`. */
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): ZstdOptions = Builder().apply(configure).build()
    }
}
