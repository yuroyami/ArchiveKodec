package io.github.yuroyami.archivekodec.archive.lha

import io.github.yuroyami.archivekodec.codec.CodecId
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** The writer's settings: the method and the header level. */
public class LhaWriteOptions private constructor(builder: Builder) {
    /** The method of members that name none: [LhaWriter.LH5] (the default), [LhaWriter.LH6], [LhaWriter.LH7] or [CodecId.STORE]. */
    public val method: CodecId = builder.method

    /** The header level: 2 (the default), 1 or 0. */
    public val headerLevel: Int = builder.headerLevel

    /**
     * Refuse an entry whose metadata LHA cannot hold, instead of dropping it. [LhaWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    init {
        require(method in LhaWriter.METHODS) { "LHA writes ${LhaWriter.METHODS.keys.joinToString { it.name }}, not ${method.name}" }
        require(headerLevel in 0..2) { "LHA header levels are 0, 1 and 2, not $headerLevel" }
    }

    /** Mutable settings for [LhaWriteOptions]. */
    public class Builder public constructor() {
        /** See [LhaWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [LhaWriteOptions.method]. */
        public var method: CodecId = LhaWriter.LH5

        /** See [LhaWriteOptions.headerLevel]. */
        public var headerLevel: Int = 2

        internal constructor(options: LhaWriteOptions) : this() {
            strict = options.strict
            method = options.method
            headerLevel = options.headerLevel
        }

        /**
         * The settings as [LhaWriteOptions].
         * @throws IllegalArgumentException for a method or header level LHA does not write.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): LhaWriteOptions = LhaWriteOptions(this)
    }

    /**
     * A copy with [configure] applied.
     * @throws IllegalArgumentException for a method or header level LHA does not write.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): LhaWriteOptions = Builder(this).apply(configure).build()

    override fun toString(): String = "LhaWriteOptions(strict=$strict, method=$method, headerLevel=$headerLevel)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** `-lh5-` and level 2 headers, as `lha a` writes. */
        @JvmField public val DEFAULT: LhaWriteOptions = Builder().build()

        /**
         * Configure settings, for example `LhaWriteOptions { method = LhaWriter.LH7 }`.
         * @throws IllegalArgumentException for a method or header level LHA does not write.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): LhaWriteOptions = Builder().apply(configure).build()
    }
}
