package io.github.yuroyami.archivekodec.archive.cpio

import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** The settings of [CpioWriter] and its stream writer. Instances are immutable. */
public class CpioWriteOptions private constructor(builder: Builder) {
    /**
     * Refuse an entry whose metadata cpio cannot hold, instead of dropping it. [CpioWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    /** The header format. [CpioStreamWriter] does not write [CpioWriter.Dialect.CRC]. */
    public val dialect: CpioWriter.Dialect = builder.dialect

    /** Mutable single-thread settings; [build] takes a snapshot. */
    public class Builder public constructor() {
        /** See [CpioWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [CpioWriteOptions.dialect]; initially CpioWriter.Dialect.NEWC. */
        public var dialect: CpioWriter.Dialect = CpioWriter.Dialect.NEWC

        internal constructor(source: CpioWriteOptions) : this() {
            strict = source.strict
            dialect = source.dialect
        }

        /**
         * Snapshot the settings.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): CpioWriteOptions = CpioWriteOptions(this)
    }

    /** A copy with [configure] applied. */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): CpioWriteOptions = Builder(this).apply(configure).build()

    override fun toString(): String = "CpioWriteOptions(strict=$strict, dialect=$dialect)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** Not strict, newc. */
        @JvmField
        public val DEFAULT: CpioWriteOptions = Builder().build()

        /** Configure settings, for example `CpioWriteOptions { dialect = CpioWriter.Dialect.ODC }`. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): CpioWriteOptions = Builder().apply(configure).build()
    }
}
