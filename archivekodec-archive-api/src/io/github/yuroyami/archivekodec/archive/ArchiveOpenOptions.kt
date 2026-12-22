package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Immutable settings passed to a registered reader factory. Build with
 * `ArchiveOpenOptions { limits = policy; codecs = customCodecs }`. Future settings
 * can be added without expanding a public constructor or copy signature.
 * Callback and codec instances are shared and retain their own thread-safety rules.
 */
public class ArchiveOpenOptions private constructor(builder: Builder) {
    /** The format to open as, without detection; null detects it. A reader built directly ignores it. */
    public val format: ArchiveFormat? = builder.format
    /**
     * The formats to detect and open. Null means every format of the umbrella artifact, when it
     * opens the archive. A reader built directly ignores it.
     */
    public val formats: FormatRegistry? = builder.formats
    /** Policy for wrapper decoding, listing and each read, applied separately. */
    public val limits: ArchiveLimits = builder.limits
    /**
     * Explicit filename decoder for formats that store names in a byte encoding (ZIP, TAR,
     * ar, cpio, RAR4, CAB, ISO 9660, SquashFS, LHA), or null to retain each format's default. 7z,
     * WIM and HFS+ (DMG) store UTF-16 names, XAR UTF-8 XML and RPM UTF-8 headers; they ignore it.
     */
    public val nameDecoder: ArchiveNameDecoder? = builder.nameDecoder
    /**
     * Codec bindings used by the built-in ZIP and 7z readers, or null for each reader's own methods
     * ([io.github.yuroyami.archivekodec.archive.zip.ZipReader.METHODS] for ZIP).
     * [io.github.yuroyami.archivekodec.ArchiveKodec.open] replaces null with `Codecs.REGISTRY`.
     */
    public val codecs: CodecRegistry? = builder.codecs
    /** Supplies members stored outside the archive, such as GNU thin `ar` members; null refuses them. */
    public val externalMembers: ExternalMemberResolver? = builder.externalMembers
    /**
     * Supplies the other volumes of a multi-volume archive: the parts of a `.7z.001` set, of a
     * byte-split `.zip.001` set, the disks of a split ZIP opened on its last part (`name.zip`
     * after `name.z01`, ...), the volumes of a RAR set, the cabinets of a CAB set and the parts
     * of a split WIM. Null reads only the volume the reader was given, and refuses an archive
     * that needs more.
     */
    public val volumes: VolumeResolver? = builder.volumes
    /** Supplies passwords for encrypted ZIP, 7z and RAR members; null refuses encrypted data. */
    public val password: ArchivePasswordProvider? = builder.password
    /**
     * AES, HMAC and PBKDF2 for WinZip AES, 7z AES and RAR's AES, or null for the built-in provider
     * (`BuiltInCryptoProvider`). ZipCrypto needs none.
     */
    public val crypto: CryptoProvider? = builder.crypto
    /** What a ZIP read does on a CRC-32 mismatch. Other readers stay strict. */
    public val crcPolicy: CrcPolicy = builder.crcPolicy
    /** Told about each mismatch under [CrcPolicy.LENIENT]; null tells no one. */
    public val crcMismatchListener: CrcMismatchListener? = builder.crcMismatchListener
    /**
     * Whether a listing with a name that [io.github.yuroyami.archivekodec.security.PathGuard.sanitize]
     * refuses fails as a whole. Off by default: a listing shows every entry, and
     * [ArchiveEntry.safePath] is null for one whose name must not become a path. Extracting to a
     * folder checks every name whatever this says. Directories naming the root, such as `./`, are allowed.
     */
    public val rejectUnsafeNames: Boolean = builder.rejectUnsafeNames
    /**
     * Whether a listing in which a name repeats fails as a whole, unless every entry with that
     * name is a directory. Names compare exactly as decoded. Off by default: [ArchiveReader.entry]
     * then gives the last entry, which is what extracting leaves in place. Tools differ on which
     * copy they read or verify, so turn this on where that matters, as when a signature check
     * reads the same archive.
     */
    public val rejectDuplicateNames: Boolean = builder.rejectDuplicateNames

    /** Mutable single-thread configuration; [build] snapshots the property values. */
    public class Builder public constructor() {
        /** See [ArchiveOpenOptions.format]; initially null. */
        public var format: ArchiveFormat? = null
        /** See [ArchiveOpenOptions.formats]; initially null. */
        public var formats: FormatRegistry? = null
        /** Policy passed to each reader and gzip decoding stage. */
        public var limits: ArchiveLimits = ArchiveLimits.DEFAULT
        /** Null preserves ZIP's CP437 and the other readers' UTF-8 defaults. See [ArchiveOpenOptions.nameDecoder] for the formats that ignore it. */
        public var nameDecoder: ArchiveNameDecoder? = null
        /** Registered implementations for ZIP and 7z payload decoding. */
        public var codecs: CodecRegistry? = null
        /** Resolver for externally stored members, initially null. */
        public var externalMembers: ExternalMemberResolver? = null
        /** Resolver for the other volumes of a multi-volume archive, initially null. */
        public var volumes: VolumeResolver? = null
        /** Password source for encrypted members, initially null. */
        public var password: ArchivePasswordProvider? = null
        /** Crypto primitives for AES-encrypted members; initially null, the built-in provider. */
        public var crypto: CryptoProvider? = null
        /** See [ArchiveOpenOptions.crcPolicy]; initially [CrcPolicy.STRICT]. */
        public var crcPolicy: CrcPolicy = CrcPolicy.STRICT
        /** See [ArchiveOpenOptions.crcMismatchListener]; initially null. */
        public var crcMismatchListener: CrcMismatchListener? = null
        /** See [ArchiveOpenOptions.rejectUnsafeNames]; initially false. */
        public var rejectUnsafeNames: Boolean = false
        /** See [ArchiveOpenOptions.rejectDuplicateNames]; initially false. */
        public var rejectDuplicateNames: Boolean = false

        internal constructor(source: ArchiveOpenOptions) : this() {
            format = source.format
            formats = source.formats
            limits = source.limits
            nameDecoder = source.nameDecoder
            codecs = source.codecs
            externalMembers = source.externalMembers
            volumes = source.volumes
            password = source.password
            crypto = source.crypto
            crcPolicy = source.crcPolicy
            crcMismatchListener = source.crcMismatchListener
            rejectUnsafeNames = source.rejectUnsafeNames
            rejectDuplicateNames = source.rejectDuplicateNames
        }

        /** Snapshot settings, reserving an argument-validation error contract for future options. */
        @Throws(IllegalArgumentException::class)
        public fun build(): ArchiveOpenOptions = ArchiveOpenOptions(this)
    }

    /**
     * Copy settings through an independent builder.
     * @throws IllegalArgumentException if [configure] rejects an invalid setting.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): ArchiveOpenOptions = Builder(this).apply(configure).build()

    /** Default settings and builder-based construction. */
    public companion object {
        /** Preserve each reader's default names, limits and codecs. */
        @JvmField public val DEFAULT: ArchiveOpenOptions = Builder().build()

        /**
         * Configure settings before taking an immutable snapshot.
         * @throws IllegalArgumentException if [configure] rejects an invalid setting.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): ArchiveOpenOptions = Builder().apply(configure).build()
    }
}
