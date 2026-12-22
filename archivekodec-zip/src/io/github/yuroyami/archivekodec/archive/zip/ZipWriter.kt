package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.codec.deflate.DeflateEncoding
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.StagedArchiveWrite
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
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
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.DosTime
import io.github.yuroyami.archivekodec.util.checkedArraySize
import io.github.yuroyami.archivekodec.util.le16
import io.github.yuroyami.archivekodec.util.le32
import io.github.yuroyami.archivekodec.util.le64
import kotlin.jvm.JvmField
import kotlin.text.CharacterCodingException

/**
 * ZIP writer for STORE and DEFLATE entries, and Deflate64, bzip2, LZMA, zstd, xz and PPMd through
 * a codec registry ([METHODS] by default; see [ZipMethod]). [write] builds the whole archive in
 * memory; its overload with a sink, and [ZipStreamWriter], write entry by entry, for archives too
 * large for memory. ZIP64 end records are written when the entry count passes 65535. In memory,
 * sizes and offsets cannot reach the ZIP64 boundary, so the member fields stay the classic 32-bit ones.
 *
 * What ZIP keeps of an [EntrySpec]:
 * - Files, directories, and symbolic links as Info-ZIP stores them: Unix mode 0o120777 or the given
 *   mode, the target as stored data. ZIP has no hard links, devices, FIFOs or sockets, so those are
 *   refused.
 * - The name in UTF-8, with bit 11 set in both headers, and at most 65535 bytes of it. Accepted names
 *   keep their exact spelling; a directory gains a trailing slash. Backslashes, leading slashes,
 *   drive or device prefixes in the first nonempty, non-dot component, parent (`..`) components,
 *   ASCII controls and malformed Unicode are refused before anything is compressed.
 * - The modification time, as a UTC DOS time (clamped to 1980 to 2107, odd seconds rounded down) and,
 *   when it fits a signed 32-bit value, as an Info-ZIP extended timestamp, which readers prefer. An
 *   entry without one gets 1980-01-01 00:00:00.
 * - The mode, in the high 16 bits of the external attributes of an entry marked as made on Unix.
 * - The comment, the method ([EntrySpec.method], DEFLATE by default) and its options.
 *
 * It drops the uid and gid, the owner and group names, the access, change and creation times, the
 * extended attributes and the Windows attributes. With [ZipWriteOptions.strict] an entry that sets
 * any of those is refused instead. A sparse file's holes are stored as the zeros they hold.
 *
 * With [ZipWriteOptions.encryption] every file and symbolic link is encrypted; see [ZipEncryption].
 *
 * An empty file whose method is one of the registry's (Deflate64 and up) is written STORED, as
 * 7-Zip and Info-ZIP write empty files.
 *
 * Import this writer directly; it is not reachable from the `ArchiveKodec` object.
 */
public object ZipWriter {

    private class Rec(
        val item: ZipItem,
        val piece: Piece,
        val offset: Long,
        val method: Int,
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
    internal const val ENCRYPTED_FLAG: Int = 0x0001
    internal const val AES_METHOD: Int = 99
    internal const val AES_VERSION: Int = 51
    private const val AES_EXTRA_SIZE = 11
    private const val ZIP_CRYPTO_HEADER = 12

    /** The WinZip AES extra field: AE-2, the key strength and the real compression method. */
    internal fun aesExtra(strength: Int, method: Int): ByteArray = byteArrayOf(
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
     * Write [entries] in memory (see the class description for what ZIP keeps of them). Every name
     * is checked before anything is compressed. Data given as a source is read whole.
     *
     * @throws ArchiveFormatException if a name breaks the rules above, an entry is a type ZIP cannot
     *   hold, its data ends before or runs past its size, or, when strict, it sets metadata ZIP drops.
     * @throws ArchiveUnsupportedException if the registry has no encoder for an entry's method, or
     *   ZIP has no method for it; the message names the module that has one.
     * @throws IllegalArgumentException if an entry's options do not suit its method, or its comment
     *   is not valid Unicode or too long.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(entries: List<EntrySpec>, options: ZipWriteOptions = ZipWriteOptions.DEFAULT): ByteArray =
        Staged(entries, options).writeInOrder()

    /**
     * Write [entries] to [sink] through a [ZipStreamWriter], and return the archive's size. The
     * sizes then follow each entry's data, so the bytes differ from the in-memory [write].
     * Throws as [ZipStreamWriter.put] does.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun write(entries: List<EntrySpec>, sink: ByteSink, options: ZipWriteOptions = ZipWriteOptions.DEFAULT): Long {
        val writer = ZipStreamWriter(sink, options)
        for (entry in entries) writer.put(entry)
        writer.finish()
        return writer.offset
    }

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
        val encoder = codecs.methodEncoder("zip", method.code.toString())
        if (method == ZipMethod.DEFLATED && (encoder == null || (encoder as? EncoderMethod)?.encoder === DeflateEncoding)) return null
        return encoder ?: throw ArchiveUnsupportedException(MethodModules.missingEncoder("ZIP method ${method.code}", method.codec))
    }

    /** Check [entry] and turn it into what its ZIP records hold, without reading its data. */
    internal fun item(entry: EntrySpec, strict: Boolean): ZipItem {
        if (strict) {
            val dropped = listOfNotNull(
                "uid".takeIf { entry.uid != null }, "gid".takeIf { entry.gid != null },
                "ownerName".takeIf { entry.ownerName != null }, "groupName".takeIf { entry.groupName != null },
                "lastAccessed".takeIf { entry.lastAccessed != null }, "statusChanged".takeIf { entry.statusChanged != null },
                "created".takeIf { entry.created != null }, "xattrs".takeIf { entry.xattrs.isNotEmpty() },
                "windowsAttributes".takeIf { entry.windowsAttributes != null },
            )
            if (dropped.isNotEmpty()) {
                throw ArchiveFormatException("ZIP cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
            }
        }
        var name = entry.name
        val method: ZipMethod
        val mode: Int?
        when (entry.type) {
            EntryType.FILE -> {
                method = entry.method?.let { id ->
                    ZipMethod.of(id) ?: throw ArchiveUnsupportedException("ZIP has no method for ${id.name}", entryName = name)
                } ?: ZipMethod.DEFLATED
                if (name.endsWith('/')) throw ArchiveFormatException("ZIP: a file name ends with '/'", entryName = name)
                mode = entry.mode?.let { 0x8000 or it }
            }
            EntryType.DIRECTORY -> {
                method = ZipMethod.STORED
                if (!name.endsWith('/')) name = "$name/"
                mode = entry.mode?.let { 0x4000 or it }
            }
            EntryType.SYMBOLIC_LINK -> {
                method = ZipMethod.STORED
                mode = 0xA000 or (entry.mode ?: 0x1FF)
            }
            else -> throw ArchiveFormatException("ZIP cannot hold a ${entry.type}", entryName = name)
        }
        val options = when (val given = entry.options) {
            null -> null
            else -> when (method) {
                ZipMethod.STORED -> throw IllegalArgumentException("ZIP: a STORED entry takes no options")
                ZipMethod.DEFLATED -> when (given) {
                    is DeflateOptions -> given.also { require(it.dictionary == null) { "ZIP: DEFLATE entries cannot use a preset dictionary" } }
                    is LevelOptions -> DeflateOptions { level = given.level }
                    else -> throw IllegalArgumentException("ZIP: a DEFLATED entry takes DeflateOptions or LevelOptions, not ${given::class.simpleName}")
                }
                else -> given
            }
        }
        return ZipItem(
            entry, name, encodeName(name), method, options, mode,
            entry.comment?.let { encodeComment(it, "entry comment") } ?: ByteArray(0),
            dosDateTime(entry.lastModified?.epochSeconds), extendedTimestamp(entry.lastModified?.epochSeconds),
        )
    }

    /**
     * [entries] written as the in-memory [write] writes them, as a [StagedArchiveWrite] whose pieces
     * are the entries: each is compressed on its own, then [StagedArchiveWrite.assemble] lays out the
     * local headers, the data and the central directory. The bytes are [write]'s, whatever
     * order or threads the pieces are encoded on. archivekodec-parallel encodes them at once.
     *
     * The entries are checked and read here, as [write] does before writing; each piece is
     * then compressed when it is encoded. Throws as [write] does.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun staged(entries: List<EntrySpec>, options: ZipWriteOptions = ZipWriteOptions.DEFAULT): StagedArchiveWrite = Staged(entries, options)

    /** One entry compressed and, when asked, encrypted: what its local header and data need. */
    private class Piece(val crc: Long, val zipMethod: ZipMethod, val comp: ByteArray, val uncompressed: Int)

    @OptIn(ArchiveKodecImplementationApi::class)
    private class Staged(entries: List<EntrySpec>, options: ZipWriteOptions) : StagedArchiveWrite {
        private val archiveComment = options.commentBytes
        private val encryption = options.encryption
        private val codecs = options.codecs ?: METHODS
        private val items: List<ZipItem>
        private val payloads: List<ByteArray>
        private val pieces: Array<Piece?>
        /** The archive's size without the compressed data. */
        private var fixedSize: Long

        init {
            // Include both headers and the end records before constructing any output.
            var fixed = 22L + archiveComment.size + (if (entries.size > 0xFFFF) 76 else 0) + entries.size.toLong() * 76
            checkedArraySize(fixed)
            items = entries.map { entry ->
                val item = item(entry, options.strict)
                // Resolve and check the method before anything is compressed.
                encoderFor(codecs, item.method)?.check(item.options)
                fixed += item.nameBytes.size * 2L + item.timestamp.size * 2L + item.comment.size + when {
                    encryption == null || item.isDirectory -> 0L
                    encryption.zipCrypto -> ZIP_CRYPTO_HEADER.toLong()
                    else -> 2L * AES_EXTRA_SIZE + WinZipAes.overhead(encryption.strength)
                }
                checkedArraySize(fixed + if (item.method == ZipMethod.STORED) maxOf(0L, item.size) else 0L)
                item
            }
            payloads = items.map { it.readData() }
            fixedSize = fixed
            pieces = arrayOfNulls(items.size)
        }

        override val pieceCount: Int get() = items.size

        override fun encodePiece(index: Int) {
            val item = items[index]
            val data = payloads[index]
            val cipher = encryption.takeIf { !item.isDirectory }
            // AE-2 stores no CRC: the authentication code covers the data instead. ZipCrypto keeps it.
            val crc = if (cipher != null && !cipher.zipCrypto) 0L else Crc32.of(data)
            // An empty file of a registry method is stored, as 7-Zip and Info-ZIP write it: 7-Zip
            // reads an empty xz member as data after the end of its payload.
            val method = if (data.isEmpty() && item.method.code > 8) ZipMethod.STORED else item.method
            val encoder = encoderFor(codecs, method)
            val compressed = when {
                method == ZipMethod.STORED -> data
                encoder != null -> encoder.encodeToArray(data, item.options)
                else -> Deflate.encode(data, item.options as DeflateOptions? ?: DeflateOptions.DEFAULT)
            }
            checkedArraySize(fixedSize + compressed.size)
            pieces[index] = Piece(crc, method, if (cipher == null) compressed else cipher.encrypt(compressed, (crc ushr 24).toInt()), data.size)
        }

        override fun assemble(): ByteArray {
            // Every compressed size before any output. The ciphers' overhead is in both, so this is an upper bound.
            var total = fixedSize
            for (index in items.indices) {
                val piece = pieces[index] ?: throw IllegalStateException("piece $index of the ZIP write was not encoded")
                total += piece.comp.size
            }
            checkedArraySize(total)
            val out = ByteArrayBuilder(checkedArraySize(total))
            val recs = ArrayList<Rec>(items.size)

            for ((index, item) in items.withIndex()) {
                val piece = pieces[index]!!
                val offset = out.size.toLong()
                val cipher = encryption.takeIf { !item.isDirectory }
                val aes = cipher != null && !cipher.zipCrypto
                val method = if (aes) AES_METHOD else piece.zipMethod.code
                val flags = UTF8_FLAG or piece.zipMethod.flags or if (cipher != null) ENCRYPTED_FLAG else 0
                val versionNeeded = if (aes) maxOf(AES_VERSION, piece.zipMethod.versionNeeded) else piece.zipMethod.versionNeeded
                val extra = if (aes) item.timestamp + aesExtra(cipher!!.strength, piece.zipMethod.code) else item.timestamp
                out.le32(ZipFormat.LOC)
                out.le16(versionNeeded)
                out.le16(flags)                    // UTF-8 name, and encryption
                out.le16(method)
                out.le16(item.dosDateTime and 0xFFFF); out.le16(item.dosDateTime ushr 16) // DOS time, then date
                out.le32(piece.crc)
                out.le32(piece.comp.size.toLong()); out.le32(piece.uncompressed.toLong())
                out.le16(item.nameBytes.size)
                out.le16(extra.size)
                out.append(item.nameBytes)
                out.append(extra)
                out.append(piece.comp)
                recs.add(Rec(item, piece, offset, method, extra, flags, versionNeeded))
            }

            val cdStart = out.size.toLong()
            for (r in recs) {
                val item = r.item
                out.le32(ZipFormat.CEN)
                out.le16(versionMadeBy(r.versionNeeded, item.unixMode))
                out.le16(r.versionNeeded)
                out.le16(r.flags)                  // UTF-8 name and comment, and encryption
                out.le16(r.method)
                out.le16(item.dosDateTime and 0xFFFF); out.le16(item.dosDateTime ushr 16)
                out.le32(r.piece.crc)
                out.le32(r.piece.comp.size.toLong()); out.le32(r.piece.uncompressed.toLong())
                out.le16(item.nameBytes.size)
                out.le16(r.extra.size)
                out.le16(item.comment.size)
                out.le16(0)                        // disk start
                out.le16(0)                        // internal attrs
                out.le32(externalAttributes(item.name, item.unixMode))
                out.le32(r.offset)
                out.append(item.nameBytes)
                out.append(r.extra)
                out.append(item.comment)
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

/** An [entry] checked by [ZipWriter.item]: what its local header and central directory record hold. */
internal class ZipItem(
    entry: EntrySpec,
    val name: String,
    val nameBytes: ByteArray,
    val method: ZipMethod,
    /** The method's options: DeflateOptions, or null, for DEFLATE. */
    val options: CodecOptions?,
    val unixMode: Int?,
    val comment: ByteArray,
    val dosDateTime: Int,
    /** The extended timestamp extra field, or empty. */
    val timestamp: ByteArray,
) {
    val isDirectory: Boolean = entry.type == EntryType.DIRECTORY
    private val linkTarget: ByteArray? = if (entry.type == EntryType.SYMBOLIC_LINK) entry.linkTarget!!.encodeToByteArray() else null

    /** The number of data bytes, or [EntrySpec.UNKNOWN_SIZE]. */
    val size: Long = linkTarget?.size?.toLong() ?: entry.size

    /** Dropped once the data is taken: a writer keeps its items until the central directory. */
    private var entry: EntrySpec? = entry

    /** The member's data whole, once: a file's, or a symbolic link's target. */
    fun readData(): ByteArray = linkTarget ?: entry!!.readData("ZIP").also { entry = null }

    /** The member's data, once: a file's, or a symbolic link's target. */
    fun openData(): ByteSource = linkTarget?.let { ByteSource.of(it) } ?: entry!!.openData().also { entry = null }
}
