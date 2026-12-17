package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** How the DEFLATE encoder searches for matches, as zlib's strategies. */
public enum class DeflateStrategy {
    /** Normal LZ77 matching. */
    DEFAULT,

    /** For data such as filtered images: drop matches of five bytes or fewer, so short random runs stay literals. */
    FILTERED,

    /** No matches: Huffman-code literals only. */
    HUFFMAN_ONLY,

    /** Only matches at distance one, which suits run-length data such as PNG rows. */
    RLE,

    /** Never write dynamic Huffman blocks: fixed codes, or stored where smaller. */
    FIXED,
}

/**
 * DEFLATE encoder settings, used by [Deflate.encode], zlib and gzip. Create one with
 * `DeflateOptions { level = 9 }`. Defaults:
 *
 * - [level] 6: lazy matching with zlib's level-6 search depth.
 * - [strategy] [DeflateStrategy.DEFAULT].
 * - [windowBits] 15: a 32 KiB window.
 * - [dictionary] null.
 * - [usePlatformDeflater] false: the pure-Kotlin encoder only.
 * - [iterations] 0: no Zopfli.
 *
 * Levels 0 to 9 follow zlib's table: 0 stores, 1 to 3 match greedily with a short search, and
 * 4 to 9 match lazily, searching deeper as the level rises. Levels 10 to 12 are libdeflate's
 * near-optimal parser, slower and smaller. Instances are immutable.
 */
public class DeflateOptions private constructor(builder: Builder) : CodecOptions {
    /**
     * 0 (store only) to 12. 1 to 9 are zlib's levels; 10 to 12 are libdeflate's near-optimal
     * parser with 2, 4 and 10 optimization passes, for output close to `libdeflate-gzip -10` to `-12`.
     */
    public val level: Int = builder.level

    /** Match search strategy. */
    public val strategy: DeflateStrategy = builder.strategy

    /** Base-2 logarithm of the window, 9 to 15; matches reach at most 2^[windowBits] bytes back. */
    public val windowBits: Int = builder.windowBits

    private val storedDictionary: ByteArray? = builder.dictionary?.copyOf()

    /**
     * Preset dictionary that primes the window, so the first bytes can match it. Only zlib
     * can carry one (RFC 1950's FDICT); the decoder must supply the same bytes. Copied on access.
     */
    public val dictionary: ByteArray? get() = storedDictionary?.copyOf()

    internal val dictionaryBytes: ByteArray? get() = storedDictionary

    /**
     * When true, the JVM and Android encode with `java.util.zip.Deflater`, which runs the
     * platform's native zlib and is faster. Its output differs from the pure encoder's, and any
     * DEFLATE decoder reads both. Other platforms, a [dictionary], a [windowBits] below 15 and the
     * strategies [DeflateStrategy.RLE] and [DeflateStrategy.FIXED] use the pure encoder, and so do levels 10 to 12 and
     * Zopfli ([iterations] above 0).
     */
    public val usePlatformDeflater: Boolean = builder.usePlatformDeflater

    /**
     * Zopfli iterations: 0 (the default) is off; above 0 the input is encoded by the Zopfli
     * algorithm with that many squeeze iterations per block (Zopfli's own default is 15), which
     * replaces [level]. The smallest output and by far the slowest encoder. Needs
     * [DeflateStrategy.DEFAULT]; the platform deflater is never used.
     */
    public val iterations: Int = builder.iterations

    init {
        require(level in 0..12) { "DEFLATE level must be in 0..12, not $level" }
        require(windowBits in 9..15) { "DEFLATE windowBits must be in 9..15, not $windowBits" }
        require(iterations in 0..MAX_ITERATIONS) { "DEFLATE iterations must be in 0..$MAX_ITERATIONS, not $iterations" }
        require(strategy == DeflateStrategy.DEFAULT || (level <= 9 && iterations == 0)) {
            "DEFLATE strategy $strategy needs a level of 9 or less and no Zopfli iterations"
        }
    }

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [DeflateOptions.level]; initially 6. */
        public var level: Int = 6

        /** See [DeflateOptions.strategy]; initially [DeflateStrategy.DEFAULT]. */
        public var strategy: DeflateStrategy = DeflateStrategy.DEFAULT

        /** See [DeflateOptions.windowBits]; initially 15. */
        public var windowBits: Int = 15

        /** See [DeflateOptions.dictionary]; initially null. Copied by [build]. */
        public var dictionary: ByteArray? = null

        /** See [DeflateOptions.usePlatformDeflater]; initially false. */
        public var usePlatformDeflater: Boolean = false

        /** See [DeflateOptions.iterations]; initially 0. */
        public var iterations: Int = 0

        internal constructor(source: DeflateOptions) : this() {
            level = source.level
            strategy = source.strategy
            windowBits = source.windowBits
            dictionary = source.storedDictionary
            usePlatformDeflater = source.usePlatformDeflater
            iterations = source.iterations
        }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException if [level], [windowBits] or [iterations] is out of range, or a
         *   strategy other than [DeflateStrategy.DEFAULT] is combined with level 10 to 12 or iterations.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): DeflateOptions = DeflateOptions(this)
    }

    /**
     * Copy these settings and apply [configure].
     * @throws IllegalArgumentException if a resulting setting is out of range.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): DeflateOptions = Builder(this).apply(configure).build()

    /** Compare every setting, dictionaries by content. */
    override fun equals(other: Any?): Boolean = other is DeflateOptions && level == other.level &&
        strategy == other.strategy && windowBits == other.windowBits && usePlatformDeflater == other.usePlatformDeflater &&
        iterations == other.iterations &&
        (storedDictionary?.contentEquals(other.storedDictionary) ?: (other.storedDictionary == null))

    /** Hash every setting. */
    override fun hashCode(): Int =
        ((((level * 31 + strategy.hashCode()) * 31 + windowBits) * 31 + (storedDictionary?.contentHashCode() ?: 0)) * 31 +
            usePlatformDeflater.hashCode()) * 31 + iterations

    /** Describe the settings, with the dictionary's size rather than its bytes. */
    override fun toString(): String =
        "DeflateOptions(level=$level, strategy=$strategy, windowBits=$windowBits, dictionary=${storedDictionary?.let { "${it.size} B" }}, " +
            "usePlatformDeflater=$usePlatformDeflater, iterations=$iterations)"

    /** Defaults and builder-based construction. */
    public companion object {
        /** The largest [iterations] accepted. */
        public const val MAX_ITERATIONS: Int = 1_000_000

        /** Level 6, the default strategy, a 32 KiB window and no dictionary. */
        @JvmField public val DEFAULT: DeflateOptions = Builder().build()

        /**
         * Build options, for example `DeflateOptions { level = 1 }`.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): DeflateOptions = Builder().apply(configure).build()
    }
}
