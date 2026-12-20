package io.github.yuroyami.archivekodec.archive.zip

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
import io.github.yuroyami.archivekodec.codec.Codec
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
import io.github.yuroyami.archivekodec.codec.deflate.InflateError
import io.github.yuroyami.archivekodec.codec.deflate.InflateException
import io.github.yuroyami.archivekodec.codec.deflate.InflateOptions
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
import kotlin.text.CharacterCodingException
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider

/**
 * ZIP reader over a seekable [RandomAccessSource] (+ZIP64). Reads the central
 * directory at the tail (the authoritative record). [entries] also validates local
 * header names, methods, flags and declared payload extents; [read] rechecks the
 * local fields against the parsed directory before extracting one entry.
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
 * no CRC-32. A read finds its end from the data: a stored entry by a scan for the descriptor,
 * a DEFLATE entry by the end of its stream. Only stored, DEFLATE and Deflate64 entries that
 * are not encrypted can be read this way.
 *
 * Security: local-header and compressed-data extents must be disjoint and end
 * before the central directory. Records that share one local header must agree on the
 * method, flags and sizes, and each read of one counts as its own read;
 * [read] enforces [ArchiveLimits] (size + ratio) and verifies
 * the central-directory output size and stored CRC-32, as [ArchiveOpenOptions.crcPolicy] says. Listing refuses unsafe names
 * unless [ArchiveLimits.rejectUnsafeNames] is off; names keep their stored spelling, so
 * join [io.github.yuroyami.archivekodec.security.PathGuard.sanitize]'s result when writing to disk.
 * [limits] caps the listing count and supplies the default policy for each read.
 *
 * Owns the supplied source; close this reader to release it, including after a
 * failed operation. This reader is not thread-safe. Keep it on one thread or
 * externally serialize all access, including [close]. The list from [entries]
 * must be treated as read-only; it may share the reader's cached metadata.
 */
public class ZipReader(
    source: RandomAccessSource,
    private val nameDecoder: ArchiveNameDecoder,
    override val limits: ArchiveLimits,
    /** Immutable decoder bindings for this reader; custom codecs must enforce the supplied limits. */
    public val codecs: CodecRegistry,
) : ArchiveReader {
    public constructor(source: RandomAccessSource, nameDecoder: ArchiveNameDecoder, limits: ArchiveLimits) :
        this(source, nameDecoder, limits, METHODS)
    public constructor(source: RandomAccessSource, codecs: CodecRegistry) :
        this(source, ArchiveNameDecoder.CP437, ArchiveLimits.DEFAULT, codecs)
    public constructor(source: RandomAccessSource, limits: ArchiveLimits, codecs: CodecRegistry) :
        this(source, ArchiveNameDecoder.CP437, limits, codecs)
    public constructor(source: RandomAccessSource, nameDecoder: ArchiveNameDecoder, codecs: CodecRegistry) :
        this(source, nameDecoder, ArchiveLimits.DEFAULT, codecs)
    public constructor(source: RandomAccessSource, nameDecoder: ArchiveNameDecoder) : this(source, nameDecoder, ArchiveLimits.DEFAULT)
    public constructor(source: RandomAccessSource) : this(source, ArchiveNameDecoder.CP437)
    public constructor(source: RandomAccessSource, limits: ArchiveLimits) : this(source, ArchiveNameDecoder.CP437, limits)

    /**
     * Read with [options]: its name decoder (CP437 when null), limits and codecs, plus the
     * [ArchiveOpenOptions.password] and [ArchiveOpenOptions.crypto] that encrypted members need.
     */
    public constructor(source: RandomAccessSource, options: ArchiveOpenOptions) :
        this(source, options.nameDecoder ?: ArchiveNameDecoder.CP437, options.limits, options.codecs ?: METHODS) {
        passwords = options.password
        crypto = options.crypto ?: BuiltInCryptoProvider
        crcPolicy = options.crcPolicy
        crcListener = options.crcMismatchListener
        volumes = options.volumes
    }

    /** The other volumes of a split or byte-split archive, from [ArchiveOpenOptions.volumes]. */
    private var volumes: VolumeResolver? = null

    /** True once the disks of a split archive are joined, so a listing retried after a failure maps them again. */
    private var joinedDisks = false

    private var passwords: ArchivePasswordProvider? = null
    private var crypto: CryptoProvider = BuiltInCryptoProvider
    private var crcPolicy: CrcPolicy = CrcPolicy.STRICT
    private var crcListener: CrcMismatchListener? = null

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
        val localExtraLength: Int,
        /** WinZip AES fields from the 0x9901 extra field; [aesStrength] is 0 without one. */
        val aesVersion: Int = 0,
        val aesStrength: Int = 0,
        val aesMethod: Int = 0,
        /** The name in the local header; another record's name when two records share one header. */
        val localNameBytes: ByteArray = nameBytes,
        /** True when only the data descriptor after the data gives the sizes and the CRC-32. */
        val sizedByDescriptor: Boolean = false,
    )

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
        fun boundaryAfter(localOffset: Long): Long {
            var lo = 0
            var hi = headerOffsets.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (headerOffsets[mid] <= localOffset) lo = mid + 1 else hi = mid
            }
            return if (lo < headerOffsets.size) headerOffsets[lo] else directoryStart
        }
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
        return readListed(directory.memberOf(this, listed), limits, crcCheck())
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
        val method = member.method
        // The prefix reader below knows stored data and DEFLATE streams; other methods take the
        // general route, which decodes the entry and keeps the start.
        val builtIn = when (method) {
            0 -> Store
            8 -> DeflateDecoding
            9 -> Deflate64Decoding
            else -> null
        }
        if (listed.isEncrypted || member.flags and 0x20 != 0 || builtIn == null || codecs.decoderForZipMethod(method) !== builtIn || codecs.method("zip", method.toString()) != null) {
            return super.readPrefix(entry, maxBytes, limits)
        }
        // A prefix that covers the whole entry is the whole read, with all its checks.
        if (!member.sizedByDescriptor && maxBytes >= listed.size) return readListed(member, limits, crcCheck())
        if (maxBytes == 0) return ByteArray(0)
        return withEntryContext(listed.name, listed.dataOffset) { prefix(directory, member, maxBytes, limits) }
    }

    private fun prefix(directory: Directory, member: Member, maxBytes: Int, limits: ArchiveLimits): ByteArray {
        val entry = member.entry
        val source = ownedSource.source
        val dataStart = validateLocalHeader(member, source.readFully(entry.dataOffset, 30), source)
        val available = if (member.sizedByDescriptor) directory.boundaryAfter(entry.dataOffset) - dataStart else entry.compressedSize
        if (member.method == 0) {
            if (member.sizedByDescriptor) {
                // A descriptor within reach ends a short entry; the prefix then checks it whole.
                val span = source.readFullyChecked(dataStart, minOf(available, maxBytes.toLong() + DESCRIPTOR_MAX))
                storedDescriptor(span, hasZip64Extra(member))?.let { found ->
                    if (found.size <= maxBytes) {
                        val data = span.copyOf(found.size.toInt())
                        limits.checkOutputSize(data.size.toLong())
                        checkCrc(crcCheck(), member, found.crc, Crc32.of(data), dataStart)
                        return data
                    }
                }
                val n = minOf(maxBytes.toLong(), available).toInt()
                limits.checkOutputSize(n.toLong())
                return span.copyOf(n)
            }
            val n = minOf(maxBytes.toLong(), available)
            limits.checkOutputSize(n)
            return source.readFullyChecked(dataStart, n)
        }
        // DEFLATE and Deflate64: read the compressed data a span at a time, so a header costs little.
        var span = minOf(available, 2L * maxBytes + 1024)
        while (true) {
            val comp = source.readFullyChecked(dataStart, span)
            val options = InflateOptions {
                this.limits = limits
                allowTrailingData = true
                stopAfterBytes = maxBytes.toLong()
            }
            val result = try {
                Inflate.decodeRange(comp, 0, comp.size, options, "deflate") { output, listener ->
                    Inflate.inflateInto(comp, 0, comp.size, output, deflate64 = member.method == 9, onBlock = listener)
                }
            } catch (error: InflateException) {
                if (error.error == InflateError.DATA_DID_NOT_TERMINATE && span < available) {
                    span = minOf(available, span * 2)
                    continue
                }
                throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
            } catch (error: ArchiveException) {
                throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
            }
            if (!result.isStopped) {
                // The whole stream fit in the prefix, so check it as a read would.
                if (member.sizedByDescriptor) {
                    checkDescriptorAfter(member, comp, result.inputConsumed, result.output, dataStart, crcCheck())
                } else {
                    throw ArchiveFormatException("ZIP: output size ${result.output.size} differs from declared size ${entry.size}", dataStart, entry.name)
                }
            }
            return result.output
        }
    }

    private fun readTo(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits, check: CrcCheck): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "ZIP")
        val member = directory.memberOf(this, listed)
        val method = if (member.aesStrength != 0) member.aesMethod else member.method
        // A method binding owns ZIP's framing of its method. STORE and DEFLATE stream through the
        // reader's own engines; a registry that replaces one decodes in memory, through it.
        // Another method streams through the decoder registered for it.
        val binding = binding(codecs, method)
        val own = when (method) {
            0 -> Store
            8 -> DeflateDecoding
            9 -> Deflate64Decoding
            else -> null
        }
        val registered = codecs.decoderForZipMethod(method)
        val codec = if (own != null) own.takeIf { registered === it } else registered
        val cipher = !listed.isEncrypted || listed.encryption == ArchiveEncryption.ZIP_CRYPTO_INSECURE ||
            (member.aesStrength != 0 && listed.encryption != null && listed.encryption != ArchiveEncryption.UNSUPPORTED)
        if (member.flags and 0x20 != 0 || (binding == null && codec == null) || member.sizedByDescriptor || !cipher) {
            val bytes = readListed(member, limits, check)
            if (bytes.isNotEmpty()) sink.write(bytes, 0, bytes.size)
            return bytes.size.toLong()
        }
        return withEntryContext(listed.name, listed.dataOffset) { stream(member, method, binding, codec, sink, limits, check) }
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

    /** A source over `source[from, to)`, which the caller has range-checked. */
    private fun span(source: RandomAccessSource, from: Long, to: Long): ByteSource {
        var position = from
        return ByteSource { into, offset, length ->
            if (position == to) -1 else {
                val n = minOf(length.toLong(), to - position).toInt()
                source.readFullyInto(position, into, n, offset)
                position += n
                n
            }
        }
    }

    /**
     * Stream a member: its data is read as the decoder needs it, decrypted on the way for
     * ZipCrypto and WinZip AES, and the output written as it is produced, so neither side is held
     * whole. The size and CRC-32 are checked at the end, after the data was written. A WinZip AES
     * member's authentication code is checked over the whole ciphertext first, in a pass of its
     * own, so nothing is decrypted unless it matches, as in a whole read.
     */
    private fun stream(member: Member, method: Int, binding: MethodDecoder?, codec: Decoder?, sink: ByteSink, limits: ArchiveLimits, check: CrcCheck): Long {
        val entry = member.entry
        val source = ownedSource.source
        val local = source.readFully(entry.dataOffset, 30)
        val dataStart = validateLocalHeader(member, local, source)
        limits.checkOutputSize(entry.size)
        limits.checkRatio(entry.compressedSize, entry.size)
        if (!entry.isEncrypted && method == 0 && entry.compressedSize != entry.size) {
            throw ArchiveFormatException("ZIP: stored compressed size ${entry.compressedSize} differs from output size ${entry.size}", dataStart, entry.name)
        }
        // Ask for the password before reading any ciphertext.
        val password = if (entry.isEncrypted) {
            val field = entry.dataOffset + if (member.method == 99) 8 else 6
            val password = passwords?.password(entry.name)?.copyOf() // wipe our copy, never the provider's array
                ?: throw ArchivePasswordException("ZIP: entry is encrypted and no password was supplied", field, entry.name)
            if (member.aesStrength != 0 && password.isEmpty()) {
                throw ArchivePasswordException("ZIP: entry is encrypted with WinZip AES and the password is empty", field, entry.name)
            }
            password
        } else null
        source.requireRange(dataStart, entry.compressedSize)
        val zipCrypto = password != null && member.aesStrength == 0
        var material: ByteArray? = null
        try {
            val plain: ByteSource = when {
                password == null -> span(source, dataStart, dataStart + entry.compressedSize)
                zipCrypto -> zipCryptoSource(member, local, password, dataStart)
                else -> {
                    val strength = member.aesStrength
                    val saltLength = WinZipAes.saltLength(strength)
                    val cipherStart = dataStart + saltLength + 2
                    val cipherLength = entry.compressedSize - (saltLength + 2 + WinZipAes.TAG_SIZE)
                    if (cipherLength < 0) throw ArchiveFormatException("ZIP: WinZip AES data is shorter than its salt and tag", dataStart, entry.name)
                    val keys = try {
                        WinZipAes.keys(crypto, password, strength, source.readFullyChecked(dataStart, saltLength + 2L))
                    } catch (error: ArchiveException) {
                        throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
                    }
                    material = keys
                    val tag = authenticate(keys, strength, cipherStart, cipherLength, dataStart, entry.name)
                    aesSource(keys, strength, cipherStart, cipherLength, tag, dataStart, entry.name)
                }
            }
            val written = decodeStream(member, method, binding, codec, plain, sink, limits, check, dataStart)
            return written
        } catch (error: ArchiveException) {
            // ZipCrypto has no authentication, so a wrong password that passes its one-byte
            // check surfaces as undecodable data or a CRC mismatch: a password problem.
            if (zipCrypto && error !is DecompressionBombException && error !is ArchivePasswordException) {
                throw ArchivePasswordException("ZIP: wrong password or corrupt data", dataStart, entry.name, error)
            }
            throw error
        } finally {
            password?.fill('\u0000')
            material?.fill(0)
        }
    }

    /** ZipCrypto: test the password on the 12-byte header, then decrypt the payload as it is read. */
    private fun zipCryptoSource(member: Member, local: ByteArray, password: CharArray, dataStart: Long): ByteSource {
        val entry = member.entry
        if (entry.compressedSize < 12) throw ArchiveFormatException("ZIP: encrypted data is shorter than its 12-byte header", dataStart, entry.name)
        val source = ownedSource.source
        val utf8 = password.utf8()
        val cipher = try { ZipCrypto(utf8) } finally { utf8.fill(0) }
        val check = ((entry.crc32 ?: 0L) ushr 24).toInt() and 0xFF
        val timeCheck = if (member.flags and 0x08 != 0) readU16Le(local, 10) ushr 8 else null
        try {
            cipher.header(source.readFullyChecked(dataStart, 12), check, timeCheck)
        } catch (error: ArchiveException) {
            throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
        }
        val payload = span(source, dataStart + 12, dataStart + entry.compressedSize)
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
    private fun authenticate(material: ByteArray, strength: Int, cipherStart: Long, cipherLength: Long, dataStart: Long, name: String): ByteArray {
        val source = ownedSource.source
        val mac = WinZipAes.Mac(material, strength)
        try {
            val piece = ByteArray(minOf(cipherLength, AES_PIECE.toLong()).toInt())
            var done = 0L
            while (done < cipherLength) {
                val n = minOf(piece.size.toLong(), cipherLength - done).toInt()
                source.readFullyInto(cipherStart + done, piece, n)
                mac.update(piece, 0, n)
                done += n
            }
            val tag = source.readFullyChecked(cipherStart + cipherLength, WinZipAes.TAG_SIZE.toLong())
            mac.check(tag)
            return tag
        } catch (error: ArchiveException) {
            throw error.withEntryContext(name, dataStart, relativeOffset = true)
        } finally {
            mac.clear()
        }
    }

    /**
     * WinZip AES ciphertext decrypted a piece at a time, each piece whole blocks of the keystream.
     * The source may return other bytes than [authenticate] read, so the authentication code is
     * computed again over the bytes decrypted here and checked before the last piece is released.
     */
    private fun aesSource(material: ByteArray, strength: Int, cipherStart: Long, cipherLength: Long, tag: ByteArray, dataStart: Long, name: String): ByteSource {
        val source = ownedSource.source
        val buffer = ByteArray(minOf(cipherLength, AES_PIECE.toLong()).toInt())
        var mac: WinZipAes.Mac? = WinZipAes.Mac(material, strength)
        var decrypted = 0L
        var at = 0
        var end = 0
        return ByteSource { into, offset, length ->
            if (at == end) {
                if (decrypted == cipherLength) {
                    mac?.let { m -> mac = null; checkAgain(m, tag, dataStart, name) }
                    return@ByteSource -1
                }
                val n = minOf(buffer.size.toLong(), cipherLength - decrypted).toInt()
                source.readFullyInto(cipherStart + decrypted, buffer, n)
                mac?.update(buffer, 0, n)
                if (decrypted + n == cipherLength) mac?.let { m -> mac = null; checkAgain(m, tag, dataStart, name) }
                WinZipAes.xorKeystream(crypto, material, strength, buffer, 0, n, 1 + decrypted / 16)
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

    private fun checkAgain(mac: WinZipAes.Mac, tag: ByteArray, dataStart: Long, name: String) {
        try {
            mac.check(tag)
        } catch (error: ArchiveException) {
            throw error.withEntryContext(name, dataStart, relativeOffset = true)
        }
    }

    /** Decode [plain], the member's data after any decryption, to [sink], and check the size and CRC-32. */
    private fun decodeStream(
        member: Member, method: Int, binding: MethodDecoder?, codec: Decoder?, plain: ByteSource,
        sink: ByteSink, limits: ArchiveLimits, check: CrcCheck, dataStart: Long,
    ): Long {
        val entry = member.entry
        val crc = Crc32()
        val checked = ByteSink { bytes, offset, length ->
            crc.update(bytes, offset, length)
            sink.write(bytes, offset, length)
        }
        var count = 0L
        val capped = ByteSink { bytes, offset, length ->
            if (count + length > entry.size) {
                // Relative to the data, like the decoder's own errors; the catch below adds dataStart.
                throw ArchiveFormatException("ZIP: output passes the declared size ${entry.size}", 0)
            }
            count += length
            checked.write(bytes, offset, length)
        }
        // Output is held to the declared size, whose ratio was checked before, so the decoder's
        // running ratio check, against the bytes read so far, would add nothing.
        val relaxed = limits.copy { maxCompressionRatio = Int.MAX_VALUE }
        try {
            when {
                binding != null -> binding.decode(MethodInput("zip", method.toString(), ZipLegacy.properties(method, member.flags), entry.size, relaxed, plain), capped)
                codec === Store -> {
                    val chunk = ByteArray(minOf(maxOf(entry.size, 1L), 1L shl 20).toInt())
                    while (true) {
                        val n = plain.read(chunk, 0, chunk.size)
                        if (n < 0) break
                        if (count + n > entry.size) {
                            throw ArchiveFormatException("ZIP: stored data is longer than the output size ${entry.size}", 0)
                        }
                        capped.write(chunk, 0, n)
                    }
                }
                codec === DeflateDecoding || codec === Deflate64Decoding -> {
                    val input = SourceBuffer(plain)
                    val output = Inflate.Output(relaxed, Int.MAX_VALUE, expectedSize = entry.size, sink = capped, reserveInputSize = false)
                    Inflate.inflateFrom(input, output, deflate64 = codec === Deflate64Decoding)
                    if (!input.atEnd()) throw ArchiveFormatException("deflate: trailing bytes after stream", input.streamPosition)
                    output.finish()
                }
                else -> codec!!.decompress(plain, capped, relaxed)
            }
        } catch (error: ArchiveException) {
            throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
        }
        if (count != entry.size) throw ArchiveFormatException("ZIP: output size $count differs from declared size ${entry.size}", dataStart, entry.name)
        // WinZip AE-2 stores no CRC; its authentication code covers the data instead.
        if (member.aesVersion != 2) entry.crc32?.let { expected -> checkCrc(check, member, expected, crc.value(), dataStart) }
        return count
    }

    private fun readListed(member: Member, limits: ArchiveLimits, check: CrcCheck): ByteArray = withEntryContext(member.entry.name, member.entry.dataOffset) {
        val entry = member.entry
        val source = ownedSource.source
        val lh = source.readFully(entry.dataOffset, 30)
        val dataStart = validateLocalHeader(member, lh, source)
        val encryption = entry.encryption
        if (entry.isEncrypted && (encryption == null || encryption == ArchiveEncryption.UNSUPPORTED)) {
            val field = if (member.method == 99) 8 else 6
            throw ArchiveUnsupportedException("ZIP: this encryption scheme is not supported", entry.dataOffset + field, entry.name)
        }
        if (member.flags and 0x20 != 0) {
            throw ArchiveUnsupportedException("ZIP compressed patched data is not supported", entry.dataOffset + 6, entry.name)
        }
        if (member.sizedByDescriptor) return@withEntryContext readByDescriptor(member, dataStart, limits, check)

        limits.checkOutputSize(entry.size)
        limits.checkRatio(entry.compressedSize, entry.size)

        val method = if (member.aesStrength != 0) member.aesMethod else member.method
        // A method binding knows ZIP's own framing of the method; a plain decoder reads the data as it is.
        val binding = binding(codecs, method)
        val codec = if (binding != null) null else {
            val codecId = codecs.idForZipMethod(method)
                ?: throw ArchiveUnsupportedException(missingMethod(method), entry.dataOffset + 8, entry.name)
            codecs.decoderForZipMethod(method)
                ?: throw ArchiveUnsupportedException("ZIP method $method ($codecId) not implemented yet", entry.dataOffset + 8, entry.name)
        }
        if (!entry.isEncrypted && method == 0 && entry.compressedSize != entry.size) {
            throw ArchiveFormatException("ZIP: stored compressed size ${entry.compressedSize} differs from output size ${entry.size}", dataStart, entry.name)
        }
        // Ask for the password before reading any ciphertext.
        val password = if (entry.isEncrypted) {
            val field = entry.dataOffset + if (member.method == 99) 8 else 6
            val password = passwords?.password(entry.name)?.copyOf()
                ?: throw ArchivePasswordException("ZIP: entry is encrypted and no password was supplied", field, entry.name)
            if (member.aesStrength != 0 && password.isEmpty()) {
                throw ArchivePasswordException("ZIP: entry is encrypted with WinZip AES and the password is empty", field, entry.name)
            }
            password
        } else null
        // A stored entry's data is the result itself; too large for an array is a size error.
        val stored = if (method == 0) source.readEntryChecked(dataStart, entry.compressedSize) else source.readFullyChecked(dataStart, entry.compressedSize)
        val comp = if (password != null) decrypt(member, lh, stored, dataStart, password) else stored
        if (method == 0 && comp.size.toLong() != entry.size) {
            throw ArchiveFormatException("ZIP: stored compressed size ${comp.size} differs from output size ${entry.size}", dataStart, entry.name)
        }
        // ZipCrypto has no authentication, so a wrong password that passes its one-byte check
        // surfaces as undecodable data or a CRC mismatch; report that as a password problem.
        if (encryption == ArchiveEncryption.ZIP_CRYPTO_INSECURE) {
            try {
                return@withEntryContext decode(member, binding, codec, method, comp, dataStart, limits, check)
            } catch (error: ArchiveException) {
                if (error is DecompressionBombException) throw error
                throw ArchivePasswordException("ZIP: wrong password or corrupt data", dataStart, entry.name, error)
            }
        }
        return@withEntryContext decode(member, binding, codec, method, comp, dataStart, limits, check)
    }

    /** A data descriptor's fields: the CRC-32, the compressed size and the size. */
    private class Descriptor(val crc: Long, val compressed: Long, val size: Long)

    /** True when the entry's local header carries a ZIP64 extra field, so its descriptor has 8-byte sizes. */
    private fun hasZip64Extra(member: Member): Boolean {
        if (member.localExtraLength < 4) return false
        val extra = ownedSource.source.readFully(member.entry.dataOffset + 30 + member.localNameBytes.size, member.localExtraLength)
        var pos = 0
        while (extra.size - pos >= 4) {
            if (readU16Le(extra, pos) == 0x0001) return true
            pos += 4 + readU16Le(extra, pos + 2)
        }
        return false
    }

    /**
     * The stored entry's descriptor in [span]: the first place whose size fields equal the
     * distance from the start and whose CRC-32 matches the bytes before it, with or without the
     * signature. Failing that, the first signed descriptor whose sizes match, so a damaged entry
     * reads as a CRC-32 mismatch. Null when neither exists.
     */
    private fun storedDescriptor(span: ByteArray, zip64: Boolean): Descriptor? {
        val width = if (zip64) 8 else 4
        fun size(at: Int): Long = if (zip64) readI64Le(span, at) else readU32Le(span, at)
        val crc = Crc32()
        var crcTo = 0
        var damaged: Descriptor? = null
        var p = 0
        while (p + 4 + 2 * width <= span.size) {
            val signed = p + 8 + 2 * width <= span.size && readU32Le(span, p) == ZipFormat.DATA_DESCRIPTOR &&
                size(p + 8) == p.toLong() && size(p + 8 + width) == p.toLong()
            val bare = p > 0 && size(p + 4) == p.toLong() && size(p + 4 + width) == p.toLong()
            if (signed || bare) {
                crc.update(span, crcTo, p - crcTo)
                crcTo = p
                val actual = crc.value()
                if (signed && readU32Le(span, p + 4) == actual) return Descriptor(actual, p.toLong(), p.toLong())
                if (bare && readU32Le(span, p) == actual) return Descriptor(actual, p.toLong(), p.toLong())
                if (signed && damaged == null) damaged = Descriptor(readU32Le(span, p + 4), p.toLong(), p.toLong())
            }
            p++
        }
        return damaged
    }

    /** Check the descriptor at [at] in [comp] against a DEFLATE stream that took [at] bytes and gave [output]. */
    private fun checkDescriptorAfter(member: Member, comp: ByteArray, at: Int, output: ByteArray, dataStart: Long, check: CrcCheck) {
        val entry = member.entry
        val width = if (hasZip64Extra(member)) 8 else 4
        fun parse(base: Int): Descriptor? {
            if (base + 4 + 2 * width > comp.size) return null
            fun size(p: Int): Long = if (width == 8) readI64Le(comp, p) else readU32Le(comp, p)
            return Descriptor(readU32Le(comp, base), size(base + 4), size(base + 4 + width))
        }
        val candidates = listOfNotNull(
            if (at + 4 <= comp.size && readU32Le(comp, at) == ZipFormat.DATA_DESCRIPTOR) parse(at + 4) else null,
            parse(at),
        )
        if (candidates.isEmpty()) throw ArchiveFormatException("ZIP: missing data descriptor after the data", dataStart + at, entry.name)
        val found = candidates.firstOrNull { it.compressed == at.toLong() && it.size == output.size.toLong() }
            ?: throw ArchiveFormatException("ZIP: data descriptor sizes differ from the data", dataStart + at, entry.name)
        checkCrc(check, member, found.crc, Crc32.of(output), dataStart)
    }

    /** Read an entry that only its data descriptor sizes; see the class KDoc. */
    private fun readByDescriptor(member: Member, dataStart: Long, limits: ArchiveLimits, check: CrcCheck): ByteArray {
        val entry = member.entry
        val source = ownedSource.source
        if (entry.isEncrypted) {
            throw ArchiveUnsupportedException("ZIP: an encrypted entry sized only by its data descriptor is not supported", entry.dataOffset + 6, entry.name)
        }
        val method = member.method
        val builtIn = when (method) {
            0 -> Store
            8 -> DeflateDecoding
            9 -> Deflate64Decoding
            else -> null
        }
        if (builtIn == null || codecs.decoderForZipMethod(method) !== builtIn || codecs.method("zip", method.toString()) != null) {
            throw ArchiveUnsupportedException("ZIP method $method cannot be read without its sizes", entry.dataOffset + 8, entry.name)
        }
        val available = directory().boundaryAfter(entry.dataOffset) - dataStart
        if (method == 0) {
            val window = minOf(available, limits.maxUncompressedBytes + DESCRIPTOR_MAX, Int.MAX_VALUE - 8L)
            val span = source.readFullyChecked(dataStart, window)
            val found = storedDescriptor(span, hasZip64Extra(member))
            if (found == null) {
                if (window < available) limits.checkOutputSize(window)
                throw ArchiveFormatException("ZIP: no data descriptor matches the stored data", dataStart, entry.name)
            }
            limits.checkOutputSize(found.size)
            val data = span.copyOf(found.size.toInt())
            checkCrc(check, member, found.crc, Crc32.of(data), dataStart)
            return data
        }
        val comp = source.readFullyChecked(dataStart, available)
        val options = InflateOptions {
            this.limits = limits
            allowTrailingData = true
        }
        val result = try {
            Inflate.decodeRange(comp, 0, comp.size, options, "deflate") { output, listener ->
                Inflate.inflateInto(comp, 0, comp.size, output, deflate64 = method == 9, onBlock = listener)
            }
        } catch (error: ArchiveException) {
            throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
        }
        checkDescriptorAfter(member, comp, result.inputConsumed, result.output, dataStart, check)
        return result.output
    }

    private fun decrypt(member: Member, local: ByteArray, stored: ByteArray, dataStart: Long, password: CharArray): ByteArray {
        val entry = member.entry
        try {
            return if (member.aesStrength != 0) {
                WinZipAes.decrypt(crypto, password, member.aesStrength, stored)
            } else {
                val check = ((entry.crc32 ?: 0L) ushr 24).toInt() and 0xFF
                val timeCheck = if (member.flags and 0x08 != 0) readU16Le(local, 10) ushr 8 else null
                password.utf8().let { utf8 -> try { ZipCrypto(utf8) } finally { utf8.fill(0) } }.decrypt(stored, check, timeCheck)
            }
        } catch (error: ArchiveException) {
            throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
        } finally {
            password.fill('\u0000')
        }
    }

    private fun decode(member: Member, binding: MethodDecoder?, codec: Decoder?, method: Int, comp: ByteArray, dataStart: Long, limits: ArchiveLimits, check: CrcCheck): ByteArray {
        val entry = member.entry
        val out = try {
            when {
                binding != null -> binding.decodeToArray(MethodInput("zip", method.toString(), ZipLegacy.properties(method, member.flags), entry.size, limits, ByteSource.of(comp)))
                codec === DeflateDecoding -> Inflate.inflateExact(comp, limits, entry.size)
                codec === Deflate64Decoding -> Inflate.inflateExact(comp, limits, entry.size, deflate64 = true)
                // readFullyChecked allocated this result; no source storage is shared.
                codec === Store -> comp
                else -> codec!!.decompress(comp, limits)
            }
        } catch (error: ArchiveException) {
            throw error.withEntryContext(entry.name, dataStart, relativeOffset = true)
        }

        limits.checkOutputSize(out.size.toLong())
        limits.checkRatio(entry.compressedSize, out.size.toLong())
        if (out.size.toLong() != entry.size) {
            throw ArchiveFormatException("ZIP: output size ${out.size} differs from declared size ${entry.size}", dataStart, entry.name)
        }

        // WinZip AE-2 stores no CRC; its authentication code covers the data instead.
        if (member.aesVersion != 2) {
            entry.crc32?.let { expected -> checkCrc(check, member, expected, Crc32.of(out), dataStart) }
        }
        return out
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
            if (flags != member.flags) {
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
            if (extraLength != member.localExtraLength) {
                throw ArchiveFormatException("ZIP: local extra length changed since directory validation", offset + 28, entry.name)
            }
            source.requireRange(offset + 30, (nameLength + extraLength).toLong())
            if (!source.readFully(offset + 30, nameLength).contentEquals(member.localNameBytes)) {
                throw ArchiveFormatException("ZIP: local filename differs from the central directory", offset + 30, entry.name)
            }
            val dataStart = offset + 30 + nameLength + extraLength
            // An entry sized by its descriptor ends at the next local header, which bounds it already.
            if (!member.sizedByDescriptor) source.requireRange(dataStart, entry.compressedSize)
            dataStart
        }

    private fun validateMemberExtents(members: Collection<Member>, directoryOffset: Long) {
        val ordered = members.sortedBy { it.entry.dataOffset }
        for (index in ordered.indices) {
            val member = ordered[index]
            val next = ordered.getOrNull(index + 1)
            val boundary = next?.entry?.dataOffset ?: directoryOffset
            // validateLocalHeader bounded the fixed header, variable fields and
            // compressed range against the source; their sum cannot overflow.
            val end = member.entry.dataOffset + 30 + member.localNameBytes.size +
                member.localExtraLength + member.entry.compressedSize.coerceAtLeast(0)
            if (end > boundary) {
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
            val centralUnicode = if (!utf8) {
                unicodeName(cd, p + 46 + nameLen, p + 46 + nameLen + extraLen, nameBytes, cdOffset, name)
            } else null

            val extras = ZipExtraMetadata.parse(cd, p + 46 + nameLen, p + 46 + nameLen + extraLen)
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
                var ep = p + 46 + nameLen
                val extraStart = ep
                val extraEnd = ep + extraLen
                var found = false
                while (ep < extraEnd) {
                    if (extraEnd - ep < 4) throw ArchiveFormatException("ZIP: truncated extra field header", cdOffset + ep, name)
                    val id = readU16Le(cd, ep)
                    val sz = readU16Le(cd, ep + 2)
                    var dp = ep + 4
                    if (sz > extraEnd - dp) throw ArchiveFormatException("ZIP: truncated extra field", cdOffset + ep, name)
                    if (id == 0x0001) { // ZIP64 extended info: fields present in this order
                        if (found) throw ArchiveFormatException("ZIP: duplicate required ZIP64 extra field", cdOffset + ep, name)
                        found = true
                        val needed = (if (zip64Output) 8 else 0) + (if (zip64Compressed) 8 else 0) +
                            (if (zip64Offset) 8 else 0) + (if (zip64Disk) 4 else 0)
                        if (sz < needed) throw ArchiveFormatException("ZIP: truncated ZIP64 entry fields", cdOffset + dp, name)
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
                    ep += 4 + sz
                }
                if (!found) throw ArchiveFormatException("ZIP: missing required ZIP64 extra field", cdOffset + extraStart, name)
            }

            requireDisk(startDisk, diskFieldOffset, name)
            if (uncompSize < 0) throw ArchiveFormatException("ZIP: uncompressed size exceeds Long", cdOffset + p, name)
            localOffset = ZipEndRecord.shift(localOffset, prefixSize + diskStart(startDisk), localOffsetField, name)
            if (localOffset > cdOffset || cdOffset - localOffset < 30) {
                throw ArchiveFormatException("ZIP: local header overlaps the central directory", cdOffset, name)
            }
            val local = source.readFully(localOffset, 30)
            if (readU32Le(local, 0) != ZipFormat.LOC) {
                throw ArchiveFormatException("ZIP: invalid local file header", localOffset, name)
            }
            // Records that share one local header read the same bytes, so they must agree on how.
            val sharing = byOffset[localOffset]
            if (sharing != null && (sharing.method != method || sharing.flags != flags ||
                    sharing.entry.compressedSize.coerceAtLeast(0) != compSize || sharing.entry.size.coerceAtLeast(0) != uncompSize)
            ) {
                throw ArchiveFormatException("ZIP: records that share the local header at $localOffset disagree on method, flags or sizes", localOffset, name)
            }
            val sizedByDescriptor = flags and 0x08 != 0 && compSize == 0L && uncompSize == 0L && crc == 0L

            val aes = if (method == 99) winZipAes(cd, p + 46 + nameLen, p + 46 + nameLen + extraLen, cdOffset, name) else null
            val dataMethod = aes?.get(2) ?: method
            val provisional = ArchiveEntry(name, if (sizedByDescriptor) -1 else uncompSize, false) {
                compressedSize = if (sizedByDescriptor) -1 else compSize
                codec = codecs.idForZipMethod(dataMethod) ?: binding(codecs, dataMethod)?.id
                    ?: BOUND_ELSEWHERE[dataMethod] ?: CodecId("zip-method-$dataMethod")
                isEncrypted = flags and 0x41 != 0 || method == 99
                encryption = when {
                    method == 99 -> when (aes?.get(1)) {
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
            val localExtraLength = readU16Le(local, 28)
            val localNameBytes = sharing?.localNameBytes ?: nameBytes
            validateLocalHeader(
                Member(provisional, nameBytes, method, flags, localExtraLength, localNameBytes = localNameBytes, sizedByDescriptor = sizedByDescriptor),
                local, source,
            )
            val localUnicode = if (!utf8 && localExtraLength > 0) {
                val extraOffset = localOffset + 30 + nameLen
                val extra = source.readFully(extraOffset, localExtraLength)
                unicodeName(extra, 0, extra.size, nameBytes, extraOffset, name, lenient = true)
            } else null
            if (centralUnicode != null && localUnicode != null && centralUnicode != localUnicode) {
                throw ArchiveFormatException("ZIP: conflicting local and central Unicode Path names", nameOffset, name)
            }
            name = if (utf8) ArchiveNameDecoder.UTF8.decodeStoredName(nameBytes, nameOffset)
                else centralUnicode ?: localUnicode ?: nameDecoder.decodeStoredName(nameBytes, nameOffset)
            // An empty entry is also a directory when its attributes say so, as Info-ZIP and libarchive read it:
            // MS-DOS archivers set the directory attribute without always ending the name with "/".
            val attributeDirectory = uncompSize == 0L &&
                ((windowsAttributes ?: 0) and 0x10 != 0 || (unixMode ?: 0) and 0xF000 == 0x4000)
            val entry = provisional.copy { this.name = name; isDirectory = name.endsWith("/") || attributeDirectory }.withNameBytes(nameBytes)
            val member = Member(
                entry, nameBytes, method, flags, localExtraLength, aes?.get(0) ?: 0, aes?.get(1) ?: 0, aes?.get(2) ?: 0,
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
        return Directory(entries.issuedBy(this, limits), members, byName, offsets, cdOffset)
    }

    /** ZIP's own methods. */
    public companion object {
        /** The longest data descriptor: signature, CRC-32 and two 8-byte sizes. */
        private const val DESCRIPTOR_MAX = 24L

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
            .withDecoder(Store, 0).withDecoder(DeflateDecoding, 8).withDecoder(Deflate64Decoding, 9)

        /** The names of the ZIP methods that the built-in registry binds and [METHODS] leaves out. */
        private val BOUND_ELSEWHERE = mapOf(12 to CodecId.BZIP2, 14 to CodecId.LZMA, 20 to CodecId.ZSTD, 93 to CodecId.ZSTD, 95 to CodecId.XZ, 98 to CodecId.PPMD)

        /**
         * The method decoder for ZIP [method]: the one [codecs] binds, else the built-in decoder of
         * a legacy method (Shrink, Reduce, Implode) when [codecs] binds no codec to its number.
         */
        internal fun binding(codecs: CodecRegistry, method: Int): MethodDecoder? =
            codecs.method("zip", method.toString()) ?: if (codecs.idForZipMethod(method) == null) ZipLegacy.decoder(method) else null

        internal fun missingMethod(method: Int): String =
            BOUND_ELSEWHERE[method]?.let { MethodModules.missing("ZIP method $method", it) } ?: "ZIP method $method not supported"
    }

    /**
     * The WinZip AES extra field (0x9901) between [start] and [end] as (vendor version,
     * strength, actual method), or null when absent or malformed; reading then refuses it.
     */
    private fun winZipAes(bytes: ByteArray, start: Int, end: Int, base: Long, name: String): IntArray? {
        var pos = start
        while (end - pos >= 4) {
            val id = readU16Le(bytes, pos)
            val length = readU16Le(bytes, pos + 2)
            val data = pos + 4
            if (length > end - data) return null
            if (id == 0x9901) {
                if (length < 7 || bytes[data + 2] != 'A'.code.toByte() || bytes[data + 3] != 'E'.code.toByte()) return null
                val version = readU16Le(bytes, data)
                val strength = bytes[data + 4].toInt() and 0xFF
                if (version !in 1..2 || strength !in 1..3) return null
                return intArrayOf(version, strength, readU16Le(bytes, data + 5))
            }
            pos = data + length
        }
        return null
    }

    /** Optional Unicode payload failures fall back; broken framing and ambiguity do not. */
    private fun unicodeName(
        bytes: ByteArray, start: Int, end: Int, storedName: ByteArray, sourceOffset: Long, diagnosticName: String,
        lenient: Boolean = false,
    ): String? {
        var pos = start
        var result: String? = null
        var nameCrc: Long? = null
        while (pos < end) {
            // A local extra field may end in padding, as zipalign writes it: it only cross-checks
            // an optional name, so framing errors there end the scan instead of failing.
            if (end - pos < 4) {
                if (lenient) break
                throw ArchiveFormatException("ZIP: truncated extra field header", sourceOffset + pos, diagnosticName)
            }
            val id = readU16Le(bytes, pos)
            val length = readU16Le(bytes, pos + 2)
            val data = pos + 4
            if (length > end - data) {
                if (lenient) break
                throw ArchiveFormatException("ZIP: truncated extra field", sourceOffset + pos, diagnosticName)
            }
            if (id == 0x7075 && length >= 5 && bytes[data].toInt() == 1) {
                val crc = nameCrc ?: Crc32.of(storedName).also { nameCrc = it }
                if (readU32Le(bytes, data + 1) == crc) {
                    val candidate = try {
                        bytes.decodeToString(data + 5, data + length, throwOnInvalidSequence = true)
                    } catch (_: CharacterCodingException) { null }
                    if (candidate != null) {
                        if (result != null && result != candidate) {
                            throw ArchiveFormatException("ZIP: conflicting Unicode Path extra fields", sourceOffset + pos, diagnosticName)
                        }
                        result = candidate
                    }
                }
            }
            pos = data + length
        }
        return result
    }
}

/**
 * Times and owners from a central record's extra fields: NTFS (0x000a) times at 100 ns, the
 * Info-ZIP extended timestamp (0x5455), whose central copy holds only the modification
 * time, and Info-ZIP Unix ids (0x7875). These optional fields never fail a listing:
 * malformed framing ends the scan, and a malformed field is ignored.
 */
internal class ZipExtraMetadata private constructor() {
    var modified: ArchiveTime? = null
        private set
    var accessed: ArchiveTime? = null
        private set
    var created: ArchiveTime? = null
        private set
    var uid: Long? = null
        private set
    var gid: Long? = null
        private set

    companion object {
        fun parse(bytes: ByteArray, start: Int, end: Int): ZipExtraMetadata {
            val out = ZipExtraMetadata()
            var ntfs: Triple<ArchiveTime, ArchiveTime, ArchiveTime>? = null
            var extended: ArchiveTime? = null
            var pos = start
            while (end - pos >= 4) {
                val id = readU16Le(bytes, pos)
                val length = readU16Le(bytes, pos + 2)
                val data = pos + 4
                if (length > end - data) break
                when (id) {
                    0x5455 -> if (length >= 5 && bytes[data].toInt() and 1 != 0) {
                        extended = ArchiveTime(readU32Le(bytes, data + 1).toInt().toLong()) // signed 32-bit Unix time
                    }
                    // Reserved (4), then attributes; attribute 1 holds modified, accessed and created.
                    0x000A -> {
                        var at = data + 4
                        while (data + length - at >= 4) {
                            val tag = readU16Le(bytes, at)
                            val size = readU16Le(bytes, at + 2)
                            if (size > data + length - (at + 4)) break
                            if (tag == 1 && size >= 24) {
                                ntfs = Triple(
                                    ArchiveTime.fromFileTime(readI64Le(bytes, at + 4)),
                                    ArchiveTime.fromFileTime(readI64Le(bytes, at + 12)),
                                    ArchiveTime.fromFileTime(readI64Le(bytes, at + 20)),
                                )
                            }
                            at += 4 + size
                        }
                    }
                    // Version 1, then a size-prefixed little-endian uid and gid.
                    0x7875 -> if (length >= 3 && bytes[data].toInt() == 1) {
                        val uidSize = bytes[data + 1].toInt() and 0xFF
                        val gidAt = data + 2 + uidSize
                        if (uidSize in 1..8 && gidAt < data + length) {
                            val gidSize = bytes[gidAt].toInt() and 0xFF
                            if (gidSize in 1..8 && gidAt + 1 + gidSize <= data + length) {
                                out.uid = littleEndian(bytes, data + 2, uidSize)
                                out.gid = littleEndian(bytes, gidAt + 1, gidSize)
                            }
                        }
                    }
                }
                pos = data + length
            }
            val times = ntfs
            out.modified = times?.first ?: extended
            if (times != null) {
                out.accessed = times.second
                out.created = times.third
            }
            return out
        }

        private fun littleEndian(bytes: ByteArray, at: Int, size: Int): Long? {
            var value = 0L
            for (i in size - 1 downTo 0) value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
            // An 8-byte id past Long.MAX_VALUE is not a real id; report none.
            return value.takeIf { it >= 0 }
        }
    }
}
