package io.github.yuroyami.archivekodec.archive.iso

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.codec.CodecId
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** Image settings; build with [Builder] or `IsoWriteOptions { ... }`. */
public class IsoWriteOptions private constructor(builder: Builder) {
    /** The ISO 9660 interchange level, 1 to 3: 8.3 names, 30-character names, and multi-extent files. */
    public val level: Int = builder.level

    /** Write Rock Ridge (POSIX names, modes, owners, times, links and devices); true by default. */
    public val rockRidge: Boolean = builder.rockRidge

    /** Write a Joliet tree (UTF-16 names); true by default. */
    public val joliet: Boolean = builder.joliet

    /** The volume identifier, at most 32 printable ASCII characters; `CDROM` by default. */
    public val volumeId: String = builder.volumeId

    /** The system identifier, or null for blanks. */
    public val systemId: String? = builder.systemId

    /** The volume set identifier, or null for blanks. */
    public val volumeSetId: String? = builder.volumeSetId

    /** The publisher identifier, or null for blanks. */
    public val publisherId: String? = builder.publisherId

    /** The data preparer identifier, or null for blanks. */
    public val preparerId: String? = builder.preparerId

    /** The application identifier, or null for blanks. */
    public val applicationId: String? = builder.applicationId

    /**
     * The volume's creation and modification time, also used for entries and added
     * directories that have no time; null leaves them "not specified".
     */
    public val time: ArchiveTime? = builder.time

    /** Store every file as zisofs unless its method says [CodecId.STORE]; false by default. */
    public val zisofs: Boolean = builder.zisofs

    /** The El Torito boot entries, at most 32; the first is the default. Empty for an image that does not boot. */
    public val boots: List<IsoWriter.Boot> = builder.boots.toList()

    /** Where the boot catalog is listed in the tree, or null to leave it out of the tree. */
    public val bootCatalogPath: String? = builder.bootCatalogPath

    /**
     * Refuse an entry whose metadata the image cannot hold, instead of dropping it. [IsoWriter] lists
     * what it drops. Rounding a time to the format's precision is not dropping.
     */
    public val strict: Boolean = builder.strict

    init {
        require(level in 1..3) { "IsoWriteOptions: level $level is not within 1..3" }
        require(volumeId.length <= 32 && volumeId.all { it in ' '..'~' }) { "IsoWriteOptions: the volume id must be at most 32 printable ASCII characters" }
        require(boots.size <= 32) { "IsoWriteOptions: ${boots.size} boot entries pass the catalog's 32" }
        require(bootCatalogPath == null || bootCatalogPath.isNotEmpty()) { "IsoWriteOptions: the boot catalog path is empty" }
        require(systemId == null || systemId.length <= 32 && systemId.all { it in ' '..'~' }) { "IsoWriteOptions: the system id must be at most 32 printable ASCII characters" }
        for (text in listOf(volumeSetId, publisherId, preparerId, applicationId)) {
            require(text == null || text.length <= 128 && text.all { it in ' '..'~' }) { "IsoWriteOptions: identifiers must be at most 128 printable ASCII characters" }
        }
    }

    /** Mutable settings; [build] takes a snapshot. */
    public class Builder public constructor() {
        /** See [IsoWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [IsoWriteOptions.level]; initially 3. */
        public var level: Int = 3
        /** See [IsoWriteOptions.rockRidge]; initially true. */
        public var rockRidge: Boolean = true
        /** See [IsoWriteOptions.joliet]; initially true. */
        public var joliet: Boolean = true
        /** See [IsoWriteOptions.volumeId]; initially `CDROM`. */
        public var volumeId: String = "CDROM"
        /** See [IsoWriteOptions.systemId]. */
        public var systemId: String? = null
        /** See [IsoWriteOptions.volumeSetId]. */
        public var volumeSetId: String? = null
        /** See [IsoWriteOptions.publisherId]. */
        public var publisherId: String? = null
        /** See [IsoWriteOptions.preparerId]. */
        public var preparerId: String? = null
        /** See [IsoWriteOptions.applicationId]. */
        public var applicationId: String? = null
        /** See [IsoWriteOptions.time]. */
        public var time: ArchiveTime? = null
        /** See [IsoWriteOptions.zisofs]; initially false. */
        public var zisofs: Boolean = false
        /** See [IsoWriteOptions.boots]; initially empty. */
        public var boots: List<IsoWriter.Boot> = emptyList()
        /** See [IsoWriteOptions.bootCatalogPath]; initially `boot.cat`. */
        public var bootCatalogPath: String? = "boot.cat"

        internal constructor(source: IsoWriteOptions) : this() {
            strict = source.strict
            level = source.level
            rockRidge = source.rockRidge
            joliet = source.joliet
            volumeId = source.volumeId
            systemId = source.systemId
            volumeSetId = source.volumeSetId
            publisherId = source.publisherId
            preparerId = source.preparerId
            applicationId = source.applicationId
            time = source.time
            zisofs = source.zisofs
            boots = source.boots
            bootCatalogPath = source.bootCatalogPath
        }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException for a level outside 1..3, identifiers too long or not printable ASCII, more than 32 boot entries or an empty catalog path.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): IsoWriteOptions = IsoWriteOptions(this)
    }

    override fun toString(): String = "IsoWriteOptions(strict=$strict, level=$level, rockRidge=$rockRidge, joliet=$joliet, zisofs=$zisofs, boots=$boots)"

    /**
     * A copy with [configure] applied.
     * @throws IllegalArgumentException as [Builder.build] throws it.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): IsoWriteOptions = Builder(this).apply(configure).build()

    /** The defaults and builder-based construction. */
    public companion object {
        /** Level 3, Rock Ridge and Joliet, volume `CDROM`, no times, no zisofs, no boot entry. */
        @JvmField
        public val DEFAULT: IsoWriteOptions = Builder().build()

        /** Configure options, for example `IsoWriteOptions { level = 1; joliet = false }`. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): IsoWriteOptions = Builder().apply(configure).build()
    }
}
