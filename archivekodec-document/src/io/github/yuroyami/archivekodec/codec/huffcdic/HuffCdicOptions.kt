package io.github.yuroyami.archivekodec.codec.huffcdic

import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Settings of [HuffCdic.encode]: how large a phrase dictionary it builds and how much of the book it
 * reads to choose the phrases.
 *
 * ```kotlin
 * HuffCdic.encode(textRecords)                                            // the defaults
 * HuffCdic.encode(textRecords, HuffCdicOptions { maxPhrases = 8192 })     // a smaller dictionary
 * ```
 *
 * The phrase search holds about 20 bytes per byte of the sample, so [sampleSize] bounds the memory
 * of an encode beyond the records and their output. Instances are immutable.
 */
public class HuffCdicOptions private constructor(builder: Builder) {
    /**
     * The most phrases the dictionary holds besides the 256 single bytes, which it always holds.
     * The encoder keeps only phrases that save more than they cost, so it often holds fewer.
     */
    public val maxPhrases: Int = builder.maxPhrases

    /** The longest phrase in bytes, 2 to 1024. */
    public val maxPhraseLength: Int = builder.maxPhraseLength

    /**
     * The bytes of the book the phrase search reads. A book larger than this is sampled: the
     * search reads the same share of the start of every record. Every record is then encoded whole.
     */
    public val sampleSize: Int = builder.sampleSize

    /**
     * Whether a phrase is stored as HUFF/CDIC data made of shorter phrases when that is smaller, as
     * the format allows. Off, every phrase is stored as its bytes.
     */
    public val compressPhrases: Boolean = builder.compressPhrases

    init {
        require(maxPhrases in 0..MAX_PHRASES) { "HUFF/CDIC max phrases must be 0 to $MAX_PHRASES, not $maxPhrases" }
        require(maxPhraseLength in 2..1024) { "HUFF/CDIC max phrase length must be 2 to 1024, not $maxPhraseLength" }
        require(sampleSize in 1..MAX_SAMPLE) { "HUFF/CDIC sample size must be 1 to $MAX_SAMPLE, not $sampleSize" }
    }

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [HuffCdicOptions.maxPhrases]; initially 32768. */
        public var maxPhrases: Int = 32768

        /** See [HuffCdicOptions.maxPhraseLength]; initially 64. */
        public var maxPhraseLength: Int = 64

        /** See [HuffCdicOptions.sampleSize]; initially 4 MiB. */
        public var sampleSize: Int = 4 shl 20

        /** See [HuffCdicOptions.compressPhrases]; initially true. */
        public var compressPhrases: Boolean = true

        internal constructor(source: HuffCdicOptions) : this() {
            maxPhrases = source.maxPhrases
            maxPhraseLength = source.maxPhraseLength
            sampleSize = source.sampleSize
            compressPhrases = source.compressPhrases
        }

        /**
         * The options as now configured.
         *
         * @throws IllegalArgumentException if a setting is out of its range.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): HuffCdicOptions = HuffCdicOptions(this)
    }

    /**
     * A copy with the changes [configure] makes.
     *
     * @throws IllegalArgumentException if a setting is out of its range.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): HuffCdicOptions = Builder(this).apply(configure).build()

    /** Compare every setting. */
    override fun equals(other: Any?): Boolean = other is HuffCdicOptions && maxPhrases == other.maxPhrases &&
        maxPhraseLength == other.maxPhraseLength && sampleSize == other.sampleSize && compressPhrases == other.compressPhrases

    /** Hash every setting. */
    override fun hashCode(): Int = listOf(maxPhrases, maxPhraseLength, sampleSize, compressPhrases).hashCode()

    /** Describe every setting. */
    override fun toString(): String = "HuffCdicOptions(maxPhrases=$maxPhrases, maxPhraseLength=$maxPhraseLength, " +
        "sampleSize=$sampleSize, compressPhrases=$compressPhrases)"

    /** The defaults and builder-based construction. */
    public companion object {
        /** Up to 32768 phrases of up to 64 bytes, chosen from the first 4 MiB of the book, compressed where smaller. */
        @JvmField public val DEFAULT: HuffCdicOptions = Builder().build()

        /**
         * Options configured by [configure].
         *
         * @throws IllegalArgumentException if a setting is out of its range.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): HuffCdicOptions = Builder().apply(configure).build()

        private const val MAX_PHRASES = 1 shl 20
        private const val MAX_SAMPLE = 1 shl 26
    }
}
