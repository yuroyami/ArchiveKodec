package io.github.yuroyami.archivekodec.archive.tar

import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** The settings of [TarWriter] and its stream writer. Instances are immutable. */
public class TarWriteOptions private constructor(builder: Builder) {
    /**
     * Refuse an entry whose metadata TAR cannot hold, instead of dropping it. [TarWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    /** Mutable single-thread settings; [build] takes a snapshot. */
    public class Builder public constructor() {
        /** See [TarWriteOptions.strict]; initially false. */
        public var strict: Boolean = false

        internal constructor(source: TarWriteOptions) : this() {
            strict = source.strict
        }

        /**
         * Snapshot the settings.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): TarWriteOptions = TarWriteOptions(this)
    }

    /** A copy with [configure] applied. */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): TarWriteOptions = Builder(this).apply(configure).build()

    override fun toString(): String = "TarWriteOptions(strict=$strict)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** Not strict. */
        @JvmField
        public val DEFAULT: TarWriteOptions = Builder().build()

        /** Configure settings, for example `TarWriteOptions { strict = true }`. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): TarWriteOptions = Builder().apply(configure).build()
    }
}
