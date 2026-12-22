package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * The settings of [ZipWriter], [ZipStreamWriter] and [ZipEditor.append]. Create one with
 * `ZipWriteOptions { encryption = ZipEncryption(password) }`. Instances are immutable.
 */
public class ZipWriteOptions private constructor(builder: Builder) {
    /**
     * Refuse an entry whose metadata ZIP cannot hold, instead of dropping it. [ZipWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    /**
     * Where the encoders of the entries' methods are found, or null for [ZipWriter.METHODS]; pass
     * the umbrella's `Codecs.REGISTRY` to write every method.
     */
    public val codecs: CodecRegistry? = builder.codecs

    /** The archive comment, written as UTF-8 and never encrypted, or null for none. */
    public val comment: String? = builder.comment

    /** The password and scheme every file and symbolic link is encrypted with, or null for none; names stay readable. */
    public val encryption: ZipEncryption? = builder.encryption

    internal val commentBytes: ByteArray = comment?.let { ZipWriter.encodeComment(it, "archive comment") } ?: ByteArray(0)

    /** Mutable single-thread settings; [build] takes a snapshot. */
    public class Builder public constructor() {
        /** See [ZipWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [ZipWriteOptions.codecs]; initially null. */
        public var codecs: CodecRegistry? = null
        /** See [ZipWriteOptions.comment]; initially null. */
        public var comment: String? = null
        /** See [ZipWriteOptions.encryption]; initially null. */
        public var encryption: ZipEncryption? = null

        internal constructor(source: ZipWriteOptions) : this() {
            strict = source.strict
            codecs = source.codecs
            comment = source.comment
            encryption = source.encryption
        }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException if [comment] is not valid Unicode or its UTF-8 form exceeds 65535 bytes.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): ZipWriteOptions = ZipWriteOptions(this)
    }

    /**
     * A copy with [configure] applied.
     * @throws IllegalArgumentException as [Builder.build] throws it.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): ZipWriteOptions = Builder(this).apply(configure).build()

    /** Describe the settings without the password. */
    override fun toString(): String =
        "ZipWriteOptions(strict=$strict, codecs=${codecs != null}, comment=${comment != null}, encryption=$encryption)"

    /** The defaults and builder-based construction. */
    public companion object {
        /** Not strict, ZIP's own methods, no comment, no encryption. */
        @JvmField
        public val DEFAULT: ZipWriteOptions = Builder().build()

        /**
         * Configure options, for example `ZipWriteOptions { comment = "nightly build" }`.
         * @throws IllegalArgumentException as [Builder.build] throws it.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): ZipWriteOptions = Builder().apply(configure).build()
    }
}
