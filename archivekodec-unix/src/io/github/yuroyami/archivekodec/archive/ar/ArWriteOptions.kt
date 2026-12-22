package io.github.yuroyami.archivekodec.archive.ar

import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** The settings of [ArWriter] and its stream writer. Instances are immutable. */
public class ArWriteOptions private constructor(builder: Builder) {
    /**
     * Refuse an entry whose metadata ar cannot hold, instead of dropping it. [ArWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    /** How [ArWriter] stores long names. [ArStreamWriter] always stores them as [ArWriter.NameStyle.BSD] does. */
    public val nameStyle: ArWriter.NameStyle = builder.nameStyle

    /**
     * The symbols each member defines, by member name, for the archive's symbol index. The archive
     * gets an index when any member lists symbols. ArchiveKodec does not read object files, so the
     * caller names them.
     */
    public val symbols: Map<String, List<String>> = builder.symbols.mapValues { it.value.toList() }

    /**
     * Write a GNU thin archive (`!<thin>`): headers that name files outside the archive, by relative
     * path, and no member data. An entry's data is not read; only its size is used.
     */
    public val thin: Boolean = builder.thin

    init {
        require(symbols.values.all { list -> list.all { it.isNotEmpty() && '\u0000' !in it } }) { "ar: a symbol is empty or contains NUL" }
        require(!thin || nameStyle == ArWriter.NameStyle.GNU) { "ar: a thin archive has GNU names" }
    }

    /** Mutable single-thread settings; [build] takes a snapshot. */
    public class Builder public constructor() {
        /** See [ArWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [ArWriteOptions.nameStyle]; initially ArWriter.NameStyle.GNU. */
        public var nameStyle: ArWriter.NameStyle = ArWriter.NameStyle.GNU
        /** See [ArWriteOptions.symbols]; initially none. */
        public var symbols: Map<String, List<String>> = emptyMap()
        /** See [ArWriteOptions.thin]; initially false. */
        public var thin: Boolean = false

        internal constructor(source: ArWriteOptions) : this() {
            strict = source.strict
            nameStyle = source.nameStyle
            symbols = source.symbols
            thin = source.thin
        }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException for settings that contradict each other.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): ArWriteOptions = ArWriteOptions(this)
    }

    /** A copy with [configure] applied. */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): ArWriteOptions = Builder(this).apply(configure).build()

    override fun toString(): String = "ArWriteOptions(strict=$strict, nameStyle=$nameStyle, symbols=${symbols.size}, thin=$thin)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** Not strict, GNU names, no symbol index, not thin. */
        @JvmField
        public val DEFAULT: ArWriteOptions = Builder().build()

        /** Configure settings, for example `ArWriteOptions { nameStyle = ArWriter.NameStyle.BSD }`. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): ArWriteOptions = Builder().apply(configure).build()
    }
}
