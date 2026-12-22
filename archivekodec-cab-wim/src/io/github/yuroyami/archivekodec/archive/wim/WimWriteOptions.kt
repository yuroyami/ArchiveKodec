package io.github.yuroyami.archivekodec.archive.wim

import io.github.yuroyami.archivekodec.codec.CodecId
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** WIM settings. Instances are immutable. */
public class WimWriteOptions private constructor(builder: Builder) {
    /** The WIM's compression: [CodecId.STORE], [CodecId.XPRESS_HUFFMAN] or [CodecId.LZX]. */
    public val compression: CodecId = builder.compression

    /** The compression level of every chunk, 1 to 100 as wimlib counts it; ignored when [compression] is STORE. */
    public val level: Int = builder.level

    /**
     * The uncompressed bytes of each chunk, a power of two: 2^12 to 2^16 for XPRESS, 2^15 to
     * 2^21 for LZX. Larger chunks compress better and cost more to reach one file's middle.
     */
    public val chunkSize: Int = builder.chunkSize

    private val guidBytes: ByteArray? = builder.guid?.copyOf()

    /** The WIM's 16-byte GUID, or null to derive it from the WIM's metadata. */
    public val guid: ByteArray? get() = guidBytes?.copyOf()

    /**
     * Refuse an entry whose metadata a WIM cannot hold, instead of dropping it. [WimWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    init {
        require(compression == CodecId.STORE || compression == CodecId.XPRESS_HUFFMAN || compression == CodecId.LZX) {
            "WIM compression is STORE, XPRESS_HUFFMAN or LZX, not $compression"
        }
        require(level in 1..100) { "level must be 1 to 100, not $level" }
        require(chunkSize > 0 && chunkSize and (chunkSize - 1) == 0) { "chunkSize must be a power of two, not $chunkSize" }
        when (compression) {
            CodecId.XPRESS_HUFFMAN -> require(chunkSize in (1 shl 12)..(1 shl 16)) { "XPRESS chunks are 2^12 to 2^16 bytes, not $chunkSize" }
            CodecId.LZX -> require(chunkSize in (1 shl 15)..(1 shl 21)) { "LZX chunks are 2^15 to 2^21 bytes, not $chunkSize" }
            else -> Unit
        }
        require(guidBytes == null || guidBytes.size == 16) { "a GUID has 16 bytes, not ${guidBytes?.size}" }
    }

    internal fun guidOrNull(): ByteArray? = guidBytes

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [WimWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [WimWriteOptions.compression]; initially [CodecId.LZX]. */
        public var compression: CodecId = CodecId.LZX

        /** See [WimWriteOptions.level]; initially 50. */
        public var level: Int = 50

        /** See [WimWriteOptions.chunkSize]; initially [WimWriter.DEFAULT_CHUNK_SIZE]. */
        public var chunkSize: Int = WimWriter.DEFAULT_CHUNK_SIZE

        /** See [WimWriteOptions.guid]; initially null. */
        public var guid: ByteArray? = null

        internal constructor(source: WimWriteOptions) : this() {
            strict = source.strict
            compression = source.compression
            level = source.level
            chunkSize = source.chunkSize
            guid = source.guidBytes
        }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): WimWriteOptions = WimWriteOptions(this)
    }

    /**
     * Configure an independent copy.
     * @throws IllegalArgumentException if a setting is out of range.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): WimWriteOptions = Builder(this).apply(configure).build()

    /** Describe the settings. */
    override fun toString(): String = "WimWriteOptions(strict=$strict, compression=$compression, level=$level, chunkSize=$chunkSize, guid=${if (guidBytes == null) "derived" else "given"})"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** LZX at level 50 in 32 KiB chunks, as `wimlib-imagex capture` writes. */
        @JvmField public val DEFAULT: WimWriteOptions = Builder().build()

        /**
         * Configure settings, for example `WimWriteOptions { compression = CodecId.XPRESS_HUFFMAN }`.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): WimWriteOptions = Builder().apply(configure).build()
    }
}
