package io.github.yuroyami.archivekodec.codec.ppmd

import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** How PPMd var.I renews its model when the memory fills: start over, cut off old contexts, or freeze it. */
public enum class PpmdRestore {
    /** Clear the model and start again (7-Zip's levels 1 to 6). */
    RESTART,

    /** Drop the least used contexts and keep the rest (7-Zip's levels 7 to 9). */
    CUT_OFF,

    /**
     * Stop growing the model and keep coding with the contexts it has (ZIP's restore method 2).
     * 7-Zip's builds neither write nor read it (they leave out `PPMD8_FREEZE_SUPPORT`), so only
     * decoders that implement it, as ArchiveKodec does, read such streams. It suits inputs whose
     * statistics do not change once the model is full.
     */
    FREEZE,
}

/**
 * Settings of the PPMd encoders, after 7-Zip's levels. Create one with `PpmdOptions { level = 9 }`.
 *
 * For ZIP's PPMd (var.I), [level] N is 7-Zip's `-mx=N`: model order 3 + N, 2^(N - 1) MiB of
 * model memory, and [PpmdRestore.CUT_OFF] from level 7. For 7z's PPMd (var.H) it is orders 4, 4,
 * 5, 5, 6, 8, 16, 24 and 32 and 2^(N - 1) MiB as well. Like 7-Zip, both shrink the memory for
 * inputs under a sixteenth of it, which changes nothing but the memory the decoder needs.
 *
 * [order], [memoryMiB] and [restore], when set, replace the level's choice; memory then is not
 * shrunk. ZIP's PPMd takes orders 2 to 16, 7z's 2 to 64. The encoder and the decoder both hold
 * the model's memory.
 *
 * Instances are immutable.
 */
public class PpmdOptions private constructor(builder: Builder) : CodecOptions {
    /** The level, 1 to 9, numbered as 7-Zip's. */
    public val level: Int = builder.level

    /** The model order, or null for the level's. */
    public val order: Int? = builder.order

    /** The model memory in MiB, 1 to 256, or null for the level's. */
    public val memoryMiB: Int? = builder.memoryMiB

    /** The var.I restore method, or null for the level's. 7z's var.H has none. */
    public val restore: PpmdRestore? = builder.restore

    init {
        require(level in LEVELS) { "PPMd level $level is outside $LEVELS" }
        order?.let { require(it in 2..64) { "PPMd order $it is outside 2..64" } }
        memoryMiB?.let { require(it in 1..256) { "PPMd memory $it MiB is outside 1..256" } }
    }

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [PpmdOptions.level]; initially 5. */
        public var level: Int = DEFAULT_LEVEL

        /** See [PpmdOptions.order]; initially null. */
        public var order: Int? = null

        /** See [PpmdOptions.memoryMiB]; initially null. */
        public var memoryMiB: Int? = null

        /** See [PpmdOptions.restore]; initially null. */
        public var restore: PpmdRestore? = null

        internal constructor(source: PpmdOptions) : this() {
            level = source.level
            order = source.order
            memoryMiB = source.memoryMiB
            restore = source.restore
        }

        /** Snapshot the settings. */
        public fun build(): PpmdOptions = PpmdOptions(this)
    }

    /** Copy these settings and apply [configure]. */
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): PpmdOptions = Builder(this).apply(configure).build()

    /** ZIP's order for this level. */
    internal val zipOrder: Int get() = order ?: (3 + level)

    /** ZIP's restore method for this level. */
    internal val zipRestore: Int
        get() = when (restore ?: if (level >= 7) PpmdRestore.CUT_OFF else PpmdRestore.RESTART) {
            PpmdRestore.RESTART -> Ppmd8.RESTORE_RESTART
            PpmdRestore.CUT_OFF -> Ppmd8.RESTORE_CUT_OFF
            PpmdRestore.FREEZE -> Ppmd8.RESTORE_FREEZE
        }

    /** ZIP's memory in MiB for an input of [size] bytes: the smallest power of two of at least 16 times it, at most the level's. */
    internal fun zipMemoryMiB(size: Long): Int {
        memoryMiB?.let { return it }
        val cap = 1 shl (level - 1)
        var m = 1
        while (m < cap && size > (m.toLong() shl 20) / 16) m = m shl 1
        return m
    }

    /** 7z's order for this level. */
    internal val sevenZipOrder: Int get() = order ?: SEVEN_ZIP_ORDERS[level - 1]

    /** 7z's memory in bytes for an input of [size] bytes: the smallest 2^i, i from 16, of at least 16 times it, at most the level's. */
    internal fun sevenZipMemory(size: Long): Int {
        memoryMiB?.let { return it shl 20 }
        val cap = 1 shl (19 + level)
        var m = 1 shl 16
        while (m < cap && size > m.toLong() / 16) m = m shl 1
        return m
    }

    /** Compare every setting. */
    override fun equals(other: Any?): Boolean = other is PpmdOptions && level == other.level &&
        order == other.order && memoryMiB == other.memoryMiB && restore == other.restore

    /** Hash every setting. */
    override fun hashCode(): Int = ((level * 31 + (order ?: 0)) * 31 + (memoryMiB ?: 0)) * 31 + (restore?.ordinal ?: -1)

    /** Describe every setting. */
    override fun toString(): String = "PpmdOptions(level=$level, order=$order, memoryMiB=$memoryMiB, restore=$restore)"

    /** Defaults and builder-based construction. */
    public companion object {
        internal const val DEFAULT_LEVEL = 5
        private val SEVEN_ZIP_ORDERS = intArrayOf(4, 4, 5, 5, 6, 8, 16, 24, 32)

        /** The levels [level] takes. */
        @JvmField public val LEVELS: IntRange = 1..9

        /** Level 5. */
        @JvmField public val DEFAULT: PpmdOptions = Builder().build()

        /** Build options, for example `PpmdOptions { level = 9 }`. */
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): PpmdOptions = Builder().apply(configure).build()
    }
}
