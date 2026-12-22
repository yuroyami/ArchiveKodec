package io.github.yuroyami.archivekodec.archive.cab

import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** Cabinet settings. Instances are immutable. */
public class CabWriteOptions private constructor(builder: Builder) {
    /** The method of entries without their own: [CodecId.STORE], [CodecId.DEFLATE] (MSZIP) or [CodecId.LZX]. */
    public val method: CodecId = builder.method

    /** The options of [method], or null for its defaults. */
    public val methodOptions: CodecOptions? = builder.methodOptions

    /**
     * A folder ends before an entry that would take it past this many uncompressed bytes,
     * unless the folder is empty, so a larger file has a folder of its own; 1 to [CabWriter.MAX_FOLDER_SIZE].
     */
    public val folderSize: Long = builder.folderSize

    /**
     * The most bytes of each cabinet of a set ([CabWriter.writeSet]), headers included, from
     * [CabWriter.MIN_CABINET_SIZE] to [CabWriter.MAX_CABINET_SIZE]; 0 for no limit, one cabinet.
     */
    public val cabinetSize: Long = builder.cabinetSize

    /** The set identifier every cabinet of a set records, 0 to 65535. */
    public val setId: Int = builder.setId

    /** The names of a set's cabinets; `disk1.cab`, `disk2.cab` and so on by default. */
    public val cabinetNames: CabWriter.CabinetNames = builder.cabinetNames

    /**
     * Refuse an entry whose metadata a cabinet cannot hold, instead of dropping it. [CabWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    init {
        require(method == CodecId.STORE || method == CodecId.DEFLATE || method == CodecId.LZX) {
            "CAB folders are STORE, DEFLATE (MSZIP) or LZX, not $method"
        }
        require(methodOptions == null || method != CodecId.STORE) { "STORE takes no options" }
        require(folderSize in 1..CabWriter.MAX_FOLDER_SIZE) { "folderSize must be 1 to ${CabWriter.MAX_FOLDER_SIZE}, not $folderSize" }
        require(cabinetSize == 0L || cabinetSize in CabWriter.MIN_CABINET_SIZE..CabWriter.MAX_CABINET_SIZE) {
            "cabinetSize must be 0 or ${CabWriter.MIN_CABINET_SIZE} to ${CabWriter.MAX_CABINET_SIZE}, not $cabinetSize"
        }
        require(setId in 0..0xFFFF) { "setId must be 0 to 65535, not $setId" }
    }

    /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
    public class Builder public constructor() {
        /** See [CabWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [CabWriteOptions.method]; initially [CodecId.DEFLATE] (MSZIP). */
        public var method: CodecId = CodecId.DEFLATE

        /** See [CabWriteOptions.methodOptions]; initially null. */
        public var methodOptions: CodecOptions? = null

        /** See [CabWriteOptions.folderSize]; initially [CabWriter.MAX_FOLDER_SIZE]. */
        public var folderSize: Long = CabWriter.MAX_FOLDER_SIZE

        /** See [CabWriteOptions.cabinetSize]; initially 0, one cabinet. */
        public var cabinetSize: Long = 0

        /** See [CabWriteOptions.setId]; initially 0. */
        public var setId: Int = 0

        /** See [CabWriteOptions.cabinetNames]; initially `disk1.cab`, `disk2.cab`, ... */
        public var cabinetNames: CabWriter.CabinetNames = CabWriter.DEFAULT_NAMES

        internal constructor(source: CabWriteOptions) : this() {
            strict = source.strict
            method = source.method
            methodOptions = source.methodOptions
            folderSize = source.folderSize
            cabinetSize = source.cabinetSize
            setId = source.setId
            cabinetNames = source.cabinetNames
        }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): CabWriteOptions = CabWriteOptions(this)
    }

    /**
     * Configure an independent copy.
     * @throws IllegalArgumentException if a setting is out of range.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): CabWriteOptions = Builder(this).apply(configure).build()

    /** Describe the settings. */
    override fun toString(): String =
        "CabWriteOptions(strict=$strict, method=$method, methodOptions=$methodOptions, folderSize=$folderSize, cabinetSize=$cabinetSize, setId=$setId)"

    /** The defaults, and a factory with a builder action. */
    public companion object {
        /** MSZIP at DEFLATE level 6, folders as large as the format allows, one cabinet. */
        @JvmField public val DEFAULT: CabWriteOptions = Builder().build()

        /**
         * Configure settings, for example `CabWriteOptions { method = CodecId.LZX }`.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): CabWriteOptions = Builder().apply(configure).build()
    }
}
