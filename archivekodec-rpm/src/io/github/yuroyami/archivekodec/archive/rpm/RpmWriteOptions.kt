package io.github.yuroyami.archivekodec.archive.rpm

import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.CodecId
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** The writer's settings: the payload's compression and its level. */
public class RpmWriteOptions private constructor(builder: Builder) {
    /** The payload compression: [CodecId.GZIP] (the default), [CodecId.BZIP2], [CodecId.XZ], [CodecId.ZSTD] or [CodecId.STORE]. */
    public val compression: CodecId = builder.compression

    /** The level, or null for rpmbuild's: 9 for gzip and bzip2, 6 for xz, 19 for zstd. */
    public val level: Int? = builder.level

    /**
     * Refuse an entry whose metadata RPM cannot hold, instead of dropping it. [RpmWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    /** The codec registry where the payload's encoder is looked up before the writer's own; null for those alone. */
    public val codecs: CodecRegistry? = builder.codecs

    init {
        require(compression in RpmWriter.COMPRESSORS) { "RPM compresses the payload with ${RpmWriter.COMPRESSORS.keys.joinToString { it.name }}, not ${compression.name}" }
        require(level == null || compression != CodecId.STORE) { "RPM: a stored payload has no level" }
    }

    /** Mutable settings for [RpmWriteOptions]. */
    public class Builder public constructor() {
        /** See [RpmWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [RpmWriteOptions.codecs]; initially null. */
        public var codecs: CodecRegistry? = null
        /** See [RpmWriteOptions.compression]. */
        public var compression: CodecId = CodecId.GZIP

        /** See [RpmWriteOptions.level]. */
        public var level: Int? = null

        internal constructor(options: RpmWriteOptions) : this() {
            strict = options.strict
            codecs = options.codecs
            compression = options.compression
            level = options.level
        }

        /**
         * The settings as [RpmWriteOptions].
         * @throws IllegalArgumentException for a compression RPM does not take.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): RpmWriteOptions = RpmWriteOptions(this)
    }

    /**
     * A copy with [configure] applied.
     * @throws IllegalArgumentException for a compression RPM does not take.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): RpmWriteOptions = Builder(this).apply(configure).build()

    override fun toString(): String = "RpmWriteOptions(strict=$strict, compression=$compression, level=$level)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** A gzip payload at level 9. */
        @JvmField public val DEFAULT: RpmWriteOptions = Builder().build()

        /**
         * Configure settings, for example `RpmWriteOptions { compression = CodecId.XZ }`.
         * @throws IllegalArgumentException for a compression RPM does not take.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): RpmWriteOptions = Builder().apply(configure).build()
    }
}
