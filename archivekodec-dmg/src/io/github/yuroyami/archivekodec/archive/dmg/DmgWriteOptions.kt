package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** The writer's settings. */
public class DmgWriteOptions private constructor(builder: Builder) {
    /** The chunks' compression: [CodecId.ZLIB] (the default), [CodecId.BZIP2], [Lzfse.ID] or [CodecId.STORE]. */
    public val compression: CodecId = builder.compression

    /** The compression level, or null for the codec's default (LZFSE has none). */
    public val level: Int? = builder.level

    /** The bytes in a chunk: a multiple of 512 from 512 B to 16 MiB; 1 MiB by default, as `hdiutil`. */
    public val chunkSize: Int = builder.chunkSize

    /** The partition layout of [DmgWriter.writeVolume]. */
    public val layout: DmgWriter.Layout = builder.layout

    /** The codec registry where the chunks' encoder is looked up before the writer's own; null for those alone. */
    public val codecs: CodecRegistry? = builder.codecs

    init {
        require(compression in DmgWriter.COMPRESSIONS) { "DMG: compression is zlib, bzip2, LZFSE or STORE, not $compression" }
        require(chunkSize in 512..(16 shl 20) && chunkSize % 512 == 0) { "DMG: the chunk size is a multiple of 512 from 512 to 16 MiB, not $chunkSize" }
        require(level == null || compression != Lzfse.ID && compression != CodecId.STORE) { "DMG: $compression takes no level" }
    }

    /** Mutable settings for [DmgWriteOptions]. */
    public class Builder public constructor() {
        /** See [DmgWriteOptions.codecs]; initially null. */
        public var codecs: CodecRegistry? = null
        /** See [DmgWriteOptions.compression]. */
        public var compression: CodecId = CodecId.ZLIB

        /** See [DmgWriteOptions.level]. */
        public var level: Int? = null

        /** See [DmgWriteOptions.chunkSize]. */
        public var chunkSize: Int = 1 shl 20

        /** See [DmgWriteOptions.layout]. */
        public var layout: DmgWriter.Layout = DmgWriter.Layout.GPT

        internal constructor(options: DmgWriteOptions) : this() {
            codecs = options.codecs
            compression = options.compression
            level = options.level
            chunkSize = options.chunkSize
            layout = options.layout
        }

        /**
         * The settings as [DmgWriteOptions].
         * @throws IllegalArgumentException for a compression, level or chunk size DMG does not take.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): DmgWriteOptions = DmgWriteOptions(this)
    }

    /**
     * A copy with [configure] applied.
     * @throws IllegalArgumentException as [Builder.build] throws it.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): DmgWriteOptions = Builder(this).apply(configure).build()

    override fun toString(): String = "DmgWriteOptions(compression=${compression.name}, level=$level, chunkSize=$chunkSize, layout=$layout)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** zlib chunks of 1 MiB in a GUID partition table, as `hdiutil create -format UDZO`. */
        @JvmField public val DEFAULT: DmgWriteOptions = Builder().build()

        /**
         * Configure settings, for example `DmgWriteOptions { compression = CodecId.BZIP2 }`.
         * @throws IllegalArgumentException as [Builder.build] throws it.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): DmgWriteOptions = Builder().apply(configure).build()
    }
}
