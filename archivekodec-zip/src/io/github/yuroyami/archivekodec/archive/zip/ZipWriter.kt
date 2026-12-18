package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.StagedArchiveWrite
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodModules
import io.github.yuroyami.archivekodec.codec.EncoderMethod
import io.github.yuroyami.archivekodec.codec.deflate.DeflateMethods
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.deflate.Deflate
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.archive.zip.WinZipAes
import io.github.yuroyami.archivekodec.archive.zip.ZipCrypto
import io.github.yuroyami.archivekodec.crypto.utf8
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.DosTime
import io.github.yuroyami.archivekodec.util.checkedArraySize
import io.github.yuroyami.archivekodec.util.describeName
import io.github.yuroyami.archivekodec.util.le16
import io.github.yuroyami.archivekodec.util.le32
import io.github.yuroyami.archivekodec.util.le64
import kotlin.jvm.JvmField
import kotlin.jvm.JvmSynthetic
import kotlin.text.CharacterCodingException

/**
 * ZIP writer for STORE and DEFLATE entries, and Deflate64, bzip2, LZMA, zstd, xz and PPMd through
 * a codec registry ([METHODS] by default; see [ZipMethod]), with ZIP64 where it is needed. The whole
 * archive is built in memory and returned as a `ByteArray`; [ZipStreamWriter] writes one
 * entry by entry to a sink instead, for archives too large for memory. ZIP64 end records are emitted when the entry count passes 65535. Sizes and
 * offsets cannot reach the ZIP64 boundary in this whole-array API; the complete
 * output must fit in one `ByteArray`. Smaller entry counts use classic ZIP records.
 * Member sizes and offsets always use classic 32-bit fields, even when the entry
 * count requires ZIP64 end records.
 * Names are UTF-8 with bit 11 set in both headers. Their encoded length must fit
 * the 16-bit filename field, including for ZIP64 archives. Accepted names retain
 * their exact spelling. Backslashes, leading slashes, drive/device prefixes in
 * the first nonempty, non-dot component, parent (`..`) components, ASCII controls
 * (including NUL and DEL), and malformed Unicode are rejected before compression.
 * Relative dot components, repeated forward slashes, trailing directory slashes,
 * and empty anonymous names are supported; filesystem mapping is the caller's job.
 * Entries use the reproducible default timestamp 1980-01-01 00:00:00 unless
 * [FileSpec.lastModifiedEpochSeconds] is set. A set time is written both as a UTC DOS
 * time (clamped to 1980–2107, odd seconds rounded down) and, when it fits a signed
 * 32-bit value, as an Info-ZIP extended timestamp, which readers prefer. A set
 * [FileSpec.unixMode] marks the entry as made on Unix and stores the mode in the high
 * 16 bits of the external attributes. Specs without these settings produce the same
 * bytes as before they existed.
 *
 * [EntrySpec]s are written too ([writeEntries]): files, directories, and
 * symbolic links as Info-ZIP stores them (Unix mode 0o120777 or the given mode, the target as
 * stored data). ZIP has no hard links, devices, FIFOs or sockets, so those are refused. It drops
 * the uid and gid, the owner and group names, the access, change and creation times, the
 * extended attributes and the Windows attributes, and rounds the modification time to seconds
 * (two seconds in the DOS field); with [ArchiveWriteOptions.strict] an entry that sets any of
 * those is refused instead. A sparse file's holes are stored as the zeros they hold.
 *
 * An empty file whose method is one of the registry's (Deflate64 and up) is written STORED, as
 * 7-Zip and Info-ZIP write empty files.
 *
 * Import this writer directly; it is not reachable from the `ArchiveKodec` object.
 */
public object ZipWriter {

    /**
     * Immutable file description with an owned payload snapshot. The public [data]
     * getter returns a copy; input arrays and retained builders cannot change it.
     * Equality and hashing compare [name], [method], payload content, the optional
     * time, mode and comment, and the DEFLATE options.
     *
     * Direct constructors have fixed two/three-argument signatures. Builder actions
     * and [copy] accept future metadata without expanding those signatures. Native
     * construction reserves a catchable argument-error bridge for validated metadata.
     * Name/path validation remains at [write], before compression or output assembly.
     */
    public class FileSpec private constructor(builder: Builder) {
        /** Exact archive spelling. Validated by [write]; no normalization is applied. */
        public val name: String = builder.name

        private val content: ByteArray = builder.data.copyOf()

        /** Independent copy of the uncompressed payload. Each access copies the bytes. */
        public val data: ByteArray get() = content.copyOf()

        /** Supported ZIP method. The default is [ZipMethod.DEFLATED]. */
        public val method: ZipMethod = builder.method

        /** Modification time in Unix epoch seconds, written as UTC; null writes 1980-01-01. */
        public val lastModifiedEpochSeconds: Long? = builder.lastModifiedEpochSeconds

        /** Unix `st_mode` in `0..0xFFFF`, such as `0x81ED` (`0o100755`); null writes no Unix attributes. */
        public val unixMode: Int? = builder.unixMode

        /** Entry comment, written as UTF-8 in the central directory; null writes none. */
        public val comment: String? = builder.comment

        /** DEFLATE settings for a [ZipMethod.DEFLATED] entry; null uses [DeflateOptions.DEFAULT]. */
        public val deflateOptions: DeflateOptions? = builder.deflateOptions

        /**
         * Encoder settings for the other compressing methods, of the class the method's codec
         * takes (`LzmaOptions`, `Bzip2Options`, `ZstdOptions`, `PpmdOptions`, or [LevelOptions]);
         * null uses the method's defaults. Checked by the method's encoder when the entry is
         * written, since the encoder comes from the writer's registry.
         */
        public val options: CodecOptions? = builder.options

        @get:JvmSynthetic
        internal val payload: ByteArray get() = content

        @get:JvmSynthetic
        internal val commentBytes: ByteArray? = comment?.let { encodeComment(it, "entry comment") }

        init {
            require(unixMode == null || unixMode in 0..0xFFFF) { "ZIP: unixMode $unixMode does not fit 16 bits" }
            require(deflateOptions?.dictionary == null) { "ZIP: DEFLATE entries cannot use a preset dictionary" }
            require(options == null || (method != ZipMethod.STORED && method != ZipMethod.DEFLATED)) {
                "ZIP: $method entries take no options; a DEFLATED entry takes deflateOptions"
            }
        }

        /** Snapshot [data] using the default deflated method. */
        @Throws(IllegalArgumentException::class)
        public constructor(name: String, data: ByteArray) : this(name, data, ZipMethod.DEFLATED)

        /** Snapshot [data] using the selected supported [method]. */
        @Throws(IllegalArgumentException::class)
        public constructor(name: String, data: ByteArray, method: ZipMethod) :
            this(Builder(name, data).apply { this.method = method })

        /**
         * Mutable single-thread configuration. [data] remains mutable while configuring;
         * [build] takes an independent snapshot. Future settings are body properties.
         */
        public class Builder public constructor(
            /** Exact archive filename; validated when [ZipWriter.write] is called. */
            public var name: String,
            /** Mutable payload to snapshot when [build] is called. */
            public var data: ByteArray,
        ) {
            /** Compression method, initially [ZipMethod.DEFLATED]. */
            public var method: ZipMethod = ZipMethod.DEFLATED

            /** Modification time in Unix epoch seconds, initially null. */
            public var lastModifiedEpochSeconds: Long? = null

            /** Unix `st_mode` in `0..0xFFFF`, initially null. Validated by [build]. */
            public var unixMode: Int? = null

            /** Entry comment, initially null. Its UTF-8 form must fit 65535 bytes; validated by [build]. */
            public var comment: String? = null

            /** DEFLATE settings, initially null. A dictionary is refused by [build]: ZIP readers have none. */
            public var deflateOptions: DeflateOptions? = null

            /** Encoder settings for a method other than STORED and DEFLATED, initially null; see [FileSpec.options]. */
            public var options: CodecOptions? = null

            internal constructor(source: FileSpec) : this(source.name, source.content.copyOf()) {
                method = source.method
                lastModifiedEpochSeconds = source.lastModifiedEpochSeconds
                unixMode = source.unixMode
                comment = source.comment
                deflateOptions = source.deflateOptions
                options = source.options
            }

            /**
             * Snapshot settings and bytes.
             * @throws IllegalArgumentException if [unixMode] exceeds 16 bits, [comment] is not
             * valid Unicode or its UTF-8 form exceeds 65535 bytes, or [options] are set for STORED or DEFLATED.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): FileSpec = FileSpec(this)
        }

        /**
         * Configure an independent builder from this file, then snapshot it.
         * Mutable bytes inside [configure] belong to the copy, never the source.
         * @throws IllegalArgumentException if [configure] throws an argument error.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): FileSpec = Builder(this).apply(configure).build()

        /** Compare the name, method, payload content, time, mode, comment and DEFLATE options. */
        override fun equals(other: Any?): Boolean = this === other || other is FileSpec &&
            name == other.name && method == other.method && content.contentEquals(other.content) &&
            lastModifiedEpochSeconds == other.lastModifiedEpochSeconds && unixMode == other.unixMode && comment == other.comment &&
            deflateOptions == other.deflateOptions && options == other.options

        /** Hash the filename, compression method, payload content and optional metadata. */
        override fun hashCode(): Int {
            var result = 31 * (31 * name.hashCode() + method.hashCode()) + content.contentHashCode()
            result = 31 * result + (lastModifiedEpochSeconds?.hashCode() ?: 0)
            result = 31 * result + (unixMode ?: 0)
            result = 31 * result + (comment?.hashCode() ?: 0)
            result = 31 * result + (options?.hashCode() ?: 0)
            return 31 * result + (deflateOptions?.hashCode() ?: 0)
        }

        /** Bounded description with an escaped name, byte count, method and any set metadata; no payload dump. */
        override fun toString(): String = buildString {
            append("FileSpec(name=\"").append(describeName(name)).append("\", bytes=").append(content.size)
            append(", method=").append(method)
            lastModifiedEpochSeconds?.let { append(", lastModifiedEpochSeconds=").append(it) }
            unixMode?.let { append(", unixMode=0o").append(it.toString(8)) }
            comment?.let { append(", comment=\"").append(describeName(it)).append('"') }
            deflateOptions?.let { append(", deflateOptions=").append(it) }
            options?.let { append(", options=").append(it) }
            append(')')
        }

        /** Construct file descriptions with a builder action. */
        public companion object {
            /**
             * Configure additional settings before taking a snapshot, for example
             * `FileSpec("a", bytes) { method = ZipMethod.STORED }`.
             * @throws IllegalArgumentException if [configure] throws an argument error.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            @JvmOverloads
            public operator fun invoke(
                name: String,
                data: ByteArray,
                method: ZipMethod = ZipMethod.DEFLATED,
                configure: Builder.() -> Unit = {},
            ): FileSpec = Builder(name, data).apply { this.method = method }.apply(configure).build()
        }
    }

    private class PreparedFile(val spec: FileSpec, val nameBytes: ByteArray)

    private class Rec(
        val nameBytes: ByteArray,
        val method: Int,
        val crc: Long,
        val comp: Long,
        val uncomp: Long,
        val offset: Long,
        val spec: FileSpec,
        val dosDateTime: Int,
        val extra: ByteArray,
        val flags: Int,
        val versionNeeded: Int,
    )

    private const val MAX_COMMENT_BYTES = 0xFFFF
    private const val UNIX_HOST = 3 shl 8

    /** Strict UTF-8 for a ZIP comment field. */
    internal fun encodeComment(comment: String, what: String): ByteArray {
        val bytes = try {
            comment.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw IllegalArgumentException("ZIP: $what is not valid Unicode", error)
        }
        require(bytes.size <= MAX_COMMENT_BYTES) { "ZIP: $what of ${bytes.size} UTF-8 bytes exceeds 65535" }
        return bytes
    }

    /** Info-ZIP extended timestamp (0x5455) holding only the modification time, or empty. */
    internal fun extendedTimestamp(epochSeconds: Long?): ByteArray {
        if (epochSeconds == null || epochSeconds !in Int.MIN_VALUE..Int.MAX_VALUE) return ByteArray(0)
        val t = epochSeconds.toInt()
        return byteArrayOf(0x55, 0x54, 5, 0, 1, t.toByte(), (t shr 8).toByte(), (t shr 16).toByte(), (t shr 24).toByte())
    }

    private const val UTF8_FLAG = 0x0800
    private const val ENCRYPTED_FLAG = 0x0001
    private const val AES_METHOD = 99
    private const val AES_EXTRA_SIZE = 11
    private const val ZIP_CRYPTO_HEADER = 12

    /** The WinZip AES extra field: AE-2, the key strength and the real compression method. */
    private fun aesExtra(strength: Int, method: Int): ByteArray = byteArrayOf(
        0x01, 0x99.toByte(), 7, 0, 2, 0, 'A'.code.toByte(), 'E'.code.toByte(), strength.toByte(), method.toByte(), (method ushr 8).toByte(),
    )
    private const val MAX_NAME_BYTES = 0xFFFF

    /** DOS date in the high 16 bits and time in the low 16 bits; null gives 1980-01-01 00:00:00. */
    internal fun dosDateTime(epochSeconds: Long?): Int = epochSeconds?.let(DosTime::fromEpochSeconds) ?: (DEFAULT_DOS_DATE shl 16)

    /** Version made by: at least 4.5, with host 3 (Unix) when a mode is written. */
    internal fun versionMadeBy(versionNeeded: Int, unixMode: Int?): Int {
        val madeBy = maxOf(45, versionNeeded)
        return if (unixMode == null) madeBy else UNIX_HOST or madeBy
    }

    /** st_mode in the high 16 bits; directories also carry the MS-DOS directory bit. */
    internal fun externalAttributes(name: String, unixMode: Int?): Long {
        val directoryBit = if (name.endsWith('/')) 0x10L else 0L
        return if (unixMode == null) 0 else (unixMode.toLong() shl 16) or directoryBit
    }
    private const val DEFAULT_DOS_DATE = 0x0021 // 1980-01-01

    internal fun encodeName(name: String): ByteArray {
        // UTF-8 needs at least one byte per valid UTF-16 code unit. Reject
        // names that cannot fit before allocating their encoded representation.
        if (name.length > MAX_NAME_BYTES) {
            throw ArchiveFormatException("ZIP: UTF-8 filename exceeds 65535 bytes", entryName = name)
        }
        if (name.startsWith('/')) {
            throw ArchiveFormatException("ZIP: filename has a leading slash", entryName = name)
        }
        var start = 0
        var colon = -1
        var firstComponent = true
        for (at in 0..name.length) {
            if (at < name.length) {
                val char = name[at]
                if (char == '\\') {
                    throw ArchiveFormatException("ZIP: filename contains a backslash", entryName = name)
                }
                if (char.code <= 0x1F || char.code == 0x7F) {
                    throw ArchiveFormatException("ZIP: filename contains an ASCII control character", entryName = name)
                }
                if (char != '/') {
                    if (char == ':' && colon < 0) colon = at
                    continue
                }
            }
            val length = at - start
            if (length == 2 && name[start] == '.' && name[start + 1] == '.') {
                throw ArchiveFormatException("ZIP: filename contains a parent path component", entryName = name)
            }
            if (firstComponent && length > 0 && !(length == 1 && name[start] == '.')) {
                if (colon > start) {
                    throw ArchiveFormatException("ZIP: filename has a drive or device prefix", entryName = name)
                }
                firstComponent = false
            }
            start = at + 1
            colon = -1
        }
        val bytes = try {
            name.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw ArchiveFormatException("ZIP: filename is not valid Unicode", entryName = name, cause = error)
        }
        if (bytes.size > MAX_NAME_BYTES) {
            throw ArchiveFormatException("ZIP: UTF-8 filename exceeds 65535 bytes", entryName = name)
        }
        return bytes
    }

    /**
     * Validates every name before compressing data or constructing output. Accepted
     * names are written unchanged; invalid paths are never silently normalized.
     * A drive/device prefix is a nonempty prefix followed by `:` in the first
     * nonempty component other than `.`. Colons in later components are supported.
     *
     * @throws ArchiveFormatException if a name violates the path or Unicode rules
     * documented above, or its UTF-8 encoding exceeds 65535 bytes.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>): ByteArray = write(files, ByteArray(0))

    /**
     * Write [files] with an archive [comment] in the end record, as UTF-8.
     *
     * @throws IllegalArgumentException if [comment] is not valid Unicode or its UTF-8 form exceeds 65535 bytes.
     * @throws ArchiveFormatException if a name violates the rules documented on [write].
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>, comment: String): ByteArray = write(files, encodeComment(comment, "archive comment"))

    /**
     * Write [files] with WinZip AES [encryption]; see [ZipEncryption].
     *
     * @throws ArchiveFormatException if a name violates the rules documented on [write].
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>, encryption: ZipEncryption): ByteArray = write(files, ByteArray(0), encryption)

    /**
     * Write [files] with an archive [comment] and WinZip AES [encryption]. The comment is not encrypted.
     *
     * @throws IllegalArgumentException if [comment] is not valid Unicode or its UTF-8 form exceeds 65535 bytes.
     * @throws ArchiveFormatException if a name violates the rules documented on [write].
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>, comment: String, encryption: ZipEncryption): ByteArray =
        write(files, encodeComment(comment, "archive comment"), encryption)

    /**
     * Write [files], encoding the methods beyond STORED and DEFLATED with [codecs]: pass the
     * umbrella's `Codecs.REGISTRY`, or `LzmaCodecs.register(ZipWriter.METHODS)` and the like.
     *
     * @throws ArchiveFormatException if a name violates the rules documented on [write].
     * @throws ArchiveUnsupportedException if [codecs] has no encoder for an entry's method; the
     *   message names the module that has one.
     * @throws IllegalArgumentException if an entry's [FileSpec.options] do not suit its method.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>, codecs: CodecRegistry): ByteArray = write(files, ByteArray(0), null, codecs)

    /**
     * Write [files] with an archive [comment] (none when empty), optional WinZip AES or ZipCrypto
     * [encryption], and the methods of [codecs], as the other overloads do.
     *
     * @throws IllegalArgumentException if [comment] is not valid Unicode or its UTF-8 form exceeds
     *   65535 bytes, or an entry's options do not suit its method.
     * @throws ArchiveFormatException if a name violates the rules documented on [write].
     * @throws ArchiveUnsupportedException if [codecs] has no encoder for an entry's method.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    public fun write(files: List<FileSpec>, comment: String, encryption: ZipEncryption?, codecs: CodecRegistry): ByteArray =
        write(files, encodeComment(comment, "archive comment"), encryption, codecs)

    /**
     * Write [entries] (see the class description for what ZIP keeps of them), with the archive
     * comment, codec registry and strictness of [options]. Data given as a source is read whole,
     * since this writer builds the archive in memory; [ZipStreamWriter.put] streams it.
     *
     * @throws ArchiveFormatException if a name violates the rules documented on [write], an entry
     *   is a type ZIP cannot hold, or, when strict, sets metadata ZIP would drop.
     * @throws ArchiveUnsupportedException if the registry has no encoder for an entry's method, or
     *   ZIP has no method for it.
     * @throws IllegalArgumentException if an entry's options do not suit its method, or the comment
     *   is not valid Unicode or too long.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray =
        staged(entries, options).writeInOrder()

    /**
     * The methods a ZIP writer encodes without being given a registry, beyond its built-in STORED
     * and DEFLATED: Deflate64 (9). To write bzip2, LZMA, zstd, xz or PPMd, pass a registry with
     * their modules registered, such as the umbrella's `Codecs.REGISTRY`. The registry is searched
     * as [CodecRegistry.withMethodEncoder] says: a method encoder for `zip`, then the encoder of
     * the codec bound to the method number.
     */
    @JvmField
    public val METHODS: CodecRegistry = CodecRegistry.EMPTY.withMethodEncoder("zip", "9", DeflateMethods.ZIP_DEFLATE64_ENCODER)

    /**
     * The encoder for [method] from [codecs], or null for the built-in STORED and DEFLATED (unless
     * [codecs] binds method 8 itself).
     * @throws ArchiveUnsupportedException naming the module when [codecs] has none.
     */
    internal fun encoderFor(codecs: CodecRegistry, method: ZipMethod): MethodEncoder? {
        if (method == ZipMethod.STORED) return null
        val key = method.code.toString()
        codecs.methodEncoder("zip", key)?.let { return it }
        if (method == ZipMethod.DEFLATED) return null
        val encoder = codecs.idForZipMethod(method.code)?.let { codecs.encoder(it) }
            ?: throw ArchiveUnsupportedException(MethodModules.missingEncoder("ZIP method ${method.code}", method.codec))
        return EncoderMethod(encoder)
    }

    /**
     * An [EntrySpec] as a [FileSpec] and its source when the data is to be streamed ([readWhole]
     * false and a source given), or null for nothing to write.
     */
    internal fun fileSpec(entry: EntrySpec, strict: Boolean, readWhole: Boolean): Pair<FileSpec, io.github.yuroyami.archivekodec.codec.ByteSource?>? {
        val dropped = listOfNotNull(
            "uid".takeIf { entry.uid != null }, "gid".takeIf { entry.gid != null },
            "ownerName".takeIf { entry.ownerName != null }, "groupName".takeIf { entry.groupName != null },
            "lastAccessed".takeIf { entry.lastAccessed != null }, "statusChanged".takeIf { entry.statusChanged != null },
            "created".takeIf { entry.created != null }, "xattrs".takeIf { entry.xattrs.isNotEmpty() },
            "windowsAttributes".takeIf { entry.windowsAttributes != null },
        )
        if (strict && dropped.isNotEmpty()) {
            throw ArchiveFormatException("ZIP cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
        }
        val method: ZipMethod
        var name = entry.name
        var data = ByteArray(0)
        var source: io.github.yuroyami.archivekodec.codec.ByteSource? = null
        val mode: Int?
        when (entry.type) {
            EntryType.FILE -> {
                method = entry.method?.let { id ->
                    ZipMethod.of(id) ?: throw ArchiveUnsupportedException("ZIP has no method for ${id.name}", entryName = entry.name)
                } ?: ZipMethod.DEFLATED
                if (name.endsWith('/')) throw ArchiveFormatException("ZIP: a file name ends with '/'", entryName = name)
                if (entry.isStreamed && !readWhole) source = entry.openData()
                else data = readAll(entry)
                mode = entry.mode?.let { 0x8000 or it }
            }
            EntryType.DIRECTORY -> {
                method = ZipMethod.STORED
                if (!name.endsWith('/')) name = "$name/"
                mode = entry.mode?.let { 0x4000 or it }
            }
            EntryType.SYMBOLIC_LINK -> {
                method = ZipMethod.STORED
                data = entry.linkTarget!!.encodeToByteArray()
                mode = 0xA000 or (entry.mode ?: 0x1FF)
            }
            else -> throw ArchiveFormatException("ZIP cannot hold a ${entry.type}", entryName = entry.name)
        }
        val options = entry.options
        val spec = FileSpec(name, data, method) {
            lastModifiedEpochSeconds = entry.lastModified?.epochSeconds
            unixMode = mode
            comment = entry.comment
            when {
                method == ZipMethod.DEFLATED && options is DeflateOptions -> deflateOptions = options
                method == ZipMethod.DEFLATED && options is LevelOptions -> deflateOptions = DeflateOptions { level = options.level }
                method == ZipMethod.DEFLATED && options != null ->
                    throw IllegalArgumentException("ZIP: a DEFLATED entry takes DeflateOptions or LevelOptions, not ${options::class.simpleName}")
                method == ZipMethod.STORED && options != null -> throw IllegalArgumentException("ZIP: a STORED entry takes no options")
                else -> this.options = options
            }
        }
        return spec to source
    }

    private fun readAll(entry: EntrySpec): ByteArray {
        entry.data?.let { return it }
        val size = checkedArraySize(entry.size)
        val out = ByteArray(size)
        val source = entry.openData()
        var at = 0
        while (at < size) {
            val n = source.read(out, at, size - at)
            if (n < 0) throw ArchiveFormatException("ZIP: the data of ${describeName(entry.name)} ended after $at of $size bytes", entryName = entry.name)
            at += n
        }
        if (source.read(ByteArray(1), 0, 1) >= 0) {
            throw ArchiveFormatException("ZIP: the data of ${describeName(entry.name)} is longer than its size $size", entryName = entry.name)
        }
        return out
    }

    private fun write(files: List<FileSpec>, archiveComment: ByteArray, encryption: ZipEncryption? = null, codecs: CodecRegistry = METHODS): ByteArray =
        Staged(files, archiveComment, encryption, codecs).writeInOrder()

    /**
     * [entries] written as [writeEntries] writes them, as a [StagedArchiveWrite] whose pieces are
     * the entries: each is compressed on its own, then [StagedArchiveWrite.assemble] lays out the
     * local headers, the data and the central directory. The bytes are [writeEntries]'s, whatever
     * order or threads the pieces are encoded on. archivekodec-parallel encodes them at once.
     *
     * The entries are read and checked here, as [writeEntries] does before writing; each piece is
     * then compressed when it is encoded.
     *
     * @throws ArchiveFormatException as [writeEntries] throws it for names, types and dropped metadata.
     * @throws ArchiveUnsupportedException if the registry has no encoder for an entry's method.
     * @throws IllegalArgumentException if an entry's options do not suit its method, or the comment is invalid.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun staged(entries: List<EntrySpec>, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): StagedArchiveWrite =
        Staged(
            entries.map { fileSpec(it, options.strict, readWhole = true)!!.first },
            options.comment?.let { encodeComment(it, "archive comment") } ?: ByteArray(0),
            null, options.codecs ?: METHODS,
        )

    /** One entry compressed and, when asked, encrypted: what its local header and data need. */
    private class Piece(val crc: Long, val zipMethod: ZipMethod, val comp: ByteArray, val uncompressed: Int)

    @OptIn(io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi::class)
    private class Staged(
        files: List<FileSpec>,
        private val archiveComment: ByteArray,
        private val encryption: ZipEncryption?,
        private val codecs: CodecRegistry,
    ) : StagedArchiveWrite {
        private val prepared: List<PreparedFile>
        private var plannedSize: Long
        private val pieces: Array<Piece?>

        init {
            // Include both headers and the end records before constructing any output.
            var plannedSize = 22L + archiveComment.size + (if (files.size > 0xFFFF) 76 else 0) + files.size.toLong() * 76
            checkedArraySize(plannedSize)
            val prepared = ArrayList<PreparedFile>(files.size)
            for (f in files) {
                val nameBytes = encodeName(f.name)
                // Resolve and check the method before anything is compressed.
                encoderFor(codecs, f.method)?.check(f.options)
                plannedSize += nameBytes.size * 2L + extendedTimestamp(f.lastModifiedEpochSeconds).size * 2L + (f.commentBytes?.size ?: 0) +
                    when {
                        encryption == null -> 0L
                        encryption.zipCrypto -> ZIP_CRYPTO_HEADER.toLong()
                        else -> 2L * AES_EXTRA_SIZE + WinZipAes.overhead(encryption.strength)
                    }
                if (f.method == ZipMethod.STORED) plannedSize += f.payload.size
                checkedArraySize(plannedSize)
                prepared.add(PreparedFile(f, nameBytes))
            }
            this.prepared = prepared
            this.plannedSize = plannedSize
            pieces = arrayOfNulls(prepared.size)
        }

        override val pieceCount: Int get() = prepared.size

        override fun encodePiece(index: Int) {
            val f = prepared[index].spec
            val data = f.payload
            val encryption = encryption
            val encrypt = encryption != null && !f.name.endsWith('/')
            val aes = encrypt && !encryption!!.zipCrypto
            // AE-2 stores no CRC: the authentication code covers the data instead. ZipCrypto keeps it.
            val crc = if (aes) 0L else Crc32.of(data)
            // An empty file of a registry method is stored, as 7-Zip and Info-ZIP write it: 7-Zip
            // reads an empty xz member as data after the end of its payload.
            val zipMethod = if (data.isEmpty() && f.method.code > 8) ZipMethod.STORED else f.method
            val encoder = encoderFor(codecs, zipMethod)
            val compressed = when {
                zipMethod == ZipMethod.STORED -> data
                encoder != null -> encoder.encodeToArray(data, if (zipMethod == ZipMethod.DEFLATED) f.deflateOptions else f.options)
                else -> Deflate.encode(data, f.deflateOptions ?: DeflateOptions.DEFAULT)
            }
            if (f.method != ZipMethod.STORED) checkedArraySize(plannedSize + compressed.size)
            val comp = if (encrypt) {
                val password = encryption!!.password()
                try {
                    if (aes) {
                        WinZipAes.encrypt(encryption.crypto, password, encryption.strength, compressed)
                    } else {
                        val key = password.utf8()
                        try {
                            ZipCrypto(key).encrypt(compressed, encryption.crypto.randomBytes(11), (crc ushr 24).toInt())
                        } finally {
                            key.fill(0)
                        }
                    }
                } finally {
                    password.fill('\u0000')
                }
            } else compressed
            pieces[index] = Piece(crc, zipMethod, comp, data.size)
        }

        override fun assemble(): ByteArray {
            val encryption = encryption
            // Every compressed size, as the one-pass writer counted them, before any output.
            for (index in prepared.indices) {
                val piece = pieces[index] ?: throw IllegalStateException("piece $index of the ZIP write was not encoded")
                if (prepared[index].spec.method != ZipMethod.STORED) plannedSize += piece.comp.size
            }
            checkedArraySize(plannedSize)
            val out = ByteArrayBuilder(1024)
            val recs = ArrayList<Rec>(prepared.size)

            for ((index, file) in prepared.withIndex()) {
                val f = file.spec
                val piece = pieces[index]!!
                val crc = piece.crc
                val zipMethod = piece.zipMethod
                val comp = piece.comp
                val offset = out.size.toLong()
                val nameBytes = file.nameBytes
                val encrypt = encryption != null && !f.name.endsWith('/')
                val aes = encrypt && !encryption!!.zipCrypto
                val method = if (aes) AES_METHOD else zipMethod.code
                val flags = (if (encrypt) UTF8_FLAG or ENCRYPTED_FLAG else UTF8_FLAG) or zipMethod.flags
                val versionNeeded = if (aes) maxOf(51, zipMethod.versionNeeded) else zipMethod.versionNeeded
                val dosDateTime = dosDateTime(f.lastModifiedEpochSeconds)
                val extra = extendedTimestamp(f.lastModifiedEpochSeconds) +
                    (if (aes) aesExtra(encryption!!.strength, zipMethod.code) else ByteArray(0))
                out.le32(ZipFormat.LOC)
                out.le16(versionNeeded)
                out.le16(flags)                    // UTF-8 name, and encryption
                out.le16(method)
                out.le16(dosDateTime and 0xFFFF); out.le16(dosDateTime ushr 16) // DOS time, then date
                out.le32(crc)
                out.le32(comp.size.toLong()); out.le32(piece.uncompressed.toLong())
                out.le16(nameBytes.size)
                out.le16(extra.size)
                out.append(nameBytes)
                out.append(extra)
                out.append(comp)

                recs.add(Rec(nameBytes, method, crc, comp.size.toLong(), piece.uncompressed.toLong(), offset, f, dosDateTime, extra, flags, versionNeeded))
            }

            val cdStart = out.size.toLong()
            for (r in recs) {
                val mode = r.spec.unixMode
                val comment = r.spec.commentBytes ?: ByteArray(0)
                out.le32(ZipFormat.CEN)
                out.le16(versionMadeBy(r.versionNeeded, mode))
                out.le16(r.versionNeeded)
                out.le16(r.flags)                  // UTF-8 name and comment, and encryption
                out.le16(r.method)
                out.le16(r.dosDateTime and 0xFFFF); out.le16(r.dosDateTime ushr 16)
                out.le32(r.crc)
                out.le32(r.comp); out.le32(r.uncomp)
                out.le16(r.nameBytes.size)
                out.le16(r.extra.size)
                out.le16(comment.size)
                out.le16(0)                        // disk start
                out.le16(0)                        // internal attrs
                out.le32(externalAttributes(r.spec.name, mode))
                out.le32(r.offset)
                out.append(r.nameBytes)
                out.append(r.extra)
                out.append(comment)
            }
            val cdSize = out.size.toLong() - cdStart
            val count = recs.size

            // Sizes and offsets fit in a ByteArray's Int range; only the entry count
            // can overflow its classic ZIP field.
            if (count > 0xFFFF) {
                val z64Pos = out.size.toLong()
                out.le32(ZipFormat.Z64_EOCD)
                out.le64(44L)                      // size of remaining record
                out.le16(45); out.le16(45)
                out.le32(0); out.le32(0)           // this disk, cd start disk
                out.le64(count.toLong()); out.le64(count.toLong())
                out.le64(cdSize); out.le64(cdStart)
                out.le32(ZipFormat.Z64_LOC)
                out.le32(0)                        // disk of zip64 eocd
                out.le64(z64Pos)
                out.le32(1)                        // total disks
            }

            out.le32(ZipFormat.EOCD)
            out.le16(0); out.le16(0)
            out.le16(minOf(count, 0xFFFF)); out.le16(minOf(count, 0xFFFF))
            out.le32(cdSize); out.le32(cdStart)
            out.le16(archiveComment.size)
            out.append(archiveComment)
            return out.toByteArray()
        }
    }
}
