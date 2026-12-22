package io.github.yuroyami.archivekodec.codec.packbits

import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** What the length byte 128 means. Every other length byte means the same in both. */
public enum class PackBitsVariant {
    /** Apple PackBits, as TIFF compression 32773 uses it: 128 does nothing. */
    PACKBITS,

    /** PDF's `RunLengthDecode` filter (ISO 32000-1, 7.4.5): 128 ends the data. */
    PDF_RUN_LENGTH,
}

/**
 * PackBits settings for [PackBits]. The default is TIFF's PackBits. Data decodes with the settings
 * that encoded it. Instances are immutable.
 */
public class PackBitsOptions private constructor(builder: Builder) : CodecOptions {
    /** Which meaning the length byte 128 has. */
    public val variant: PackBitsVariant = builder.variant

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [PackBitsOptions.variant]; initially [PackBitsVariant.PACKBITS]. */
        public var variant: PackBitsVariant = PackBitsVariant.PACKBITS

        internal constructor(source: PackBitsOptions) : this() {
            variant = source.variant
        }

        /** Snapshot the settings. */
        public fun build(): PackBitsOptions = PackBitsOptions(this)
    }

    /** Copy these settings and apply [configure]. */
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): PackBitsOptions = Builder(this).apply(configure).build()

    /** Compare every setting. */
    override fun equals(other: Any?): Boolean = other is PackBitsOptions && variant == other.variant

    /** Hash every setting. */
    override fun hashCode(): Int = variant.hashCode()

    /** Describe every setting. */
    override fun toString(): String = "PackBitsOptions(variant=$variant)"

    /** Presets and builder-based construction. */
    public companion object {
        /** TIFF's PackBits. */
        @JvmField public val DEFAULT: PackBitsOptions = Builder().build()

        /** PDF's `RunLengthDecode`. */
        @JvmField public val PDF_RUN_LENGTH: PackBitsOptions = PackBitsOptions { variant = PackBitsVariant.PDF_RUN_LENGTH }

        /** Build options, for example `PackBitsOptions { variant = PackBitsVariant.PDF_RUN_LENGTH }`. */
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): PackBitsOptions = Builder().apply(configure).build()
    }
}
