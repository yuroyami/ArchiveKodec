package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.archive.asByteSource
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.HeaderMatcher
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.archive.u8
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.CrcMismatchListener
import io.github.yuroyami.archivekodec.archive.CrcPolicy
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.ConcatenatedSource
import io.github.yuroyami.archivekodec.archive.VolumeResolver
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.readEntryChecked
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.readFullyInto
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.MethodModules
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.codec.Store
import io.github.yuroyami.archivekodec.codec.deflate.DeflateDecoding
import io.github.yuroyami.archivekodec.codec.deflate.Deflate64Decoding
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.codec.deflate.InflateException
import io.github.yuroyami.archivekodec.crypto.ArchiveEncryption
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.archive.zip.WinZipAes
import io.github.yuroyami.archivekodec.archive.zip.ZipCrypto
import io.github.yuroyami.archivekodec.crypto.utf8
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.readI64Le
import io.github.yuroyami.archivekodec.util.DosTime
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider

/**
 * ZIP reader over a seekable [RandomAccessSource] (+ZIP64). Reads the central
 * directory at the tail (the authoritative record). [entries] reads that record only;
 * [read] checks the entry's local header against it (name, method, encryption flags and
 * extent), so a mismatch fails that entry and not the listing.
 * Prepended launchers and self-extracting prefixes are supported in ZIP and
 * ZIP64; stored relative offsets are reconciled with physical source positions.
 * Filename comparison uses exact stored bytes. Bit 11 selects strict UTF-8;
 * otherwise valid Unicode Path metadata takes precedence over [nameDecoder]
 * (CP437 by default). Conflicting valid Unicode names are malformed.
 * Masked local headers with
 * central-directory encryption are unsupported. By default this reader decodes STORE (0),
 * DEFLATE (8), Deflate64 (9), bzip2 (12), LZMA (14), Zstandard (93, and the deprecated 20), xz (95) and PPMd (98).
 * It always decodes the legacy methods Shrink (1), Reduce (2 to 5) and Implode (6), which
 * only ZIP uses, unless [codecs] binds their numbers to a decoder of its own.
 * Supply [codecs] to add methods or replace engines. Other
 * methods appear in [entries], but [read] throws when no decoder is registered.
 * [ArchiveEntry.zipMethod] preserves the numeric method; unbound methods use a
 * `zip-method-N` codec identifier instead of STORE. Encryption flags or method 99
 * set [ArchiveEntry.isEncrypted] and [ArchiveEntry.encryption]. With a password from
 * [ArchiveOpenOptions.password], ZipCrypto and WinZip AES members are decrypted. WinZip AES
 * uses [ArchiveOpenOptions.crypto], and its authentication code is checked before any
 * decompression. A WinZip AES entry reports its underlying compression codec.
 * PKWARE strong encryption is refused.
 *
 * Split archives (`zip -s`: `name.z01`, `name.z02`, ... then `name.zip`, each disk starting
 * where the previous one stops) and byte splits (`name.zip.001`, `name.zip.002`, ...) are read
 * through [ArchiveOpenOptions.volumes]. Open a split archive on its last part, `name.zip`,
 * whose end record names the disks: volume `i` of the resolver is disk `i - 1`, `name.zNN`
 * with `NN = i`. Open a byte split on its first part; the reader joins the parts that follow
 * when that part has no end record. Both are read as one [ConcatenatedSource], with each disk
 * number and disk-relative offset of the central directory mapped into it. Without a
 * resolver, an archive whose end record names other disks is refused as before.
 *
 * An entry whose sizes and CRC-32 appear only in the data descriptor after its data (flag
 * bit 3 with zeros in the central directory) lists with a size and compressed size of -1 and
 * no CRC-32. The first read finds its end from the data: a stored entry by a scan for the
 * descriptor, a DEFLATE entry by the end of its stream. Only stored, DEFLATE and Deflate64 entries that
 * are not encrypted can be read this way.
 *
 * Security: local-header and compressed-data extents must be disjoint and end
 * before the central directory. Records that share one local header must agree on the
 * method, flags and sizes, and each read of one counts as its own read;
 * [read] enforces [ArchiveLimits] (size + ratio) and verifies
 * the central-directory output size and stored CRC-32, as [ArchiveOpenOptions.crcPolicy] says. Listing refuses unsafe names
 * when [ArchiveOpenOptions.rejectUnsafeNames] is on; names keep their stored spelling, so
 * join [io.github.yuroyami.archivekodec.security.PathGuard.sanitize]'s result when writing to disk.
 * [limits] caps the listing count and supplies the default policy for each read.
 *
 * Owns the supplied source; close this reader to release it, including after a
 * failed operation. This reader is not thread-safe. Keep it on one thread or
 * externally serialize all access, including [close]. The list from [entries]
 * must be treated as read-only; it may share the reader's cached metadata.
 */
public class ZipReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits

    /** Decoder bindings of this reader; custom codecs must enforce the supplied limits. */
    public val codecs: CodecRegistry = options.codecs ?: METHODS
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.CP437
    private val passwords: ArchivePasswordProvider? = options.password
    private val crypto: CryptoProvider = options.crypto ?: BuiltInCryptoProvider
    private val crcPolicy: CrcPolicy = options.crcPolicy
    private val crcListener: CrcMismatchListener? = options.crcMismatchListener

    /** The other volumes of a split or byte-split archive. */
    private val volumes: VolumeResolver? = options.volumes

    /** True once the disks of a split archive are joined, so a listing retried after a failure maps them again. */
    private var joinedDisks = false

    /** How one read treats a CRC-32 mismatch; [mismatch] records one that did not throw. */
    private class CrcCheck(val mode: CrcMode) {
        var mismatch = false
    }

    private enum class CrcMode { STRICT, LENIENT, REPORT }

    private fun crcCheck() = CrcCheck(if (crcPolicy == CrcPolicy.LENIENT) CrcMode.LENIENT else CrcMode.STRICT)

    private class Member(
        val entry: ArchiveEntry,
        val nameBytes: ByteArray,
        val method: Int,
        val flags: Int,
        /** The valid Unicode Path name of the central directory, or null. */
        val unicodeName: String?,
        /** The WinZip AES extra field of a member with method 99, when it is valid. */
        val aes: ZipExtra.Aes? = null,
        /** The name in the local header; another record's name when two records share one header. */
        val localNameBytes: ByteArray = nameBytes,
        /** True when only the data descriptor after the data gives the sizes and the CRC-32. */
        val sizedByDescriptor: Boolean = false,
        // What the data must match: the values of [entry], or those of the descriptor.
        val size: Long = entry.size,
        val compressedSize: Long = entry.compressedSize,
        val crc32: Long? = entry.crc32,
    ) {
        /** The method of the data itself, inside any WinZip AES layer. */
        val dataMethod: Int get() = aes?.method ?: method

        /** This member with the values its [descriptor] gives. */
        fun with(descriptor: Descriptor) = Member(
            entry, nameBytes, method, flags, unicodeName, aes, localNameBytes, sizedByDescriptor = false,
            descriptor.size, descriptor.compressed, descriptor.crc,
        )
    }

    /** A data descriptor's fields: the CRC-32, the compressed size and the size. */
    private class Descriptor(val crc: Long, val compressed: Long, val size: Long)

    /** The descriptors found so far, by local header offset, so each is looked for once. */
    private val descriptors = HashMap<Long, Descriptor>()

    /** A member ready to decode: its headers agree and its data is decrypted, or is as it is read. */
    private class Opened(
        val member: Member,
        val dataStart: Long,
        val binding: MethodDecoder?,
        val codec: Decoder?,
        /** The compressed data in memory, for a read to an array. */
        val data: ByteArray?,
        /** The compressed data as it is read, for the other reads. */
        val source: ByteSource?,
        private val keys: WinZipAes.Keys?,
    ) : AutoCloseable {
        override fun close() { keys?.close() }
    }

    private class Directory(
        val entries: List<ArchiveEntry>,
        /** The member of each entry, in listing order. */
        val members: List<Member>,
        val byName: Map<String, ArchiveEntry>,
        /** The distinct local header offsets, sorted. */
        val headerOffsets: LongArray,
        val directoryStart: Long,
    ) {
        fun memberOf(owner: Any, listed: ArchiveEntry): Member = members[listed.slotIn(owner)]

        /** Where the entry whose local header is at [localOffset] must end: the next local header or the directory. */
        fun boundaryAfter(localOffset: Long): Long = boundaryAfter(headerOffsets, directoryStart, localOffset)
    }

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "ZipReader(source=$ownedSource)"

    override val format: ArchiveFormat = ArchiveFormat.ZIP

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    private fun directory(): Directory = ownedSource.metadata { parseCentralDirectory() }

    @Throws(ArchiveException::class)
    override fun close(): Unit = ownedSource.close()

    /**
     * Read an entry this reader listed, or an unchanged copy of one; altered metadata
     * and entries from elsewhere are rejected.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveClosedException if the reader is closed.
     * @throws ArchiveFormatException for an entry this reader did not list, changed entry metadata, malformed headers, failed integrity checks,
     *   or malformed or truncated compressed data. For such data the codec's own exception, for example
     *   [io.github.yuroyami.archivekodec.codec.deflate.InflateException], is the cause.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException for an unsupported encryption scheme, ZIP method or feature.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException if an output or compression-ratio limit is exceeded.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException if the result cannot fit in one ByteArray.
     * @throws ArchiveException if the underlying source or directory listing reports another archive failure.
     */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ZIP")
        return withEntryContext(listed.name, listed.dataOffset) {
            prepare(directory.memberOf(this, listed), limits, inMemory = true).use { decode(it, limits) }
        }
    }

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long = readTo(entry, sink, limits, crcCheck())

    /**
     * True when [entry] decodes whole and matches its CRC-32, or has none, and false when its
     * CRC-32 does not match. The bytes are not kept: members whose sizes are in the central
     * directory stream through the check, their input read as the decoder needs it, so memory
     * grows with neither side. Members sized only by a data descriptor are decoded whole first.
     *
     * @throws ArchiveException for the other failures documented by [read].
     */
    @Throws(ArchiveException::class)
    public fun verify(entry: ArchiveEntry, limits: ArchiveLimits = this.limits): Boolean {
        val check = CrcCheck(CrcMode.REPORT)
        readTo(entry, ByteSink { _, _, _ -> }, limits, check)
        return !check.mismatch
    }

    /** Check whether [entry] matches its CRC-32 with this reader's [limits]; see the overload with limits. */
    @Throws(ArchiveException::class)
    public fun verify(entry: ArchiveEntry): Boolean = verify(entry, limits)

    @Throws(ArchiveException::class)
    override fun entry(name: String): ArchiveEntry? = directory().byName[name]

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun readPrefix(entry: ArchiveEntry, maxBytes: Int, limits: ArchiveLimits): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative, not $maxBytes" }
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ZIP")
        val member = directory.memberOf(this, listed)
        // A prefix that covers the whole entry is the whole read, with all its checks.
        if (member.sizedByDescriptor && !listed.isEncrypted) {
            if (maxBytes == 0) return ByteArray(0)
            return withEntryContext(listed.name, listed.dataOffset) { descriptorPrefix(member, maxBytes, limits) } ?: read(listed, limits)
        }
        if (maxBytes >= listed.size) return read(listed, limits)
        if (maxBytes == 0) return ByteArray(0)
        if (plainDecoder(codecs, member.dataMethod) == null) return super.readPrefix(listed, maxBytes, limits)
        return open(listed, limits).use { it.readUpTo(maxBytes) }
    }

    /**
     * The first [maxBytes] of a member whose descriptor alone gives its size, without looking for
     * that descriptor. Null when the member may end within them; the whole read then checks it.
     */
    private fun descriptorPrefix(member: Member, maxBytes: Int, limits: ArchiveLimits): ByteArray? {
        val source = ownedSource.source
        val dataStart = locate(member)
        val available = directory().boundaryAfter(member.entry.dataOffset) - dataStart
        val decoder = descriptorDecoder(member)
        limits.checkOutputSize(maxBytes.toLong())
        if (decoder === Store) {
            if (available <= maxBytes + DESCRIPTOR_MAX || storedDescriptor(member, dataStart, maxBytes + DESCRIPTOR_MAX) != null) return null
            return source.readFullyChecked(dataStart, maxBytes.toLong())
        }
        return try {
            // One byte more shows that the member goes on.
            decoder.source(source.asByteSource(dataStart, available), limits).use { it.readUpTo(maxBytes + 1) }
                .takeIf { it.size > maxBytes }?.copyOf(maxBytes)
        } catch (_: ArchiveException) {
            null
        }
    }

    /** Up to [count] bytes, fewer only where the data ends. */
    private fun ByteSource.readUpTo(count: Int): ByteArray {
        var out = ByteArray(minOf(count, 1 shl 16))
        var size = 0
        while (size < count) {
            if (size == out.size) out = out.copyOf(minOf(count.toLong(), size * 2L).toInt())
            val n = read(out, size, out.size - size)
            if (n < 0) break
            size += n
        }
        return if (size == out.size) out else out.copyOf(size)
    }

    private fun readTo(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits, check: CrcCheck): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ZIP")
        return withEntryContext(listed.name, listed.dataOffset) {
            prepare(directory.memberOf(this, listed), limits, inMemory = false).use { decode(it, sink, limits, check) }
        }
    }

    /**
     * Open [entry] to read its data piece by piece. It is decrypted and decoded as the caller
     * reads; its size and CRC-32 are checked by the read that reaches the end. A member whose
     * method has a ZIP framing of its own, such as LZMA, is read whole first.
     */
    @Throws(ArchiveException::class)
    override fun open(entry: ArchiveEntry, limits: ArchiveLimits): ByteSource {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ZIP")
        val member = directory.memberOf(this, listed)
        val codec = plainDecoder(codecs, member.dataMethod) ?: return super.open(listed, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            val opened = prepare(member, limits, inMemory = false)
            val plain = opened.source!!
            MemberSource(opened, if (codec === Store) plain else codec.source(plain, unboundedRatio(limits)))
        }
    }

    /** Output is held to the declared size, whose ratio [prepare] checks, so a decoder's running ratio check adds nothing. */
    private fun unboundedRatio(limits: ArchiveLimits) = limits.copy { maxCompressionRatio = Int.MAX_VALUE }

    /** The output of a member's decoder, held to the member's size and CRC-32. */
    private inner class MemberSource(private val opened: Opened, private val decoded: ByteSource) : ByteSource {
        private val crc = Crc32()
        private var count = 0L
        private var ended = false

        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (ended) return -1
            if (length == 0) return 0
            return withPasswordHint(opened) {
                val n = inData(opened) { decoded.read(into, offset, length) }
                if (n > 0) {
                    count += n
                    checkGrowth(opened, count)
                    crc.update(into, offset, n)
                    n
                } else {
                    ended = true
                    checkEnd(opened, count, crc.value(), crcCheck())
                    -1
                }
            }
        }

        override fun close() {
            ended = true
            opened.use { decoded.close() }
        }
    }

    /**
     * Apply [check]'s mode to a CRC-32 mismatch: throw, tell the listener, or record it. ZipCrypto
     * stays strict under [CrcPolicy.LENIENT], since a mismatch there is how a wrong password shows.
     */
    private fun checkCrc(check: CrcCheck, member: Member, expected: Long, actual: Long, dataStart: Long) {
        if (expected == actual) return
        val entry = member.entry
        val strict = check.mode == CrcMode.STRICT ||
            (check.mode == CrcMode.LENIENT && entry.encryption == ArchiveEncryption.ZIP_CRYPTO_INSECURE)
        if (strict) throw ArchiveFormatException("ZIP: CRC-32 mismatch", dataStart, entry.name)
        check.mismatch = true
        if (check.mode == CrcMode.LENIENT) crcListener?.onMismatch(entry, expected, actual)
    }

    /** Run a decoder; the offsets of its errors count from the start of the data. */
    private inline fun <T> inData(opened: Opened, block: () -> T): T = try {
        block()
    } catch (error: ArchiveException) {
        throw error.withEntryContext(opened.member.entry.name, opened.dataStart, relativeOffset = true)
    }

    /**
     * ZipCrypto has no authentication, so a wrong password that passes its one-byte check
     * surfaces as undecodable data or a CRC-32 mismatch: report that as a password problem.
     */
    private inline fun <T> withPasswordHint(opened: Opened, block: () -> T): T = try {
        block()
    } catch (error: ArchiveException) {
        val zipCrypto = opened.member.entry.encryption == ArchiveEncryption.ZIP_CRYPTO_INSECURE
        if (!zipCrypto || error is DecompressionBombException || error is ArchivePasswordException) throw error
        throw ArchivePasswordException("ZIP: wrong password or corrupt data", opened.dataStart, opened.member.entry.name, error)
    }

    private fun checkGrowth(opened: Opened, count: Long) {
        if (count > opened.member.size) {
            throw ArchiveFormatException("ZIP: output passes the declared size ${opened.member.size}", opened.dataStart, opened.member.entry.name)
        }
    }

    /** Check the whole output's size and CRC-32. */
    private fun checkEnd(opened: Opened, count: Long, crc: Long, check: CrcCheck) {
        val member = opened.member
        if (count != member.size) {
            throw ArchiveFormatException("ZIP: output size $count differs from declared size ${member.size}", opened.dataStart, member.entry.name)
        }
        // WinZip AE-2 stores no CRC; its authentication code covers the data instead.
        if (member.aes?.version != 2) member.crc32?.let { expected -> checkCrc(check, member, expected, crc, opened.dataStart) }
    }

    /** Check [member]'s local header and refuse what cannot be read; returns where its data starts. */
    private fun locate(member: Member): Long {
        val entry = member.entry
        val dataStart = validateLocalHeader(member, ownedSource.source.readFully(entry.dataOffset, 30), ownedSource.source)
        if (entry.isEncrypted && (entry.encryption == null || entry.encryption == ArchiveEncryption.UNSUPPORTED)) {
            throw ArchiveUnsupportedException("ZIP: this encryption scheme is not supported", encryptionField(member), entry.name)
        }
        if (member.flags and 0x20 != 0) {
            throw ArchiveUnsupportedException("ZIP compressed patched data is not supported", entry.dataOffset + 6, entry.name)
        }
        return dataStart
    }

    /** The local header field that says how [member] is encrypted: the method for WinZip AES, else the flags. */
    private fun encryptionField(member: Member): Long = member.entry.dataOffset + if (member.method == 99) 8 else 6

    /**
     * Check the headers and limits of [listed], find its descriptor if only that gives its size,
     * and undo its encryption. With [inMemory] the compressed data is read whole. Otherwise it is
     * read and decrypted as a decoder asks for it. A WinZip AES member's authentication code is
     * then checked over the whole ciphertext first, in a pass of its own, so nothing is decrypted
     * unless it matches.
     */
    private fun prepare(listed: Member, limits: ArchiveLimits, inMemory: Boolean): Opened {
        val dataStart = locate(listed)
        val member = if (listed.sizedByDescriptor) listed.with(descriptor(listed, dataStart, limits)) else listed
        val entry = member.entry
        val source = ownedSource.source
        limits.checkOutputSize(member.size)
        limits.checkRatio(member.compressedSize, member.size)
        val method = member.dataMethod
        // A method binding knows ZIP's own framing of the method; a plain decoder reads the data as it is.
        val binding = binding(codecs, method)
        val codec = if (binding != null) null else plainDecoder(codecs, method)
            ?: throw ArchiveUnsupportedException(missingMethod(method), entry.dataOffset + 8, entry.name)
        fun checkStored(plainSize: Long) {
            if (method == 0 && plainSize != member.size) {
                throw ArchiveFormatException("ZIP: stored compressed size $plainSize differs from output size ${member.size}", dataStart, entry.name)
            }
        }
        // Stored data is the result itself; too large for an array is a size error.
        fun load() = if (method == 0) source.readEntryChecked(dataStart, member.compressedSize) else source.readFullyChecked(dataStart, member.compressedSize)
        if (!entry.isEncrypted) {
            checkStored(member.compressedSize)
            return if (inMemory) Opened(member, dataStart, binding, codec, load(), null, null)
            else Opened(member, dataStart, binding, codec, null, source.asByteSource(dataStart, member.compressedSize), null)
        }
        // Ask for the password before reading any ciphertext.
        val password = passwords?.password(entry.name)?.copyOf() // wipe our copy, never the provider's array
            ?: throw ArchivePasswordException("ZIP: entry is encrypted and no password was supplied", encryptionField(member), entry.name)
        val aes = member.aes
        var keys: WinZipAes.Keys? = null
        try {
            if (aes != null && password.isEmpty()) {
                throw ArchivePasswordException("ZIP: entry is encrypted with WinZip AES and the password is empty", encryptionField(member), entry.name)
            }
            val overhead = if (aes != null) WinZipAes.overhead(aes.strength) else 12
            val plainSize = member.compressedSize - overhead
            if (inMemory) {
                val stored = load()
                val data = try {
                    if (aes != null) WinZipAes.decrypt(crypto, password, aes.strength, stored)
                    else zipCrypto(password).decrypt(stored, headerCheck(member), timeCheck(member))
                } catch (error: ArchiveException) {
                    throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
                }
                checkStored(plainSize)
                return Opened(member, dataStart, binding, codec, data, null, null)
            }
            val plain = if (aes == null) zipCryptoSource(member, password, dataStart) else {
                val head = WinZipAes.headSize(aes.strength)
                val cipherStart = dataStart + head
                if (plainSize < 0) throw ArchiveFormatException("ZIP: WinZip AES data is shorter than its salt and tag", dataStart, entry.name)
                val opened = try {
                    WinZipAes.open(crypto, password, aes.strength, source.readFullyChecked(dataStart, head.toLong()))
                } catch (error: ArchiveException) {
                    throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
                }
                keys = opened
                val tag = authenticate(opened, cipherStart, plainSize, dataStart, entry.name)
                aesSource(opened, cipherStart, plainSize, tag, dataStart, entry.name)
            }
            checkStored(plainSize)
            return Opened(member, dataStart, binding, codec, null, plain, keys).also { keys = null }
        } finally {
            password.fill('\u0000')
            keys?.close()
        }
    }

    private fun zipCrypto(password: CharArray): ZipCrypto {
        val utf8 = password.utf8()
        return try { ZipCrypto(utf8) } finally { utf8.fill(0) }
    }

    /** What the last byte of a ZipCrypto header must be: the CRC-32's high byte. */
    private fun headerCheck(member: Member): Int = ((member.crc32 ?: 0L) ushr 24).toInt() and 0xFF

    /** What it may be instead when a descriptor follows the data: the high byte of the local header's time. */
    private fun timeCheck(member: Member): Int? =
        if (member.flags and 0x08 != 0) readU16Le(ownedSource.source.readFully(member.entry.dataOffset + 10, 2), 0) ushr 8 else null

    /** ZipCrypto: test the password on the 12-byte header, then decrypt the payload as it is read. */
    private fun zipCryptoSource(member: Member, password: CharArray, dataStart: Long): ByteSource {
        val entry = member.entry
        if (member.compressedSize < 12) throw ArchiveFormatException("ZIP: encrypted data is shorter than its 12-byte header", dataStart, entry.name)
        val source = ownedSource.source
        val cipher = zipCrypto(password)
        try {
            cipher.header(source.readFullyChecked(dataStart, 12), headerCheck(member), timeCheck(member))
        } catch (error: ArchiveException) {
            throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
        }
        val payload = source.asByteSource(dataStart + 12, member.compressedSize - 12)
        return ByteSource { into, offset, length ->
            val n = payload.read(into, offset, length)
            if (n > 0) cipher.decryptInPlace(into, offset, n)
            n
        }
    }

    /**
     * Check a WinZip AES member's authentication code over its ciphertext, read in pieces, and
     * return the tag, which [aesSource] checks again over the bytes it decrypts.
     */
    private fun authenticate(keys: WinZipAes.Keys, cipherStart: Long, cipherLength: Long, dataStart: Long, name: String): ByteArray {
        val source = ownedSource.source
        try {
            val piece = ByteArray(minOf(cipherLength, AES_PIECE.toLong()).toInt())
            var done = 0L
            while (done < cipherLength) {
                val n = minOf(piece.size.toLong(), cipherLength - done).toInt()
                source.readFullyInto(cipherStart + done, piece, n)
                keys.authenticate(piece, 0, n)
                done += n
            }
            val tag = source.readFullyChecked(cipherStart + cipherLength, WinZipAes.TAG_SIZE.toLong())
            keys.check(tag)
            return tag
        } catch (error: ArchiveException) {
            throw error.withEntryContext(name, dataStart, relativeOffset = true)
        }
    }

    /**
     * WinZip AES ciphertext decrypted a piece at a time, each piece whole blocks of the keystream.
     * The source may return other bytes than [authenticate] read, so the authentication code is
     * computed again over the bytes decrypted here and checked before the last piece is released.
     */
    private fun aesSource(keys: WinZipAes.Keys, cipherStart: Long, cipherLength: Long, tag: ByteArray, dataStart: Long, name: String): ByteSource {
        val source = ownedSource.source
        val buffer = ByteArray(minOf(cipherLength, AES_PIECE.toLong()).toInt())
        var decrypted = 0L
        var at = 0
        var end = 0
        return ByteSource { into, offset, length ->
            if (at == end) {
                if (decrypted == cipherLength) return@ByteSource -1
                val n = minOf(buffer.size.toLong(), cipherLength - decrypted).toInt()
                source.readFullyInto(cipherStart + decrypted, buffer, n)
                keys.authenticate(buffer, 0, n)
                if (decrypted + n == cipherLength) checkAgain(keys, tag, dataStart, name)
                keys.crypt(buffer, 0, n, decrypted)
                decrypted += n
                at = 0
                end = n
            }
            val n = minOf(length, end - at)
            buffer.copyInto(into, offset, at, at + n)
            at += n
            n
        }
    }

    private fun checkAgain(keys: WinZipAes.Keys, tag: ByteArray, dataStart: Long, name: String) {
        try {
            keys.check(tag)
        } catch (error: ArchiveException) {
            throw error.withEntryContext(name, dataStart, relativeOffset = true)
        }
    }

    /** Decode [opened]'s data to [sink] as the decoder produces it, and check the size and CRC-32. */
    private fun decode(opened: Opened, sink: ByteSink, limits: ArchiveLimits, check: CrcCheck): Long = withPasswordHint(opened) {
        val member = opened.member
        val plain = opened.source!!
        val crc = Crc32()
        var count = 0L
        val checked = ByteSink { bytes, offset, length ->
            count += length
            // Relative to the data, like the decoder's own errors.
            if (count > member.size) throw ArchiveFormatException("ZIP: output passes the declared size ${member.size}", 0)
            crc.update(bytes, offset, length)
            sink.write(bytes, offset, length)
        }
        val relaxed = unboundedRatio(limits)
        inData(opened) {
            val codec = opened.codec
            when {
                codec == null -> opened.binding!!.decode(input(opened, relaxed, plain), checked)
                codec === Store -> {
                    val chunk = ByteArray(member.size.coerceIn(1L, 1L shl 20).toInt())
                    while (true) {
                        val n = plain.read(chunk, 0, chunk.size)
                        if (n < 0) break
                        checked.write(chunk, 0, n)
                    }
                }
                codec === DeflateDecoding || codec === Deflate64Decoding -> {
                    // The expected size keeps the buffer of a small member small.
                    val input = SourceBuffer(plain)
                    val output = Inflate.Output(relaxed, Int.MAX_VALUE, expectedSize = member.size, sink = checked, reserveInputSize = false)
                    Inflate.inflateFrom(input, output, deflate64 = codec === Deflate64Decoding)
                    if (!input.atEnd()) throw ArchiveFormatException("deflate: trailing bytes after stream", input.streamPosition)
                    output.finish()
                }
                else -> codec.decompress(plain, checked, relaxed)
            }
        }
        checkEnd(opened, count, crc.value(), check)
        count
    }

    /** Decode [opened]'s data to an array, and check the size and CRC-32. */
    private fun decode(opened: Opened, limits: ArchiveLimits): ByteArray = withPasswordHint(opened) {
        val member = opened.member
        val data = opened.data!!
        val out = inData(opened) {
            val codec = opened.codec
            when {
                codec == null -> opened.binding!!.decodeToArray(input(opened, limits, ByteSource.of(data)))
                codec === DeflateDecoding -> Inflate.inflateExact(data, limits, member.size)
                codec === Deflate64Decoding -> Inflate.inflateExact(data, limits, member.size, deflate64 = true)
                // The data was read for this call; no source storage is shared.
                codec === Store -> data
                else -> codec.decompress(data, limits)
            }
        }
        limits.checkOutputSize(out.size.toLong())
        limits.checkRatio(member.compressedSize, out.size.toLong())
        checkEnd(opened, out.size.toLong(), if (member.crc32 == null) 0 else Crc32.of(out), crcCheck())
        out
    }

    private fun input(opened: Opened, limits: ArchiveLimits, data: ByteSource): MethodInput {
        val method = opened.member.dataMethod
        return MethodInput("zip", method.toString(), ZipLegacy.properties(method, opened.member.flags), opened.member.size, limits, data)
    }

    /** The decoder of a [member] that its descriptor alone sizes: one that knows where the data ends. */
    private fun descriptorDecoder(member: Member): Decoder {
        val entry = member.entry
        if (entry.isEncrypted) {
            throw ArchiveUnsupportedException("ZIP: an encrypted entry sized only by its data descriptor is not supported", entry.dataOffset + 6, entry.name)
        }
        val builtIn = when (member.method) {
            0 -> Store
            8 -> DeflateDecoding
            9 -> Deflate64Decoding
            else -> null
        }
        if (builtIn == null || plainDecoder(codecs, member.method) !== builtIn) {
            throw ArchiveUnsupportedException("ZIP method ${member.method} cannot be read without its sizes", entry.dataOffset + 8, entry.name)
        }
        return builtIn
    }

    /** The descriptor after [member]'s data: found by a scan of stored data, or where a DEFLATE stream ends. */
    private fun descriptor(member: Member, dataStart: Long, limits: ArchiveLimits): Descriptor {
        val entry = member.entry
        return descriptors.getOrPut(entry.dataOffset) {
            val available = directory().boundaryAfter(entry.dataOffset) - dataStart
            if (descriptorDecoder(member) === Store) {
                storedDescriptor(member, dataStart, available)
                    ?: throw ArchiveFormatException("ZIP: no data descriptor matches the stored data", dataStart, entry.name)
            } else {
                descriptorAfterStream(member, dataStart, available, limits)
            }
        }
    }

    /** True when the entry's local header carries a ZIP64 extra field, so its descriptor has 8-byte sizes. */
    private fun hasZip64Extra(member: Member): Boolean {
        val source = ownedSource.source
        val length = readU16Le(source.readFully(member.entry.dataOffset + 28, 2), 0)
        val extra = source.readFully(member.entry.dataOffset + 30 + member.localNameBytes.size, length)
        return ZipExtra.find(extra, 0, extra.size, ZipExtra.ZIP64) != null
    }

    /**
     * The descriptor of stored data within the [length] bytes at [dataStart]: the first place
     * whose size fields equal the distance from the start and whose CRC-32 matches the bytes
     * before it, with or without the signature. Failing that, the first signed descriptor whose
     * sizes match, so a damaged entry reads as a CRC-32 mismatch. Null when neither exists.
     */
    private fun storedDescriptor(member: Member, dataStart: Long, length: Long): Descriptor? {
        val width = if (hasZip64Extra(member)) 8 else 4
        val input = SourceBuffer(ownedSource.source.asByteSource(dataStart, length))
        fun size(at: Int): Long = if (width == 8) readI64Le(input.buffer, at) else readU32Le(input.buffer, at)
        val crc = Crc32()
        var damaged: Descriptor? = null
        val bare = 4 + 2 * width
        while (true) {
            input.ensure(SCAN_PIECE)
            // Without more input after this piece, a descriptor may end where the input does.
            val last = input.available < SCAN_PIECE
            val stop = input.end - if (last) bare else bare + 4
            var checked = input.position
            var at = input.position
            while (at <= stop) {
                val distance = input.streamPosition + (at - input.position)
                val signed = at + 4 + bare <= input.end && size(at + 8) == distance && size(at + 8 + width) == distance &&
                    readU32Le(input.buffer, at) == ZipFormat.DATA_DESCRIPTOR
                val unsigned = distance > 0 && size(at + 4) == distance && size(at + 4 + width) == distance
                if (signed || unsigned) {
                    crc.update(input.buffer, checked, at - checked)
                    checked = at
                    val actual = crc.value()
                    if (signed && readU32Le(input.buffer, at + 4) == actual) return Descriptor(actual, distance, distance)
                    if (unsigned && readU32Le(input.buffer, at) == actual) return Descriptor(actual, distance, distance)
                    if (signed && damaged == null) damaged = Descriptor(readU32Le(input.buffer, at + 4), distance, distance)
                }
                at++
            }
            if (last) return damaged
            crc.update(input.buffer, checked, at - checked)
            input.position = at
        }
    }

    /** Decode the DEFLATE stream at [dataStart] to find its end, and read the descriptor there. */
    private fun descriptorAfterStream(member: Member, dataStart: Long, available: Long, limits: ArchiveLimits): Descriptor {
        val entry = member.entry
        val input = SourceBuffer(ownedSource.source.asByteSource(dataStart, available))
        val size = try {
            val output = Inflate.Output(limits, Int.MAX_VALUE, sink = ByteSink { _, _, _ -> }, reserveInputSize = false)
            Inflate.inflateFrom(input, output, deflate64 = member.method == 9)
            output.finish()
        } catch (error: ArchiveException) {
            throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
        }
        val at = input.streamPosition
        val width = if (hasZip64Extra(member)) 8 else 4
        input.ensure(DESCRIPTOR_MAX.toInt())
        fun parse(skip: Int): Descriptor? {
            if (skip + 4 + 2 * width > input.available) return null
            val from = input.position + skip
            fun field(p: Int): Long = if (width == 8) readI64Le(input.buffer, p) else readU32Le(input.buffer, p)
            return Descriptor(readU32Le(input.buffer, from), field(from + 4), field(from + 4 + width))
        }
        val signed = input.available >= 4 && readU32Le(input.buffer, input.position) == ZipFormat.DATA_DESCRIPTOR
        val candidates = listOfNotNull(if (signed) parse(4) else null, parse(0))
        if (candidates.isEmpty()) throw ArchiveFormatException("ZIP: missing data descriptor after the data", dataStart + at, entry.name)
        return candidates.firstOrNull { it.compressed == at && it.size == size }
            ?: throw ArchiveFormatException("ZIP: data descriptor sizes differ from the data", dataStart + at, entry.name)
    }

    private fun validateLocalHeader(member: Member, local: ByteArray, source: RandomAccessSource): Long =
        withEntryContext(member.entry.name, member.entry.dataOffset) {
            val entry = member.entry
            val offset = entry.dataOffset
            if (readU32Le(local, 0) != ZipFormat.LOC) {
                throw ArchiveFormatException("ZIP: invalid local file header", offset, entry.name)
            }
            val flags = readU16Le(local, 6)
            if ((flags or member.flags) and 0x2000 != 0) {
                throw ArchiveUnsupportedException("ZIP masked local headers with central directory encryption are not supported", offset + 6, entry.name)
            }
            // The other bits do not change how the data is read: bits 1 and 2 record the level,
            // bit 3 a descriptor after the data, and bit 11 the encoding of a name checked below.
            if ((flags xor member.flags) and DECODING_FLAGS != 0) {
                throw ArchiveFormatException("ZIP: local flags differ from the central directory", offset + 6, entry.name)
            }
            if (readU16Le(local, 8) != member.method) {
                throw ArchiveFormatException("ZIP: local method differs from the central directory", offset + 8, entry.name)
            }
            val nameLength = readU16Le(local, 26)
            if (nameLength != member.localNameBytes.size) {
                throw ArchiveFormatException("ZIP: local filename length differs from the central directory", offset + 26, entry.name)
            }
            val extraLength = readU16Le(local, 28)
            source.requireRange(offset + 30, (nameLength + extraLength).toLong())
            if (!source.readFully(offset + 30, nameLength).contentEquals(member.localNameBytes)) {
                throw ArchiveFormatException("ZIP: local filename differs from the central directory", offset + 30, entry.name)
            }
            if (member.unicodeName != null && extraLength > 0) {
                val extraOffset = offset + 30 + nameLength
                val local = ZipExtra.unicodeName(source.readFully(extraOffset, extraLength), 0, extraLength, member.nameBytes, extraOffset, entry.name, lenient = true)
                if (local != null && local != member.unicodeName) {
                    throw ArchiveFormatException("ZIP: conflicting local and central Unicode Path names", extraOffset, entry.name)
                }
            }
            val dataStart = offset + 30 + nameLength + extraLength
            source.requireRange(dataStart, entry.compressedSize.coerceAtLeast(0))
            // The listing could not know the local extra length, which moves the data.
            val boundary = directory().boundaryAfter(offset)
            if (dataStart + entry.compressedSize.coerceAtLeast(0) > boundary) {
                throw ArchiveFormatException("ZIP: the entry's data overlaps the header at $boundary", boundary, entry.name)
            }
            dataStart
        }

    /**
     * Whether a stored member with zeros for its sizes and CRC-32 is empty, not sized by its
     * descriptor: writers that cannot seek set the descriptor bit on empty files too. Then
     * nothing but a descriptor of zeros stands before [boundary].
     */
    private fun isEmptyMember(member: Member, boundary: Long): Boolean {
        val offset = member.entry.dataOffset
        val local = source.readFully(offset, 30)
        val space = boundary - (offset + 30 + readU16Le(local, 26) + readU16Le(local, 28))
        if (space == 0L) return true
        if (space !in 12..DESCRIPTOR_MAX) return false
        val rest = source.readFully(boundary - space, space.toInt())
        val from = if (readU32Le(rest, 0) == ZipFormat.DATA_DESCRIPTOR) 4 else 0
        return rest.size - from >= 12 && (from until rest.size).all { rest[it].toInt() == 0 }
    }

    private fun validateMemberExtents(members: Collection<Member>, directoryOffset: Long) {
        val ordered = members.sortedBy { it.entry.dataOffset }
        for (index in ordered.indices) {
            val member = ordered[index]
            val next = ordered.getOrNull(index + 1)
            val boundary = next?.entry?.dataOffset ?: directoryOffset
            // The least the entry takes: the length of the local extra field is known only on a read.
            val end = member.entry.dataOffset + 30 + member.localNameBytes.size + member.entry.compressedSize.coerceAtLeast(0)
            if (end > boundary || end < 0) {
                val target = if (next == null) "central directory" else "next local header"
                throw ArchiveFormatException("ZIP: entry extent ending at $end overlaps $target at $boundary", boundary, member.entry.name)
            }
        }
    }

    /**
     * Find the end record, joining the volumes first when [volumes] is given and the archive
     * needs them: a split archive whose end record names a later disk than 0, or a byte split
     * whose first part has no end record. Returns the record and, for a split archive, the
     * joined disks.
     */
    private fun locateEnd(): Pair<ZipEndRecord.Record, ConcatenatedSource?> {
        val resolver = volumes
        val found = if (source.size < 22) null else ZipEndRecord.find(source)
        if (found == null) {
            if (resolver != null && source !is ConcatenatedSource) {
                ownedSource.replace { ConcatenatedSource(it, resolver, limits.maxSegments) }
                val joined = source as ConcatenatedSource
                if (joined.volumeCount > 1 && joined.size >= 22) ZipEndRecord.find(joined)?.let { return it to null }
            }
            val size = source.size
            if (size < 22) throw ArchiveFormatException("ZIP: file is too small", 0)
            val start = source.readFully(0, 8)
            val joinedCount = (source as? ConcatenatedSource)?.volumeCount ?: 1
            val partOfSplit = readU32Le(start, 0) == ZipFormat.DATA_DESCRIPTOR && readU32Le(start, 4) == ZipFormat.LOC
            val hint = when {
                partOfSplit -> ": this is the first disk of a split archive (name.z01); open its last part, name.zip, with a VolumeResolver (ArchiveOpenOptions.volumes)"
                resolver == null && readU32Le(start, 0) == ZipFormat.LOC -> ": if this is the first part of a byte split (name.zip.001), give a VolumeResolver (ArchiveOpenOptions.volumes) to read it"
                resolver != null -> " in $joinedCount volumes: ${resolver.name(joinedCount)} may be missing"
                else -> ""
            }
            throw ArchiveFormatException("ZIP: missing end-of-central-directory$hint", maxOf(0, size - 65557))
        }
        if (resolver == null || source is ConcatenatedSource) return found to (if (joinedDisks) source as? ConcatenatedSource else null)
        // The last disk's end record names it; ZIP64 names the disk count in its locator.
        var lastDisk = readU16Le(found.bytes, 4).toLong()
        if (found.offset >= 20) {
            val locator = source.readFully(found.offset - 20, 20)
            if (readU32Le(locator, 0) == ZipFormat.Z64_LOC) {
                val disks = readU32Le(locator, 16)
                if (lastDisk == 0xFFFFL || disks > 1) lastDisk = disks - 1
            }
        }
        if (lastDisk <= 0L) return found to null
        if (lastDisk >= minOf(limits.maxSegments.toLong(), MAX_DISKS)) {
            throw DecompressionBombException("ZIP: disk count ${lastDisk + 1} exceeds limit ${minOf(limits.maxSegments.toLong(), MAX_DISKS)}")
        }
        val order = IntArray(lastDisk.toInt() + 1) { if (it < lastDisk) it + 1 else 0 }
        ownedSource.replace { ConcatenatedSource(it, resolver, order) }
        joinedDisks = true
        val joined = source as ConcatenatedSource
        val end = ZipEndRecord.find(joined) ?: throw ArchiveFormatException("ZIP: missing end-of-central-directory", maxOf(0, joined.size - 65557))
        return end to joined
    }

    private fun parseCentralDirectory(): Directory {
        val (end, split) = locateEnd()
        val tail = end.bytes
        val eocd = 0
        val eocdOffset = end.offset
        val lastDisk = (split?.volumeCount ?: 1) - 1L
        /** Disk 0 on one disk; any disk of a split archive. */
        fun requireDisk(disk: Long, offset: Long, name: String? = null) {
            if (split == null) {
                if (disk != 0L) {
                    throw ArchiveUnsupportedException(
                        "ZIP: multi-disk archives are not supported without a VolumeResolver (disk $disk); " +
                            "give one in ArchiveOpenOptions.volumes to read a split archive", offset, name,
                    )
                }
            } else if (disk < 0 || disk > lastDisk) {
                throw ArchiveFormatException("ZIP: disk $disk is past the last disk $lastDisk", offset, name)
            }
        }
        /** Where [disk] starts in the joined disks; 0 for an archive on one disk. */
        fun diskStart(disk: Long): Long = if (split == null) 0L else split.volumeStart(disk.toInt())

        var cdEntries = readU16Le(tail, eocd + 10).toLong()
        var cdSize = readU32Le(tail, eocd + 12)
        var cdOffset = readU32Le(tail, eocd + 16)
        var directoryEnd = eocdOffset
        var prefixSize = 0L

        // A present ZIP64 locator is authoritative even without classic sentinels.
        // The classic count 65535 also occurs without ZIP64, including wrapped counts.
        val locPos = directoryEnd - 20
        val locator = if (locPos >= 0) source.readFully(locPos, 20) else null
        val hasZip64 = locator != null && readU32Le(locator, 0) == ZipFormat.Z64_LOC
        for (field in listOf(4, 6)) {
            val disk = readU16Le(tail, eocd + field).toLong()
            if (!(hasZip64 && disk == 0xFFFFL)) requireDisk(disk, eocdOffset + field)
        }
        if (split != null && !hasZip64 && readU16Le(tail, eocd + 4).toLong() != lastDisk) {
            throw ArchiveFormatException("ZIP: end record is on disk ${readU16Le(tail, eocd + 4)}, not the last disk $lastDisk", eocdOffset + 4)
        }
        var cdDisk = readU16Le(tail, eocd + 6).toLong()
        if (!hasZip64 && (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL)) {
            throw ArchiveFormatException("ZIP: missing ZIP64 locator", locPos)
        }
        if (hasZip64) {
            checkNotNull(locator)
            val recordDisk = readU32Le(locator, 4)
            requireDisk(recordDisk, locPos + 4)
            val disks = readU32Le(locator, 16)
            if (disks == 0L) throw ArchiveFormatException("ZIP: invalid disk count 0 in ZIP64 locator", locPos + 16)
            if (split == null && disks != 1L) {
                throw ArchiveUnsupportedException(
                    "ZIP: multi-disk archives are not supported without a VolumeResolver ($disks disks); " +
                        "give one in ArchiveOpenOptions.volumes to read a split archive", locPos + 16,
                )
            }
            if (split != null && disks != lastDisk + 1) {
                throw ArchiveFormatException("ZIP: ZIP64 locator names $disks disks, not ${lastDisk + 1}", locPos + 16)
            }
            val relativeEnd = readI64Le(locator, 8)
            val stored = ZipEndRecord.shift(relativeEnd, diskStart(recordDisk), locPos + 8)
            val record = ZipEndRecord.zip64(source, stored, locPos)
            val z64Off = record.offset
            val z64 = record.bytes
            prefixSize = z64Off - stored
            val recordSize = readI64Le(z64, 4)
            if (recordSize < 44 || recordSize > locPos - z64Off - 12) {
                throw ArchiveFormatException("ZIP: invalid ZIP64 end record size $recordSize", z64Off + 4)
            }
            requireDisk(readU32Le(z64, 16), z64Off + 16)
            requireDisk(readU32Le(z64, 20), z64Off + 20)
            if (split != null && readU32Le(z64, 16) != lastDisk) {
                throw ArchiveFormatException("ZIP: ZIP64 end record is on disk ${readU32Le(z64, 16)}, not the last disk $lastDisk", z64Off + 16)
            }
            cdDisk = readU32Le(z64, 20)
            cdEntries = readI64Le(z64, 32)
            val diskEntries = readI64Le(z64, 24)
            // A split archive counts the entries of the last disk's directory part only.
            if (split == null && diskEntries != cdEntries) {
                throw ArchiveFormatException("ZIP: per-disk count $diskEntries differs from total count $cdEntries", z64Off + 24)
            }
            cdSize = readI64Le(z64, 40)
            cdOffset = ZipEndRecord.shift(readI64Le(z64, 48), prefixSize + diskStart(cdDisk), z64Off + 48)
            directoryEnd = z64Off
        } else {
            val diskEntries = readU16Le(tail, eocd + 8).toLong()
            if (split == null && diskEntries != cdEntries) {
                throw ArchiveFormatException("ZIP: per-disk count $diskEntries differs from total count $cdEntries", eocdOffset + 8)
            }
            cdOffset += diskStart(cdDisk)
        }
        source.requireRange(cdOffset, cdSize)
        if (cdOffset > directoryEnd || cdSize > directoryEnd - cdOffset) {
            throw ArchiveFormatException("ZIP: central directory overlaps end records", cdOffset)
        }
        if (!hasZip64) {
            val stored = cdOffset
            cdOffset = ZipEndRecord.classicDirectory(source, stored, cdSize, directoryEnd)
            prefixSize = cdOffset - stored
        }
        if (cdEntries < 0 || cdEntries > Int.MAX_VALUE || cdEntries > cdSize / 46) {
            throw ArchiveFormatException("ZIP: invalid directory count $cdEntries for $cdSize bytes", cdOffset)
        }

        // Reject an excessive declared count before loading directory bytes. Classic
        // counts may wrap, so the per-record check below is still required.
        limits.checkEntryCount(cdEntries.toInt())
        val cd = source.readFullyChecked(cdOffset, cdSize)
        val entries = ArrayList<ArchiveEntry>()
        val members = ArrayList<Member>()
        val byOffset = HashMap<Long, Member>()
        val byName = HashMap<String, ArchiveEntry>()
        var p = 0
        var n = 0L
        while (p < cd.size) {
            if (cd.size - p >= 4 && readU32Le(cd, p) == ZipFormat.CEN_SIGNATURE) {
                if (cd.size - p < 6 || readU16Le(cd, p + 4) != cd.size - p - 6) {
                    throw ArchiveFormatException("ZIP: invalid central directory digital signature length", cdOffset + p)
                }
                // Recognize and bound the optional record; this does not authenticate it.
                p = cd.size
                break
            }
            if (p > cd.size - 46) {
                throw ArchiveFormatException("ZIP: truncated central directory at entry $n of $cdEntries", cdOffset + p)
            }
            if (readU32Le(cd, p) != ZipFormat.CEN) throw ArchiveFormatException("ZIP: invalid central directory signature", cdOffset + p)
            limits.checkEntryCount(entries.size + 1)
            val flags = readU16Le(cd, p + 8)
            val method = readU16Le(cd, p + 10)
            val crc = readU32Le(cd, p + 16)
            var compSize = readU32Le(cd, p + 20)
            var uncompSize = readU32Le(cd, p + 24)
            val nameLen = readU16Le(cd, p + 28)
            val extraLen = readU16Le(cd, p + 30)
            val commentLen = readU16Le(cd, p + 32)
            var startDisk = readU16Le(cd, p + 34).toLong()
            var diskFieldOffset = cdOffset + p + 34
            var localOffset = readU32Le(cd, p + 42)
            var localOffsetField = cdOffset + p + 42
            val recordSize = 46 + nameLen + extraLen + commentLen
            if (recordSize > cd.size - p) {
                throw ArchiveFormatException("ZIP: central directory fields exceed record at entry $n", cdOffset + p)
            }
            val nameBytes = cd.copyOfRange(p + 46, p + 46 + nameLen)
            val nameOffset = cdOffset + p + 46
            val utf8 = flags and 0x0800 != 0
            var name = nameBytes.decodeToString() // diagnostics until decoding is resolved
            val extraStart = p + 46 + nameLen
            val extraEnd = extraStart + extraLen
            val centralUnicode = if (!utf8) {
                ZipExtra.unicodeName(cd, extraStart, extraEnd, nameBytes, cdOffset, name)
            } else null

            val extras = ZipExtra.metadata(cd, extraStart, extraEnd)
            val modified = extras.modified ?: DosTime.toEpochSeconds(readU16Le(cd, p + 14), readU16Le(cd, p + 12))?.let { ArchiveTime(it) }
            // Version-made-by host 3 is Unix; its st_mode sits in the high external-attribute bits.
            val host = readU16Le(cd, p + 4) shr 8
            val unixMode = if (host == 3) (readU32Le(cd, p + 38) ushr 16).toInt().takeIf { it != 0 } else null
            // MS-DOS, NTFS and VFAT hosts keep Windows attributes in the low external-attribute bits.
            val windowsAttributes = if (host == 0 || host == 10 || host == 14) readU32Le(cd, p + 38).toInt() and 0xFFFF else null
            val comment = if (commentLen == 0) null else {
                val commentStart = p + 46 + nameLen + extraLen
                val bytes = cd.copyOfRange(commentStart, commentStart + commentLen)
                (if (utf8) ArchiveNameDecoder.UTF8 else nameDecoder).decodeStoredName(bytes, cdOffset + commentStart)
            }

            val zip64Output = uncompSize == 0xFFFFFFFFL
            val zip64Compressed = compSize == 0xFFFFFFFFL
            val zip64Offset = localOffset == 0xFFFFFFFFL
            val zip64Disk = startDisk == 0xFFFFL
            if (zip64Output || zip64Compressed || zip64Offset || zip64Disk) {
                var found = false
                ZipExtra.forEach(cd, extraStart, extraEnd, broken = { at, what -> throw ArchiveFormatException("ZIP: $what", cdOffset + at, name) }) { id, data, length ->
                    if (id == ZipExtra.ZIP64) { // the fields that the record leaves out, in this order
                        if (found) throw ArchiveFormatException("ZIP: duplicate required ZIP64 extra field", cdOffset + data - 4, name)
                        found = true
                        var dp = data
                        val needed = (if (zip64Output) 8 else 0) + (if (zip64Compressed) 8 else 0) +
                            (if (zip64Offset) 8 else 0) + (if (zip64Disk) 4 else 0)
                        if (length < needed) throw ArchiveFormatException("ZIP: truncated ZIP64 entry fields", cdOffset + dp, name)
                        fun signedValue(field: String): Long {
                            val value = readI64Le(cd, dp)
                            if (value < 0) throw ArchiveFormatException("ZIP: ZIP64 $field exceeds Long", cdOffset + dp, name)
                            dp += 8
                            return value
                        }
                        if (zip64Output) uncompSize = signedValue("uncompressed size")
                        if (zip64Compressed) compSize = signedValue("compressed size")
                        if (zip64Offset) {
                            localOffsetField = cdOffset + dp
                            localOffset = signedValue("local header offset")
                        }
                        if (zip64Disk) {
                            diskFieldOffset = cdOffset + dp
                            startDisk = readU32Le(cd, dp)
                        }
                    }
                }
                if (!found) throw ArchiveFormatException("ZIP: missing required ZIP64 extra field", cdOffset + extraStart, name)
            }

            requireDisk(startDisk, diskFieldOffset, name)
            if (uncompSize < 0) throw ArchiveFormatException("ZIP: uncompressed size exceeds Long", cdOffset + p, name)
            localOffset = ZipEndRecord.shift(localOffset, prefixSize + diskStart(startDisk), localOffsetField, name)
            if (localOffset > cdOffset || cdOffset - localOffset < 30) {
                throw ArchiveFormatException("ZIP: local header overlaps the central directory", cdOffset, name)
            }
            // Records that share one local header read the same bytes, so they must agree on how.
            val sharing = byOffset[localOffset]
            if (sharing != null && (sharing.method != method || sharing.flags != flags ||
                    sharing.entry.compressedSize.coerceAtLeast(0) != compSize || sharing.entry.size.coerceAtLeast(0) != uncompSize)
            ) {
                throw ArchiveFormatException("ZIP: records that share the local header at $localOffset disagree on method, flags or sizes", localOffset, name)
            }
            val sizedByDescriptor = flags and 0x08 != 0 && compSize == 0L && uncompSize == 0L && crc == 0L

            val aes = if (method == 99) ZipExtra.aes(cd, extraStart, extraEnd) else null
            val dataMethod = aes?.method ?: method
            val provisional = ArchiveEntry(name, if (sizedByDescriptor) -1 else uncompSize, false) {
                compressedSize = if (sizedByDescriptor) -1 else compSize
                codec = codecs.methodCodec("zip", dataMethod.toString()) ?: binding(codecs, dataMethod)?.id
                    ?: BOUND_ELSEWHERE[dataMethod] ?: CodecId("zip-method-$dataMethod")
                isEncrypted = flags and 0x41 != 0 || method == 99
                encryption = when {
                    method == 99 -> when (aes?.strength) {
                        1 -> ArchiveEncryption.WINZIP_AES_128
                        2 -> ArchiveEncryption.WINZIP_AES_192
                        3 -> ArchiveEncryption.WINZIP_AES_256
                        else -> ArchiveEncryption.UNSUPPORTED
                    }
                    flags and 0x40 != 0 -> ArchiveEncryption.UNSUPPORTED
                    flags and 0x01 != 0 -> ArchiveEncryption.ZIP_CRYPTO_INSECURE
                    else -> null
                }
                crc32 = if (sizedByDescriptor) null else crc
                lastModified = modified
                lastAccessed = extras.accessed
                created = extras.created
                uid = extras.uid
                gid = extras.gid
                this.windowsAttributes = windowsAttributes
                this.unixMode = unixMode
                this.comment = comment
            }.withZipMethod(method).locatedAt(localOffset) // local header offset; resolved to data in read()
            val localNameBytes = sharing?.localNameBytes ?: nameBytes
            name = if (utf8) ArchiveNameDecoder.UTF8.decodeStoredName(nameBytes, nameOffset)
                else centralUnicode ?: nameDecoder.decodeStoredName(nameBytes, nameOffset)
            // Some Windows tools store `\` between folders, against the specification. Elsewhere it is part of a name.
            if ((host == 0 || host == 10 || host == 14) && '/' !in name) name = name.replace('\\', '/')
            // An empty entry is also a directory when its attributes say so, as Info-ZIP and libarchive read it:
            // MS-DOS archivers set the directory attribute without always ending the name with "/".
            val attributeDirectory = uncompSize == 0L &&
                ((windowsAttributes ?: 0) and 0x10 != 0 || (unixMode ?: 0) and 0xF000 == 0x4000)
            val entry = provisional.copy { this.name = name; isDirectory = name.endsWith("/") || attributeDirectory }.withNameBytes(nameBytes)
            val member = Member(
                entry, nameBytes, method, flags, centralUnicode, aes,
                localNameBytes = localNameBytes, sizedByDescriptor = sizedByDescriptor,
            )
            if (sharing == null) byOffset[localOffset] = member
            byName[name] = entry
            members.add(member)
            entries.add(entry)
            p += 46 + nameLen + extraLen + commentLen
            n++
        }
        val countForComparison = if (hasZip64) n else n and 0xFFFFL
        if (countForComparison != cdEntries) {
            throw ArchiveFormatException("ZIP: central directory count $n differs from declared count $cdEntries", cdOffset)
        }
        validateMemberExtents(byOffset.values, cdOffset)
        val offsets = byOffset.keys.toLongArray().also { it.sort() }
        for (i in members.indices) {
            val member = members[i]
            if (!member.sizedByDescriptor || member.method != 0 || !isEmptyMember(member, boundaryAfter(offsets, cdOffset, member.entry.dataOffset))) continue
            val entry = member.entry.copy { size = 0; compressedSize = 0; crc32 = 0 }.withNameBytes(member.nameBytes)
            if (byName[entry.name] === member.entry) byName[entry.name] = entry
            entries[i] = entry
            members[i] = Member(entry, member.nameBytes, 0, member.flags, member.unicodeName, localNameBytes = member.localNameBytes)
        }
        return Directory(entries.issuedBy(this, options), members, byName, offsets, cdOffset)
    }

    /** ZIP's own methods. */
    public companion object {
        /** Flag bits that decide how data is decoded: encryption, patched data, strong encryption and masked headers. */
        private const val DECODING_FLAGS = 0x2061

        /** The first of the sorted [headerOffsets] after [localOffset], or [directoryStart]. */
        private fun boundaryAfter(headerOffsets: LongArray, directoryStart: Long, localOffset: Long): Long {
            var lo = 0
            var hi = headerOffsets.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (headerOffsets[mid] <= localOffset) lo = mid + 1 else hi = mid
            }
            return if (lo < headerOffsets.size) headerOffsets[lo] else directoryStart
        }

        /** The longest data descriptor: signature, CRC-32 and two 8-byte sizes. */
        private const val DESCRIPTOR_MAX = 24L

        /** How much stored data a scan for its descriptor holds at once. */
        private const val SCAN_PIECE = 1 shl 16

        /** The most disks a split archive may name, whatever the limits: bounds the join's tables. */
        private const val MAX_DISKS = 1L shl 20

        /** The ciphertext a WinZip AES stream reads at a time: whole keystream blocks. */
        private const val AES_PIECE = 1 shl 16

        /**
         * ZIP's header probe: a local file header, an end of central directory (an empty archive),
         * an empty ZIP64 archive, a digital signature, or a spanning marker.
         */
        @JvmField
        public val HEADER: HeaderMatcher = HeaderMatcher { header, _ ->
            header.hasPrefix(0x50, 0x4B) && when (header.u8(2)) {
                0x03 -> header.u8(3) == 0x04
                0x05 -> header.u8(3) == 0x05 || header.u8(3) == 0x06
                0x06 -> header.u8(3) == 0x06
                0x07 -> header.u8(3) == 0x08
                else -> false
            }
        }

        /**
         * ZIP's descriptor: [HEADER], with a search for the end of central directory as its
         * fallback, which finds a ZIP that starts with other data, such as a self-extracting
         * program. Its readers decode [METHODS] unless the options give a registry.
         */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.ZIP, HEADER) { source, options -> ZipReader(source, options) }
            .withFallback { source -> ZipEndRecord.find(source) != null }

        /**
         * The methods a ZIP reader decodes without being given a registry: STORE (0), DEFLATE (8)
         * and Deflate64 (9). To read zstd (93) members too, pass `ZstdCodecs.register(METHODS)`
         * from archivekodec-zstd; bzip2 (12), LZMA (14), xz (95) and PPMd (98) come the same way
         * from `Bzip2Codecs`, `LzmaCodecs` and `PpmdCodecs`. `Codecs.REGISTRY` of the umbrella
         * artifact has them all, and [io.github.yuroyami.archivekodec.ArchiveKodec.open] passes it already.
         * The legacy methods Shrink (1), Reduce (2 to 5) and Implode (6) need no registry: every
         * ZIP reader decodes them, unless its registry binds their numbers.
         */
        @JvmField
        public val METHODS: CodecRegistry = CodecRegistry.EMPTY
            .withDecoder(Store).withDecoder(DeflateDecoding).withDecoder(Deflate64Decoding)
            .withMethod("zip", "0", CodecId.STORE).withMethod("zip", "8", CodecId.DEFLATE).withMethod("zip", "9", CodecId.DEFLATE64)

        /** The names of the ZIP methods that the built-in registry binds and [METHODS] leaves out. */
        private val BOUND_ELSEWHERE = mapOf(12 to CodecId.BZIP2, 14 to CodecId.LZMA, 20 to CodecId.ZSTD, 93 to CodecId.ZSTD, 95 to CodecId.XZ, 98 to CodecId.PPMD)

        /**
         * The method decoder for ZIP [method]: the one [codecs] binds, else the built-in decoder of
         * a legacy method (Shrink, Reduce, Implode). Null when the method is a [plainDecoder]'s stream.
         */
        internal fun binding(codecs: CodecRegistry, method: Int): MethodDecoder? =
            if (plainDecoder(codecs, method) != null) null else codecs.method("zip", method.toString()) ?: ZipLegacy.decoder(method)

        /** The decoder [codecs] gives ZIP [method] when its data is a plain stream of one codec, else null. */
        internal fun plainDecoder(codecs: CodecRegistry, method: Int): Decoder? = codecs.plainMethod("zip", method.toString())

        internal fun missingMethod(method: Int): String =
            BOUND_ELSEWHERE[method]?.let { MethodModules.missing("ZIP method $method", it) } ?: "ZIP method $method not supported"
    }
}
