package io.github.yuroyami.archivekodec.archive.sevenzip

import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.lzma.BranchArchitecture
import io.github.yuroyami.archivekodec.codec.lzma.XzFilter
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * One coder of a 7z folder for writing: a compression method, a filter, or BCJ2. A folder's
 * coders are listed in the order they apply when encoding: filters first, then one compression
 * method (or [COPY]), as `7z a -m0=BCJ -m1=LZMA2` names them. Build them with the factories;
 * [method] is the 7z coder id in lowercase hex, as `7z l -slt` prints it in `Method`'s place.
 *
 * Compression methods other than [COPY] and BCJ2 are encoded through the writer's codec registry
 * ([SevenZipWriteOptions.codecs], else [SevenZipWriter.METHODS], which has LZMA, LZMA2, delta and
 * the branch filters): PPMd, bzip2, Deflate and Deflate64 need their modules' registrations, as
 * the umbrella's `Codecs.REGISTRY` has them.
 *
 * Instances are immutable; two are equal when their method and options are.
 */
public class SevenZipCoder private constructor(
    /** The 7z coder id in lowercase hex, such as `21` for LZMA2. */
    public val method: String,
    /** The codec the coder compresses with, or [CodecId.STORE] for Copy and the filters. */
    public val codec: CodecId,
    /** The encoder's options, or null for its defaults. */
    public val options: CodecOptions?,
    internal val kind: Kind,
) {
    internal enum class Kind { COMPRESSOR, FILTER, BCJ2 }

    /** Whether this coder is a filter that runs before the compression method. */
    public val isFilter: Boolean get() = kind != Kind.COMPRESSOR

    override fun equals(other: Any?): Boolean = other is SevenZipCoder && method == other.method && options == other.options

    override fun hashCode(): Int = method.hashCode() * 31 + (options?.hashCode() ?: 0)

    /** The coder id and its options. */
    override fun toString(): String = "SevenZipCoder($method${options?.let { ", $it" } ?: ""})"

    /** The coders 7z writes. */
    public companion object {
        /** Copy (`00`): the data stored as is. */
        @JvmField
        public val COPY: SevenZipCoder = SevenZipCoder("00", CodecId.STORE, null, Kind.COMPRESSOR)

        /**
         * BCJ2 (`0303011b`), the x86 filter with four output streams: placed first, before one
         * compression method, which compresses its main stream; its CALL and JUMP streams are
         * compressed with LZMA and its range-coded stream is stored, as 7-Zip does. A BCJ2 folder
         * is held in memory whole while it is written.
         */
        @JvmField
        public val BCJ2: SevenZipCoder = SevenZipCoder("0303011b", CodecId.STORE, null, Kind.BCJ2)

        /** LZMA (`030101`) with [options] (`LzmaOptions` or `LevelOptions`; preset 6 by default). */
        @JvmStatic
        @JvmOverloads
        public fun lzma(options: CodecOptions? = null): SevenZipCoder = SevenZipCoder("030101", CodecId.LZMA, options, Kind.COMPRESSOR)

        /** LZMA2 (`21`), 7-Zip's default, with [options] (`LzmaOptions` or `LevelOptions`; preset 6 by default). */
        @JvmStatic
        @JvmOverloads
        public fun lzma2(options: CodecOptions? = null): SevenZipCoder = SevenZipCoder("21", CodecId.LZMA2, options, Kind.COMPRESSOR)

        /** PPMd var.H (`030401`) with [options] (`PpmdOptions` or `LevelOptions`); needs the ppmd module's registration. */
        @JvmStatic
        @JvmOverloads
        public fun ppmd(options: CodecOptions? = null): SevenZipCoder = SevenZipCoder("030401", CodecId.PPMD, options, Kind.COMPRESSOR)

        /** bzip2 (`040202`) with [options]; needs the bzip2 module's registration. */
        @JvmStatic
        @JvmOverloads
        public fun bzip2(options: CodecOptions? = null): SevenZipCoder = SevenZipCoder("040202", CodecId.BZIP2, options, Kind.COMPRESSOR)

        /** Deflate (`040108`) with [options]; needs the flate module's registration. */
        @JvmStatic
        @JvmOverloads
        public fun deflate(options: CodecOptions? = null): SevenZipCoder = SevenZipCoder("040108", CodecId.DEFLATE, options, Kind.COMPRESSOR)

        /**
         * 7-Zip-zstd's zstd (`04F71101`) with [options] (`ZstdOptions` without a dictionary, or
         * `LevelOptions`; level 3 by default); needs the zstd module's registration. 7-Zip-zstd,
         * NanaZip and libarchive read it; stock 7-Zip does not.
         */
        @JvmStatic
        @JvmOverloads
        public fun zstd(options: CodecOptions? = null): SevenZipCoder = SevenZipCoder("04f71101", CodecId.ZSTD, options, Kind.COMPRESSOR)

        /** Deflate64 (`040109`); needs the flate module's registration. */
        @JvmStatic
        public fun deflate64(): SevenZipCoder = SevenZipCoder("040109", CodecId.DEFLATE64, null, Kind.COMPRESSOR)

        /** The delta filter (`03`) over samples [distance] bytes apart, 1 to 256. */
        @JvmStatic
        @JvmOverloads
        public fun delta(distance: Int = 1): SevenZipCoder =
            SevenZipCoder("03", CodecId.STORE, XzFilter.Delta(distance), Kind.FILTER)

        /**
         * The branch filter for [architecture], with the 7z coder ids 7-Zip writes: the old
         * four-byte ids (x86 `03030103`, PowerPC `03030205`, IA-64 `03030401`, ARM `03030501`,
         * ARM-Thumb `03030701`, SPARC `03030805`) and the one-byte ids of ARM64 (`0a`) and RISC-V
         * (`0b`, read by 7-Zip 24 and later). [startOffset] is written as the coder's properties
         * when it is not 0; only ARM64 and RISC-V take one, since 7-Zip refuses properties on the
         * older filters.
         * @throws IllegalArgumentException for a start offset on another architecture, or one
         *   that is negative or not a multiple of the instruction alignment.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public fun branch(architecture: BranchArchitecture, startOffset: Int = 0): SevenZipCoder {
            require(startOffset == 0 || architecture == BranchArchitecture.ARM64 || architecture == BranchArchitecture.RISC_V) {
                "7z: only the ARM64 and RISC-V filters take a start offset, not $architecture"
            }
            val id = when (architecture) {
                BranchArchitecture.X86 -> "03030103"
                BranchArchitecture.POWER_PC -> "03030205"
                BranchArchitecture.IA64 -> "03030401"
                BranchArchitecture.ARM -> "03030501"
                BranchArchitecture.ARM_THUMB -> "03030701"
                BranchArchitecture.SPARC -> "03030805"
                BranchArchitecture.ARM64 -> "0a"
                BranchArchitecture.RISC_V -> "0b"
            }
            return SevenZipCoder(id, CodecId.STORE, XzFilter.Branch(architecture, startOffset), Kind.FILTER)
        }

        /** The compression method a 7z writer uses for an entry whose `EntrySpec.method` is [codec], with [options]. */
        internal fun of(codec: CodecId, options: CodecOptions?): SevenZipCoder? = when (codec) {
            CodecId.STORE -> if (options == null) COPY else null
            CodecId.LZMA -> lzma(options)
            CodecId.LZMA2 -> lzma2(options)
            CodecId.PPMD -> ppmd(options)
            CodecId.BZIP2 -> bzip2(options)
            CodecId.ZSTD -> zstd(options)
            CodecId.DEFLATE -> deflate(options)
            CodecId.DEFLATE64 -> if (options == null) deflate64() else null
            else -> null
        }
    }
}

/**
 * The 7z settings of [SevenZipWriter] and [SevenZipStreamWriter]: the coders of each folder, how
 * files share folders, and header compression and encryption. Create one with
 * `SevenZipWriteOptions { solid = false }`.
 *
 * - [strict] false: an entry's metadata that 7z cannot hold is dropped; true refuses it.
 * - [codecs] null: encoders come from [SevenZipWriter.METHODS]; a registry is searched first.
 * - [methods]: LZMA2 alone, 7-Zip's default. Filters first, then one compression method; BCJ2
 *   only first. An entry whose `EntrySpec.method` is set is written with that method alone.
 * - [solid] true: files share a folder (a solid block, `-ms=on`) until it holds [solidBlockFiles]
 *   files or another file would take it past [solidBlockSize] bytes (`-ms=Nf` and `-ms=Nb`), 64 MiB
 *   by default.
 *   False gives each file its own folder (`-ms=off`). Consecutive files with different methods
 *   never share a folder.
 * - [compressHeaders] true: the header is LZMA-compressed (`-mhc=on`).
 * - [password] null: with a password, every folder is AES-256 encrypted (`-p`), and with
 *   [encryptHeaders] the header too (`-mhe=on`), names included. The key comes from
 *   2^[keyDerivationPower] SHA-256 rounds (7-Zip's 19) over a random 16-byte salt; each AES
 *   coder gets a random IV. Salt and IVs come from [crypto] (the built-in provider when null),
 *   so an encrypted archive is reproducible only with a provider whose random bytes are.
 *
 * Instances are immutable; [password] returns a copy.
 */
public class SevenZipWriteOptions private constructor(builder: Builder) {
    /** Whether an entry with metadata 7z cannot hold is refused; [SevenZipWriter] lists what it drops. */
    public val strict: Boolean = builder.strict

    /** The registry where encoders are looked up before [SevenZipWriter.METHODS], or null. */
    public val codecs: CodecRegistry? = builder.codecs

    /** The coders of each folder in encoding order; see the class description. */
    public val methods: List<SevenZipCoder> = builder.methods.toList()

    /** Whether files share folders. */
    public val solid: Boolean = builder.solid

    /** The most bytes of file data a solid folder takes (it always takes one file). */
    public val solidBlockSize: Long = builder.solidBlockSize

    /** The most files a solid folder takes. */
    public val solidBlockFiles: Int = builder.solidBlockFiles

    /** Whether the header is LZMA-compressed. */
    public val compressHeaders: Boolean = builder.compressHeaders

    /** Whether the header is encrypted as well; needs a [password]. */
    public val encryptHeaders: Boolean = builder.encryptHeaders

    private val storedPassword: CharArray? = builder.password?.copyOf()

    /** A copy of the password, or null to write without encryption. */
    public val password: CharArray? get() = storedPassword?.copyOf()

    /** The provider of AES and of the salt and IVs, or null for the built-in one. */
    public val crypto: CryptoProvider? = builder.crypto

    /** The key derivation's power of two of SHA-256 rounds, 0 to 24; 7-Zip writes 19. */
    public val keyDerivationPower: Int = builder.keyDerivationPower

    init {
        checkChain(methods)
        require(solidBlockSize > 0) { "7z: solidBlockSize must be positive, not $solidBlockSize" }
        require(solidBlockFiles > 0) { "7z: solidBlockFiles must be positive, not $solidBlockFiles" }
        require(!encryptHeaders || storedPassword != null) { "7z: encryptHeaders needs a password" }
        require(storedPassword == null || storedPassword.isNotEmpty()) { "7z: the password is empty" }
        require(keyDerivationPower in 0..24) { "7z: keyDerivationPower must be in 0..24, not $keyDerivationPower" }
    }

    /**
     * A copy with [configure] applied.
     * @throws IllegalArgumentException as [Builder.build] throws it.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): SevenZipWriteOptions = Builder(this).apply(configure).build()

    /** Mutable single-thread settings; [build] takes a snapshot. */
    public class Builder public constructor() {
        /** See [SevenZipWriteOptions.strict]; initially false. */
        public var strict: Boolean = false
        /** See [SevenZipWriteOptions.codecs]; initially null. */
        public var codecs: CodecRegistry? = null
        /** See [SevenZipWriteOptions.methods]; initially LZMA2 alone. */
        public var methods: List<SevenZipCoder> = listOf(SevenZipCoder.lzma2())
        /** See [SevenZipWriteOptions.solid]; initially true. */
        public var solid: Boolean = true
        /** See [SevenZipWriteOptions.solidBlockSize]; initially 64 MiB. */
        public var solidBlockSize: Long = 64L shl 20
        /** See [SevenZipWriteOptions.solidBlockFiles]; initially unlimited. */
        public var solidBlockFiles: Int = Int.MAX_VALUE
        /** See [SevenZipWriteOptions.compressHeaders]; initially true. */
        public var compressHeaders: Boolean = true
        /** See [SevenZipWriteOptions.encryptHeaders]; initially false. */
        public var encryptHeaders: Boolean = false
        /** See [SevenZipWriteOptions.password]; [build] copies it. Initially null. */
        public var password: CharArray? = null
        /** See [SevenZipWriteOptions.crypto]; initially null. */
        public var crypto: CryptoProvider? = null
        /** See [SevenZipWriteOptions.keyDerivationPower]; initially 19. */
        public var keyDerivationPower: Int = 19

        internal constructor(source: SevenZipWriteOptions) : this() {
            strict = source.strict
            codecs = source.codecs
            methods = source.methods
            solid = source.solid
            solidBlockSize = source.solidBlockSize
            solidBlockFiles = source.solidBlockFiles
            compressHeaders = source.compressHeaders
            encryptHeaders = source.encryptHeaders
            password = source.password
            crypto = source.crypto
            keyDerivationPower = source.keyDerivationPower
        }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException for a method list that is not filters then one method,
         *   BCJ2 anywhere but first, a nonpositive solid limit, header encryption without a password,
         *   an empty password or a key derivation power outside 0..24.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): SevenZipWriteOptions = SevenZipWriteOptions(this)
    }

    /** Describe the settings without the password. */
    override fun toString(): String = "SevenZipWriteOptions(methods=$methods, solid=$solid, solidBlockSize=$solidBlockSize, " +
        "solidBlockFiles=$solidBlockFiles, compressHeaders=$compressHeaders, encryptHeaders=$encryptHeaders, " +
        "encrypted=${storedPassword != null}, keyDerivationPower=$keyDerivationPower)"

    /** The defaults and builder-based construction. */
    public companion object {
        /** LZMA2, solid, compressed headers, no encryption. */
        @JvmField
        public val DEFAULT: SevenZipWriteOptions = Builder().build()

        /** Configure options, for example `SevenZipWriteOptions { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2()) }`. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(configure: Builder.() -> Unit): SevenZipWriteOptions = Builder().apply(configure).build()

        internal fun checkChain(methods: List<SevenZipCoder>) {
            require(methods.isNotEmpty()) { "7z: a folder needs a compression method" }
            require(methods.last().kind == SevenZipCoder.Kind.COMPRESSOR) { "7z: the last coder must be a compression method or COPY, not ${methods.last()}" }
            require(methods.dropLast(1).all { it.isFilter }) { "7z: only filters may come before the compression method: $methods" }
            require(methods.drop(1).none { it.kind == SevenZipCoder.Kind.BCJ2 }) { "7z: BCJ2 must come first" }
            require(methods.size <= 4) { "7z: at most three filters before the compression method" }
            require(methods.first().kind != SevenZipCoder.Kind.BCJ2 || methods.size == 2) { "7z: BCJ2 takes no other filter" }
        }
    }
}
