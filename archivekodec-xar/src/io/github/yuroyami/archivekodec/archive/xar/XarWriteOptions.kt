package io.github.yuroyami.archivekodec.archive.xar

import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.CodecId
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** The writer's settings: the default encoding and the checksum algorithm. */
public class XarWriteOptions private constructor(builder: Builder) {
    /** The encoding of member data that names none: STORE, ZLIB (the default), BZIP2, XZ or LZFSE. */
    public val compression: CodecId = builder.compression

    /** The checksum of the table and the data: `sha1` (the default, as `xar`), `sha256`, `sha512` or `md5`. */
    public val checksum: String = builder.checksum

    /**
     * Refuse an entry whose metadata XAR cannot hold, instead of dropping it. [XarWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    /** The codec registry where encoders are looked up before the writer's own; null for those alone. */
    public val codecs: CodecRegistry? = builder.codecs

    init {
        XarWriter.checkEncoding(compression)
        require(checksum in XarWriter.CHECKSUMS) { "XAR checksums are ${XarWriter.CHECKSUMS.joinToString()}, not $checksum" }
    }

    /** Mutable settings for [XarWriteOptions]. */
    public class Builder public constructor() {
        /** See [XarWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [XarWriteOptions.codecs]; initially null. */
        public var codecs: CodecRegistry? = null
        /** See [XarWriteOptions.compression]. */
        public var compression: CodecId = CodecId.ZLIB

        /** See [XarWriteOptions.checksum]. */
        public var checksum: String = "sha1"

        internal constructor(options: XarWriteOptions) : this() {
            strict = options.strict
            codecs = options.codecs
            compression = options.compression
            checksum = options.checksum
        }

        /**
         * The settings as [XarWriteOptions].
         * @throws IllegalArgumentException for an encoding or checksum XAR does not take.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): XarWriteOptions = XarWriteOptions(this)
    }

    /**
     * A copy with [configure] applied.
     * @throws IllegalArgumentException for an encoding or checksum XAR does not take.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): XarWriteOptions = Builder(this).apply(configure).build()

    override fun toString(): String = "XarWriteOptions(strict=$strict, compression=$compression, checksum=$checksum)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** zlib data and SHA-1 checksums, as `xar -c` writes. */
        @JvmField public val DEFAULT: XarWriteOptions = Builder().build()

        /**
         * Configure settings, for example `XarWriteOptions { compression = CodecId.XZ }`.
         * @throws IllegalArgumentException for an encoding or checksum XAR does not take.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): XarWriteOptions = Builder().apply(configure).build()
    }
}
