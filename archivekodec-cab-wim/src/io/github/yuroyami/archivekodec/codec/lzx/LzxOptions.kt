package io.github.yuroyami.archivekodec.codec.lzx

import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * LZX encoder settings: wimlib's compression [level], the [windowBits] of the window and whether
 * x86 `E8` call operands are translated. The default is level 50, a 2 MiB window and no
 * translation, which is what `Codecs.LZX` decodes. A stream of another window decodes only with
 * that window, through `CabWimCodecs.lzxDecoder(windowBits)`. Instances are immutable.
 */
public class LzxOptions private constructor(builder: Builder) : CodecOptions {
    /**
     * The compression level, 1 to 100 as wimlib numbers them: up to 34 a lazy parse, above a
     * near-optimal one, each searching deeper as the level rises.
     */
    public val level: Int = builder.level

    /** The window is 2^windowBits bytes, 15 to 21; matches reach at most that far back. */
    public val windowBits: Int = builder.windowBits

    /**
     * Translate the relative operands of x86 `E8` calls into absolute ones before compressing, as
     * cabinets of executables do (the stream's header records it, with a translation size of
     * 12,000,000); decoders undo it.
     */
    public val e8Translation: Boolean = builder.e8Translation

    init {
        require(level in 1..100) { "LZX levels are 1 to 100, not $level" }
        require(windowBits in 15..21) { "LZX windows are 2^15 to 2^21 bytes, not 2^$windowBits" }
    }

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [LzxOptions.level]; initially 50. */
        public var level: Int = 50

        /** See [LzxOptions.windowBits]; initially 21. */
        public var windowBits: Int = 21

        /** See [LzxOptions.e8Translation]; initially false. */
        public var e8Translation: Boolean = false

        internal constructor(source: LzxOptions) : this() {
            level = source.level
            windowBits = source.windowBits
            e8Translation = source.e8Translation
        }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): LzxOptions = LzxOptions(this)
    }

    /**
     * Copy these settings and apply [configure].
     * @throws IllegalArgumentException if a setting is out of range.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): LzxOptions = Builder(this).apply(configure).build()

    /** Compare every setting. */
    override fun equals(other: Any?): Boolean = other is LzxOptions && level == other.level &&
        windowBits == other.windowBits && e8Translation == other.e8Translation

    /** Hash every setting. */
    override fun hashCode(): Int = (level * 31 + windowBits) * 31 + e8Translation.hashCode()

    /** Describe every setting. */
    override fun toString(): String = "LzxOptions(level=$level, windowBits=$windowBits, e8Translation=$e8Translation)"

    /** Presets and builder-based construction. */
    public companion object {
        /** Level 50, a 2 MiB window, no E8 translation. */
        @JvmField public val DEFAULT: LzxOptions = Builder().build()

        /**
         * Build options, for example `LzxOptions { level = 100; windowBits = 16 }`.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): LzxOptions = Builder().apply(configure).build()
    }
}
