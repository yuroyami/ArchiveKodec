package io.github.yuroyami.archivekodec.archive.rar

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.archive.readSharing
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ConcatenatedSource
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.VolumeResolver
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.rar.Rar15Unpacker
import io.github.yuroyami.archivekodec.codec.rar.Rar20Unpacker
import io.github.yuroyami.archivekodec.codec.rar.Rar29Unpacker
import io.github.yuroyami.archivekodec.codec.rar.Rar5Unpacker
import io.github.yuroyami.archivekodec.codec.rar.RarDecoder
import io.github.yuroyami.archivekodec.crypto.ArchiveEncryption
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.DosTime
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.jvm.JvmField

/**
 * RAR reader for both container versions: RAR 1.5 to 4.x ("RAR4", signature
 * `Rar!\x1A\x07\x00`) and RAR 5.0 and later ("RAR5", `Rar!\x1A\x07\x01\x00`).
 *
 * It lists every file and directory, with sizes, modification times, Unix modes for
 * archives made on Unix, and encryption. Stored members, RAR 1.5, RAR 2.0 (with its multimedia
 * blocks) and RAR 2.9 compressed members (what RAR 3.x and 4.x write: LZ77 and PPMd blocks, and
 * filters, run natively or in RAR's virtual machine) and RAR5 compressed members (including the
 * delta, x86 and ARM filters) are read and checked against their CRC-32, solid archives too; a
 * solid member decodes the members before it, and reading in listing order decodes each once.
 *
 * Multi-volume archives (`name.part1.rar`, `name.part2.rar`, ... or `name.rar`, `name.r00`,
 * `name.r01`, ...) are read when the reader is opened on the first volume with
 * [ArchiveOpenOptions.volumes]: the reader asks for the next volume while the one it reads says
 * the set continues, and a member split across volumes streams from one part to the next, each
 * part's CRC-32 checked. Without a resolver, a split member is listed but refused on read.
 *
 * Encrypted members and encrypted headers are read with a password from
 * [ArchiveOpenOptions.password] (asked with a null name for headers): RAR5's AES-256 with its
 * PBKDF2-HMAC-SHA256 key, whose password check value tells a wrong password before any data is
 * read, and RAR 3.x and 4.x's AES-128 with its SHA-1 key. RAR4 has no check value, so a wrong
 * password there shows as data that fails to decode or to match its CRC, reported as an
 * [ArchivePasswordException]. AES comes from [ArchiveOpenOptions.crypto]. RAR 1.5 and 2.0
 * encryption and RAR 7 compression with dictionaries over 4 GB are not supported: such members
 * are listed, and refused on read with an [ArchiveUnsupportedException] that names the reason.
 * A RAR5 member's BLAKE2sp hash is checked as its CRC-32 is, tweaked by the key when encrypted.
 *
 * The RAR5 window is refused above [ArchiveLimits.maxDecoderMemory]. RAR5 symbolic links read as
 * their target text, and hard links and file copies read as the member they point to. RAR4 names
 * use `/` for the stored `\` separator; RAR4 names without a Unicode form are decoded with
 * [nameDecoder] (UTF-8 by default). DOS times are read as UTC.
 *
 * Owns the supplied source, and the volumes it opens; close this reader to release them,
 * including after a failed operation. This reader is not thread-safe.
 */
public class RarReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader, DecodeGroups {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val nameDecoder: ArchiveNameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8
    private val volumes: VolumeResolver? = options.volumes
    private val passwords: ArchivePasswordProvider? = options.password
    private val crypto: CryptoProvider = options.crypto ?: BuiltInCryptoProvider

    /** How a member's data is encrypted: RAR4's AES-128 from a salt, or RAR5's AES-256. */
    private class Cipher(
        val rar5: Boolean,
        val salt: ByteArray?,
        /** RAR5: the iteration logarithm, the IV of each part, and the stored check value or null. */
        val count: Int = 0,
        val ivs: List<ByteArray> = emptyList(),
        val check: ByteArray? = null,
        val tweakedChecksums: Boolean = false,
        /** RAR4: whether the archive's RAR needs the SHA-1 flaw repeated. */
        val brokenHash: Boolean = false,
    )

    /** Where and how a listed member is stored, or why it cannot be read. */
    private class Item(
        val dataOffset: Long, val packed: Long, val crc: Long?,
        val refusal: String? = null, val target: ByteArray? = null, val linkTo: String? = null,
        /** RAR5 compression information when the member is compressed, else -1; for RAR4, only the solid flag. */
        val compression: Long = -1, val size: Long = 0,
        /** The RAR4 unpack version of a compressed member (15, 20, 26, 29 or 36), or 0 for RAR5. */
        val version: Int = 0,
        /** The member's data as (offset, length) pairs, one for each volume it spans. */
        val parts: LongArray = longArrayOf(dataOffset, packed),
        /** The CRC-32 of each part's packed data but the last, or null where a part has none. */
        val partCrcs: Array<Long?> = emptyArray(),
        val cipher: Cipher? = null,
        val name: String = "",
        /** RAR5: the BLAKE2sp digest of the member's data, from its hash record, or null. */
        val blake: ByteArray? = null,
    )

    private class Directory(val entries: List<ArchiveEntry>, val items: List<Item>) {
        /** For each compressed member, the first member of its solid stream (itself when alone); -1 for the others. */
        val streams: IntArray by lazy {
            var start = -1
            IntArray(items.size) { i ->
                if (items[i].compression < 0) return@IntArray -1
                if (start < 0 || items[i].compression and SOLID_FLAG == 0L) start = i
                start
            }
        }

        /** Each item's index, and the first member of each name that is not a link: built once, not searched per read. */
        val slots: Map<Item, Int> by lazy { HashMap<Item, Int>(items.size * 2).also { m -> items.forEachIndexed { i, item -> m[item] = i } } }
        val byName: Map<String, Int> by lazy {
            HashMap<String, Int>().also { m -> for (i in entries.indices) if (items[i].linkTo == null) m.getOrPut(entries[i].name) { i } }
        }
    }

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source

    override val format: ArchiveFormat = ArchiveFormat.RAR

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "RarReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    private fun directory(): Directory = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close() {
        unpacker = null
        keys.clear()
        lastCipher = null
        lastKey = null
        ownedSource.close()
    }

    /** The solid stream decoded so far: its first member and the last member fed to it. */
    private var unpacker: RarDecoder? = null
    private var unpackerStart = -1
    private var unpackerLast = -1
    private var unpackerWindow = 0L

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "RAR")
        val item = target(directory, listed, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            when {
                item.target != null -> item.target.copyOf()
                item.refusal != null -> throw ArchiveUnsupportedException("RAR: ${item.refusal}", item.dataOffset)
                listed.isDirectory -> ByteArray(0)
                else -> {
                    limits.checkOutputSize(item.size)
                    // A member without data has no bytes to measure against: count one.
                    limits.checkRatio(maxOf(item.packed, 1L), item.size)
                    requireByteArraySize(item.size, item.dataOffset)
                    // The declared size is reserved only when the packed data makes it plausible.
                    val reserve = if (item.size <= (1L shl 20) || item.size / 1024 <= item.packed) item.size else 1L shl 20
                    val data = ByteArrayBuilder(reserve.toInt())
                    stream(directory, item, limits) { bytes, offset, length -> data.append(bytes, offset, length) }
                    data.takeByteArray()
                }
            }
        }
    }

    /**
     * Stream a member, or a link to one, to [sink], its CRC-32 checked at the end: stored data
     * in pieces of at most 64 KiB, compressed data from the unpacker's window as it decodes, so
     * memory is the window (and for RAR5 a filter block) rather than the member.
     */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "RAR")
        val item = try {
            target(directory, listed, limits)
        } catch (_: ArchiveFormatException) {
            return super.read(listed, sink, limits)
        }
        if (item.target != null || item.refusal != null || listed.isDirectory) return super.read(listed, sink, limits)
        return withEntryContext(listed.name, listed.dataOffset) {
            limits.checkOutputSize(item.size)
            limits.checkRatio(maxOf(item.packed, 1L), item.size)
            stream(directory, item, limits, sink)
            item.size
        }
    }

    /**
     * Read [entries] in archive order. A solid stream is decoded once for all of its members, and a
     * hard link or file copy is written together with the member it names.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks) {
        val directory = directory()
        val ordered = directory.entries.inArchiveOrder(entries).sortedBy { payload(directory, it) }
        readSharing(ordered, limits, sinks) { a, b -> payload(directory, a) == payload(directory, b) }
    }

    /** The first member of the solid stream that holds [entry]'s data, or -1 when the data is stored. */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    override fun decodeGroup(entry: ArchiveEntry): Int {
        val directory = directory()
        return directory.streams[payload(directory, directory.entries.resolveIssued(this, entry, "RAR"))]
    }

    /** The index of the member whose data [entry] reads, or its own when it names none that exists. */
    private fun payload(directory: Directory, entry: ArchiveEntry): Int {
        val index = entry.slotIn(this)
        return directory.items[index].linkTo?.let { directory.byName[it] } ?: index
    }

    /** The item [listed] reads: itself, or for a hard link or file copy, its target. */
    private fun target(directory: Directory, listed: ArchiveEntry, limits: ArchiveLimits): Item {
        limits.checkOutputSize(listed.size)
        val item = directory.items[listed.slotIn(this)]
        if (item.linkTo == null) return item
        val index = directory.byName[item.linkTo] ?: -1
        if (index < 0) throw ArchiveFormatException("RAR: link target '${item.linkTo}' is not in the archive", listed.dataOffset, listed.name)
        // A link produces its target's data, so the limits apply to the target's size.
        limits.checkOutputSize(directory.items[index].size)
        return directory.items[index]
    }

    /** Write [item]'s bytes to [sink], checking its CRC-32: stored data as it is, compressed data decoded. */
    private fun stream(directory: Directory, item: Item, limits: ArchiveLimits, sink: ByteSink) {
        val crc = Crc32()
        val blake = if (item.blake != null) Blake2sp() else null
        val checked = ByteSink { bytes, offset, length ->
            crc.update(bytes, offset, length)
            blake?.update(bytes, offset, length)
            sink.write(bytes, offset, length)
        }
        lastCipher = null
        lastKey = null
        val cipher = item.cipher
        // Without a check value, a wrong password shows as undecodable data.
        val wrongPassword = cipher != null && (!cipher.rar5 || cipher.check == null || !Rar5Crypto.checkIsIntact(cipher.check))
        try {
            if (item.compression >= 0) {
                unpack(directory.items, directory.slots.getValue(item), limits, checked)
            } else {
                var left = item.size
                val pieces = pieces(item)
                while (left > 0) {
                    val piece = pieces() ?: throw ArchiveFormatException("RAR: stored data ends early", item.dataOffset)
                    val n = minOf(left, piece.size.toLong()).toInt()
                    checked.write(piece, 0, n)
                    left -= n
                }
            }
            checkCrc(item, crc.value())
            if (blake != null) checkBlake(item, blake.digest())
        } catch (error: ArchiveFormatException) {
            // RAR4's AES has no password check: a wrong password shows as undecodable data.
            if (wrongPassword) throw ArchivePasswordException("RAR: wrong password or damaged data", item.dataOffset, item.name, error)
            throw error
        }
    }

    private fun checkCrc(item: Item, actual: Long) {
        val expected = item.crc ?: return
        val cipher = item.cipher
        val value = if (cipher != null && cipher.rar5 && cipher.tweakedChecksums) rar5Key(cipher, item.name).tweakCrc(actual) else actual
        if (value != expected) throw ArchiveFormatException("RAR: CRC-32 mismatch", item.dataOffset)
    }

    private fun checkBlake(item: Item, actual: ByteArray) {
        val expected = item.blake ?: return
        val cipher = item.cipher
        val value = if (cipher != null && cipher.rar5 && cipher.tweakedChecksums) rar5Key(cipher, item.name).tweakHash(actual) else actual
        if (!value.contentEquals(expected)) throw ArchiveFormatException("RAR: BLAKE2sp mismatch", item.dataOffset)
    }

    /**
     * The member's packed data in pieces of at most 64 KiB, from each part in turn, each part's
     * CRC-32 checked where it has one, and decrypted when the member is encrypted.
     */
    private fun pieces(item: Item): () -> ByteArray? {
        val parts = item.parts
        for (i in parts.indices step 2) source.requireRange(parts[i], parts[i + 1])
        val cipher = item.cipher
        // RAR5 starts each part's encryption again from that part's IV; RAR4 runs on across parts.
        if (cipher != null && cipher.rar5 && parts.size > 2) {
            var part = -1
            var current: () -> ByteArray? = { null }
            return {
                var piece: ByteArray? = current()
                while (piece == null && (part + 1) * 2 < parts.size) {
                    part++
                    current = decrypt(item, rawPieces(item, part, part + 1), part)
                    piece = current()
                }
                piece
            }
        }
        val raw = rawPieces(item, 0, parts.size / 2)
        return if (cipher == null) raw else decrypt(item, raw, 0)
    }

    private fun decrypt(item: Item, raw: () -> ByteArray?, part: Int): () -> ByteArray? {
        val cipher = item.cipher!!
        return if (cipher.rar5) {
            val key = rar5Key(cipher, item.name)
            CbcPieces(crypto.aes(key.key), cipher.ivs.getOrElse(part) { cipher.ivs.last() }, raw)::next
        } else {
            val keyAndIv = rar4Key(cipher, item.name)
            CbcPieces(crypto.aes(keyAndIv.copyOfRange(16, 32)), keyAndIv.copyOf(16), raw)::next
        }
    }

    /** Parts [from] until [to] of [item], read in pieces, each checked against its part CRC-32. */
    private fun rawPieces(item: Item, from: Int, to: Int): () -> ByteArray? {
        var part = from
        var at = 0L
        var crc = Crc32()
        return fun(): ByteArray? {
            while (part < to) {
                val offset = item.parts[2 * part]
                val length = item.parts[2 * part + 1]
                if (at < length) {
                    val piece = source.readFully(offset + at, minOf(PIECE, length - at).toInt())
                    at += piece.size
                    crc.update(piece, 0, piece.size)
                    return piece
                }
                val expected = item.partCrcs.getOrNull(part)
                if (expected != null && part < item.partCrcs.size && crc.value() != expected) {
                    throw ArchiveFormatException("RAR: CRC-32 mismatch in the part of the member in volume ${part + 1}", offset)
                }
                part++
                at = 0
                crc = Crc32()
            }
            return null
        }
    }

    // ---- Keys ----

    private class Key(val password: CharArray, val salt: ByteArray?, val count: Int, val rar5: Rar5Crypto?, val rar4: ByteArray?) {
        fun clear() {
            password.fill('\u0000'); rar5?.clear(); rar4?.fill(0)
        }
    }

    /** Keys derived so far, by password and salt: deriving one costs thousands of hash rounds. */
    private val keys = object {
        private val cached = ArrayList<Key>()
        fun find(password: CharArray, salt: ByteArray?, count: Int, rar5: Boolean) = cached.firstOrNull {
            it.count == count && (it.rar5 != null) == rar5 && (it.salt?.contentEquals(salt) ?: (salt == null)) && it.password.contentEquals(password)
        }
        fun add(key: Key) {
            if (cached.size >= MAX_KEYS) cached.removeAt(0).clear()
            cached += key
        }
        fun clear() {
            for (key in cached) key.clear()
            cached.clear()
        }
    }

    private fun password(name: String?, offset: Long?): CharArray =
        passwords?.password(name)?.copyOf() // wiped after use: our copy, never the provider's array
            ?: throw ArchivePasswordException(
                if (name == null) "RAR: the headers are encrypted and no password was supplied"
                else "RAR: the member is encrypted and no password was supplied", offset, name)

    /**
     * The key of the member being read, so that one read asks the password provider once
     * however many volumes the member spans; each read starts without it.
     */
    private var lastCipher: Cipher? = null
    private var lastKey: Any? = null

    /** The RAR5 key for [cipher], checked against its check value when it has one. */
    private fun rar5Key(cipher: Cipher, name: String?, offset: Long? = null): Rar5Crypto {
        if (cipher === lastCipher) return lastKey as Rar5Crypto
        if (cipher.count > Rar5Crypto.MAX_COUNT) {
            throw ArchiveUnsupportedException("RAR: 2^${cipher.count} key derivation rounds exceed the 2^${Rar5Crypto.MAX_COUNT} supported", offset, name)
        }
        val password = password(name, offset)
        val key = keys.find(password, cipher.salt, cipher.count, true)?.rar5
            ?: Rar5Crypto.derive(crypto, password, cipher.salt!!, cipher.count).also { keys.add(Key(password.copyOf(), cipher.salt, cipher.count, it, null)) }
        password.fill('\u0000')
        val check = cipher.check
        if (check != null && Rar5Crypto.checkIsIntact(check) && !key.matches(check)) {
            throw ArchivePasswordException("RAR: wrong password", offset, name)
        }
        lastCipher = cipher
        lastKey = key
        return key
    }

    /** The RAR4 IV and key for [cipher]. */
    private fun rar4Key(cipher: Cipher, name: String?): ByteArray {
        if (cipher === lastCipher) return lastKey as ByteArray
        val password = password(name, null)
        val count = if (cipher.brokenHash) 1 else 0
        val key = keys.find(password, cipher.salt, count, false)?.rar4
            ?: Rar4Crypto.keyAndIv(password, cipher.salt, cipher.brokenHash).also { keys.add(Key(password.copyOf(), cipher.salt, count, null, it)) }
        password.fill('\u0000')
        lastCipher = cipher
        lastKey = key
        return key
    }

    private fun fail(message: String, offset: Long? = null): Nothing = throw ArchiveFormatException("RAR: $message", offset)

    /**
     * Decode compressed member [index] to [sink]. A solid member needs every compressed member
     * before it back to the start of its stream, so the unpacker is kept: reading members in
     * order decodes each once.
     */
    private fun unpack(items: List<Item>, index: Int, limits: ArchiveLimits, sink: ByteSink) {
        fun solid(i: Int) = items[i].compression and SOLID_FLAG != 0L
        var start = index
        if (solid(index)) {
            var j = index - 1
            while (j >= 0) {
                if (items[j].compression >= 0) {
                    start = j
                    if (!solid(j)) break
                } else if (items[j].refusal != null && items[j].packed > 0) {
                    throw ArchiveUnsupportedException("RAR: this solid member follows one that cannot be decoded: ${items[j].refusal}", items[index].dataOffset)
                }
                j--
            }
        }
        val version = items[start].version
        // A kept window is reused only while this call's limits would allow it too: its window,
        // and for RAR 2.9 the PPMd model it already holds. A resumed RAR 2.9 unpacker then
        // answers to this call's limit for any model a later block starts. No local holds the
        // kept unpacker, so one that is not resumed can be collected before the new one is made.
        val resume = unpacker.let { current ->
            current != null && unpackerStart == start && unpackerLast < index && unpackerWindow <= limits.maxDecoderMemory &&
                (current !is Rar29Unpacker || current.ppmdMemory <= limits.maxDecoderMemory)
        }
        if (resume) (unpacker as? Rar29Unpacker)?.maxPpmdMemory = limits.maxDecoderMemory
        // A stream that does not resume lets the kept one go before the new one takes its memory.
        if (!resume) {
            unpacker = null
            unpackerStart = -1
            unpackerLast = -1
        }
        limits.checkOutputSize(items[index].size)
        val worker = if (resume) unpacker!! else when (version) {
            0 -> {
                var total = 0L
                var j = start
                while (j < items.size && (j == start || items[j].compression < 0 || solid(j))) {
                    if (items[j].compression >= 0) total += items[j].size
                    j++
                }
                val dictionary = DICTIONARY_UNIT shl ((items[start].compression ushr 10) and 15).toInt()
                val needed = maxOf(1L, minOf(dictionary, total))
                var window = 1L
                while (window < needed) window = window shl 1
                if (window > limits.maxDecoderMemory || window > MAX_WINDOW) {
                    throw DecompressionBombException(
                        "RAR: a $window B window exceeds the decoder memory limit ${minOf(limits.maxDecoderMemory, MAX_WINDOW)} B")
                }
                Rar5Unpacker(window.toInt(), dictionary).also { unpackerWindow = window }
            }
            else -> {
                // RAR 1.5 uses a 64 KiB window, RAR 2.0 1 MiB and RAR 2.9 4 MiB; RAR 2.9's PPMd
                // model is checked when a block starts one.
                val window = when (version) {
                    15 -> RAR15_WINDOW
                    20, 26 -> RAR20_WINDOW
                    else -> RAR29_WINDOW
                }
                if (window > limits.maxDecoderMemory) {
                    throw DecompressionBombException("RAR: a $window B window exceeds the decoder memory limit ${limits.maxDecoderMemory} B")
                }
                unpackerWindow = window
                when (version) {
                    15 -> Rar15Unpacker()
                    20, 26 -> Rar20Unpacker()
                    else -> Rar29Unpacker(limits.maxDecoderMemory)
                }
            }
        }
        unpacker = worker
        unpackerStart = start
        val first = if (resume) unpackerLast + 1 else start
        // The window holds the members up to unpackerLast only once each decode returned. Any
        // failure part way leaves it out of step with the stream, so it is dropped.
        unpackerLast = first - 1
        try {
            // Predecessors in a solid stream are decoded without a sink and not returned, so the
            // output limit covers the requested member and the skipped-data check covers them.
            var skipped = 0L
            var skippedPacked = 0L
            for (j in first..index) {
                val item = items[j]
                if (item.compression < 0) continue
                if (j != index) {
                    limits.checkRatio(maxOf(item.packed, 1L), item.size)
                    skipped = if (item.size > Long.MAX_VALUE - skipped) Long.MAX_VALUE else skipped + item.size
                    skippedPacked += item.packed
                    limits.checkSkipped(skippedPacked, skipped)
                }
                // An empty RAR4 member has no data and leaves the stream untouched, as RAR writes it.
                if (item.version != 0 && item.size == 0L) {
                    unpackerLast = j
                    continue
                }
                val length = if (item.cipher != null) item.packed and 15L.inv() else item.packed
                worker.unpack(pieces(item), length, item.size, if (j == index) sink else null)
                unpackerLast = j
            }
        } catch (error: Throwable) {
            unpacker = null
            unpackerStart = -1
            unpackerLast = -1
            throw error
        }
    }

    // ---- Listing, across volumes ----

    /** A member's part in one volume, before the parts are joined. */
    private class Part(
        val entry: ArchiveEntry, val item: Item, val nameBytes: ByteArray,
        val splitBefore: Boolean, val splitAfter: Boolean, val partCrc: Long?,
    )

    private inner class Listing {
        val entries = ArrayList<ArchiveEntry>()
        val items = ArrayList<Item>()
        private var pending = ArrayList<Part>()

        fun add(entry: ArchiveEntry, item: Item) {
            limits.checkEntryCount(entries.size + 1)
            entries.add(entry)
            items.add(item)
        }

        /** Take one volume's part of a member, joining it to the parts before it. */
        fun accept(part: Part) {
            if (pending.isNotEmpty() && (!part.splitBefore || !part.nameBytes.contentEquals(pending[0].nameBytes))) {
                flushPending("the member continues in a volume that is missing")
            }
            if (part.splitBefore && pending.isEmpty()) {
                add(part.entry, refused(part.item, "the member begins in an earlier volume; open the first volume"))
                return
            }
            // A member's parts are the volumes it spans: bounded as maxSegments bounds one entry's pieces.
            if (part.splitAfter || pending.isNotEmpty()) {
                if (pending.size + 1 > limits.maxSegments) {
                    throw DecompressionBombException("RAR: a member spans more than ${limits.maxSegments} parts", part.item.dataOffset, part.entry.name, null)
                }
            }
            if (part.splitAfter) {
                pending.add(part)
                return
            }
            if (pending.isEmpty()) {
                add(part.entry, part.item)
                return
            }
            pending.add(part)
            join()
        }

        /** Join the pending parts, the last of which ends the member. */
        private fun join() {
            val parts = pending
            pending = ArrayList()
            val last = parts.last()
            val first = parts.first()
            val offsets = LongArray(parts.size * 2)
            var packed = 0L
            for ((i, part) in parts.withIndex()) {
                offsets[2 * i] = part.item.dataOffset
                offsets[2 * i + 1] = part.item.packed
                packed += part.item.packed
            }
            val lastItem = last.item
            val refusal = parts.firstNotNullOfOrNull { it.item.refusal }
                ?: if (lastItem.compression < 0 && !last.entry.isDirectory && lastItem.target == null && lastItem.linkTo == null &&
                    lastItem.cipher == null && packed != lastItem.size) "a stored member holds $packed bytes for ${lastItem.size}" else null
            val cipher = lastItem.cipher?.let { c ->
                if (c.rar5) Cipher(true, c.salt, c.count, parts.map { it.item.cipher?.ivs?.firstOrNull() ?: c.ivs.first() }, c.check, c.tweakedChecksums)
                else c
            }
            val item = Item(
                first.item.dataOffset, packed, lastItem.crc, refusal, lastItem.target, lastItem.linkTo,
                lastItem.compression, lastItem.size, lastItem.version, offsets,
                Array(parts.size - 1) { parts[it].partCrc }, cipher, lastItem.name, lastItem.blake,
            )
            add(last.entry.copy { compressedSize = if (last.entry.isDirectory) 0 else packed }.locatedAt(first.item.dataOffset), item)
        }

        /** A member whose next part never came: listed, refused on read. */
        fun flushPending(reason: String) {
            if (pending.isEmpty()) return
            val first = pending.first()
            pending = ArrayList()
            add(first.entry, refused(first.item, reason))
        }

        fun refused(item: Item, reason: String) = Item(item.dataOffset, item.packed, item.crc, reason, name = item.name)
    }

    private fun parse(): Directory {
        val start = source.readFully(0, minOf(source.size, 8L).toInt())
        val listing = Listing()
        val rar5 = when {
            start.size >= 8 && start.copyOf(8).contentEquals(RAR5_SIGNATURE) -> true
            start.size >= 7 && start.copyOf(7).contentEquals(RAR4_SIGNATURE) -> false
            else -> fail("missing Rar! signature", 0)
        }
        val rar4Parser = if (rar5) null else Rar4(listing)
        val rar5Parser = if (rar5) Rar5(listing) else null
        var volume = 0
        var begin = 0L
        var end = source.size
        while (true) {
            val more: Boolean? = rar5Parser?.parse(begin, end) ?: rar4Parser!!.parse(begin, end)
            if (more == false) break
            val resolver = volumes
            if (resolver == null) {
                listing.flushPending("the member continues in the next volume; give a VolumeResolver (ArchiveOpenOptions.volumes) to read it")
                break
            }
            if (source !is ConcatenatedSource) ownedSource.replace { ConcatenatedSource(it, resolver, limits.maxSegments) }
            val joined = source as ConcatenatedSource
            volume++
            if (volume >= joined.volumeCount) {
                // Without an end block saying so (more == null) a set may simply end here; a member split after this volume may not.
                listing.flushPending("the member continues in ${resolver.name(volume)}, which is missing (volume $volume)")
                break
            }
            begin = joined.volumeStart(volume)
            end = begin + joined.volumeSize(volume)
            val signature = source.readFully(begin, minOf(end - begin, 8L).toInt())
            val matches = if (rar5) signature.size >= 8 && signature.copyOf(8).contentEquals(RAR5_SIGNATURE)
                else signature.size >= 7 && signature.copyOf(7).contentEquals(RAR4_SIGNATURE)
            if (!matches) fail("${resolver.name(volume)} is not a volume of this RAR archive", begin)
        }
        listing.flushPending("the member continues in a volume that is missing")
        return Directory(listing.entries.issuedBy(this, options), listing.items)
    }

    // ---- RAR 1.5 to 4.x ----

    private inner class Rar4(private val listing: Listing) {
        private var archiveFlags = 0
        private var encryptVersion = 0
        private var sawFile = false

        /**
         * List one volume, from [begin] to [end]. Returns true when the set continues in a next
         * volume, null when it may (an old volume without an end block), and false when it ends.
         */
        fun parse(begin: Long, end: Long): Boolean? {
            var position = begin + RAR4_SIGNATURE.size
            var volume = false
            // Each volume starts with its main header, never encrypted.
            archiveFlags = 0
            while (position + 7 <= end) {
                val encrypted = archiveFlags and MAIN_ENCRYPTED_HEADERS != 0
                val header: ByteArray
                val stored: Long // the header's size on disk
                if (encrypted) {
                    if (position + 8 + 16 > end) break
                    val salt = source.readFully(position, 8)
                    val keyAndIv = rar4Key(Cipher(false, salt, brokenHash = encryptVersion < 36), null)
                    val first = decryptCbc(crypto, keyAndIv.copyOfRange(16, 32), keyAndIv.copyOf(16), source.readFully(position + 8, 16))
                    val headerSize = readU16Le(first, 5)
                    if (headerSize < 7) throw ArchivePasswordException("RAR: wrong password or damaged headers", position)
                    val padded = (headerSize + 15) and 15.inv()
                    if (position + 8 + padded > end) throw ArchivePasswordException("RAR: wrong password or damaged headers", position)
                    header = decryptCbc(crypto, keyAndIv.copyOfRange(16, 32), keyAndIv.copyOf(16), source.readFully(position + 8, padded)).copyOf(headerSize)
                    stored = 8L + padded
                } else {
                    val base = source.readFully(position, 7)
                    val headerSize = readU16Le(base, 5)
                    if (headerSize < 7 || position + headerSize > end) fail("block header at $position has size $headerSize", position)
                    header = source.readFully(position, headerSize)
                    stored = headerSize.toLong()
                }
                val crc = readU16Le(header, 0)
                val type = header[2].toInt() and 0xFF
                if (encrypted && type !in MAIN_HEADER..END_HEADER) throw ArchivePasswordException("RAR: wrong password or damaged headers", position)
                val flags = readU16Le(header, 3)
                val headerSize = header.size
                if (type in CHECKED_BLOCKS && crc16(header, headerSize) != crc && crc16(header, commentlessSize(type, flags, header)) != crc) {
                    if (encrypted) throw ArchivePasswordException("RAR: wrong password or damaged headers", position)
                    fail("block header CRC mismatch", position)
                }
                var dataSize = if ((flags and LONG_BLOCK != 0 || type == FILE_HEADER) && headerSize >= 11) readU32Le(header, 7) else 0L
                when (type) {
                    MAIN_HEADER -> {
                        archiveFlags = flags
                        volume = flags and MAIN_VOLUME != 0
                        encryptVersion = if (flags and MAIN_ENCRYPT_VERSION != 0 && headerSize >= 14) header[13].toInt() and 0xFF else 0
                    }
                    FILE_HEADER -> dataSize = file(header, flags, position + stored, position + stored + dataSize > end)
                    END_HEADER -> return flags and END_NEXT_VOLUME != 0
                }
                position += stored + dataSize
            }
            // A volume without an end block, as RAR 2.x wrote: the set goes on if a next volume exists.
            return if (volume) null else false
        }

        private fun crc16(header: ByteArray, size: Int): Int =
            if (size < 3 || size > header.size) -1 else (Crc32().apply { update(header, 2, size - 2) }.value() and 0xFFFF).toInt()

        /**
         * RAR 1.5 and 2.0 kept comments inside the main and file headers, and the header CRC
         * covers only what comes before the comment: the main header's fixed fields, or a file
         * header up to the end of its name. The size so covered, or -1.
         */
        private fun commentlessSize(type: Int, flags: Int, header: ByteArray): Int = when {
            type == MAIN_HEADER && flags and MAIN_COMMENT != 0 -> 13 + (if (flags and MAIN_ENCRYPT_VERSION != 0) 1 else 0)
            type == FILE_HEADER && flags and FILE_COMMENT != 0 && header.size >= 32 ->
                (if (flags and LARGE != 0) 40 else 32) + readU16Le(header, 26)
            else -> -1
        }

        /** Read one file header; return its data size. */
        private fun file(h: ByteArray, flags: Int, dataOffset: Long, truncated: Boolean): Long {
            val headerOffset = dataOffset - h.size
            if (h.size < 32) fail("file header is too short", headerOffset)
            val large = flags and LARGE != 0
            var packed = readU32Le(h, 7)
            var unpacked = readU32Le(h, 11)
            val host = h[15].toInt() and 0xFF
            val crc = readU32Le(h, 16)
            val time = readU32Le(h, 20).toInt()
            val version = h[24].toInt() and 0xFF
            val method = h[25].toInt() and 0xFF
            val nameSize = readU16Le(h, 26)
            val attributes = readU32Le(h, 28).toInt()
            var at = 32
            if (large) {
                if (h.size < 40) fail("file header is too short for its 64-bit sizes", headerOffset)
                packed = packed or (readU32Le(h, 32) shl 32)
                unpacked = unpacked or (readU32Le(h, 36) shl 32)
                at = 40
            }
            if (packed < 0 || unpacked < 0) fail("file sizes exceed the supported range", headerOffset)
            if (truncated) fail("file data at $dataOffset runs past the end of its volume", headerOffset)
            if (at + nameSize > h.size) fail("file name runs past its header", headerOffset)
            val raw = h.copyOfRange(at, at + nameSize)
            at += nameSize
            var salt: ByteArray? = null
            if (flags and SALT != 0) {
                if (at + 8 > h.size) fail("file salt runs past its header", headerOffset)
                salt = h.copyOfRange(at, at + 8)
                at += 8
            }
            var modified = DosTime.toEpochSeconds(time ushr 16, time and 0xFFFF)
            if (flags and EXT_TIME != 0 && at + 2 <= h.size && modified != null) {
                val timeFlags = readU16Le(h, at)
                // Only the modification time's extra precision is kept: its last bit adds a second.
                if ((timeFlags ushr 12) and 8 != 0 && (timeFlags ushr 12) and 4 != 0) modified += 1
            }
            // RAR4 separates directories with '\\' whatever system made the archive.
            val name = name(raw, flags, headerOffset).replace('\\', '/')
            // RAR 1.5 marks DOS directories by their attribute; later versions by the flags.
            val isDirectory = flags and DIRECTORY_MASK == DIRECTORY_MASK ||
                (version == 15 && host == HOST_MSDOS && attributes and 0x10 != 0 && flags and DIRECTORY_MASK != 0)
            val unix = host == HOST_UNIX || host == HOST_BEOS
            val encrypted = flags and ENCRYPTED != 0
            val splitBefore = flags and SPLIT_BEFORE != 0
            val splitAfter = flags and SPLIT_AFTER != 0
            val refusal = when {
                encrypted && version < 29 -> "the member uses RAR ${version / 10}.${version % 10} encryption; only RAR 3.x and later AES encryption is supported"
                !isDirectory && method != METHOD_STORE && version !in SUPPORTED_VERSIONS ->
                    "compression method ${method - METHOD_STORE} (${METHOD_NAMES.getOrElse(method - METHOD_STORE) { "unknown" }}) " +
                        "of RAR ${version / 10}.${version % 10} is not supported; RAR 1.5, 2.0 and 2.9 compression and stored members are read"
                !isDirectory && method != METHOD_STORE && method > METHOD_STORE + 5 -> "unknown compression method $method"
                !isDirectory && method == METHOD_STORE && !splitBefore && !splitAfter && !encrypted && packed != unpacked ->
                    "a stored member holds $packed bytes for $unpacked"
                else -> null
            }
            val entry = ArchiveEntry(if (isDirectory) "$name/" else name, if (isDirectory) 0 else unpacked, isDirectory) {
                lastModifiedEpochSeconds = modified
                compressedSize = if (isDirectory) 0 else packed
                codec = if (method == METHOD_STORE || isDirectory) CodecId.STORE else CodecId("rar")
                isEncrypted = encrypted
                encryption = if (encrypted) (if (version >= 29) RAR4_AES_128 else ArchiveEncryption.UNSUPPORTED) else null
                unixMode = if (unix) attributes and 0xFFFF else null
                // MS-DOS, OS/2 and Win32 hosts store Windows attributes.
                windowsAttributes = if (host == HOST_MSDOS || host == HOST_OS2 || host == HOST_WIN32) attributes else null
            }.withNameBytes(raw).locatedAt(dataOffset)
            val compressed = !isDirectory && method != METHOD_STORE && refusal == null
            // RAR 1.5 is solid by the archive's flag, after the first file; later versions by the file's.
            val solid = if (version < 20) archiveFlags and MAIN_SOLID != 0 && sawFile else flags and SOLID4 != 0
            sawFile = true
            val cipher = if (encrypted && refusal == null) Cipher(false, salt, brokenHash = encryptVersion < 36) else null
            listing.accept(Part(
                entry,
                Item(
                    dataOffset, packed, if (splitAfter) null else crc, refusal,
                    compression = if (compressed) (if (solid) SOLID_FLAG else 0L) else -1,
                    size = unpacked, version = if (compressed) version else 0, cipher = cipher, name = entry.name,
                ),
                raw, splitBefore, splitAfter, if (splitAfter) crc else null,
            ))
            return packed
        }

        /** A name, in its Unicode form when the header has one. */
        private fun name(raw: ByteArray, flags: Int, offset: Long): String {
            if (flags and UNICODE_NAME == 0) return nameDecoder.decodeStoredName(raw, offset)
            val zero = raw.indexOf(0)
            if (zero < 0) return ArchiveNameDecoder.UTF8.decodeStoredName(raw, offset)
            return decodeUnicode(raw, zero) ?: fail("malformed Unicode file name", offset)
        }
    }

    // ---- RAR 5.0 and later ----

    private inner class Rar5(private val listing: Listing) {
        private lateinit var h: ByteArray
        private var p = 0
        /** The cipher of the headers after an archive encryption header, or null. */
        private var headerCipher: Cipher? = null

        private fun vint(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                if (p >= h.size) fail("header field runs past its header")
                val b = h[p++].toInt() and 0xFF
                if (shift > 63) fail("variable-length number is too long")
                value = value or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) {
                    // Every field is a size, count, offset or flag set: one at 2^63 or above, read
                    // as negative, would pass the "x > limit" checks and walk the parser backwards.
                    if (value < 0 || (shift == 63 && b > 1)) fail("variable-length number is 2^63 or more")
                    return value
                }
                shift += 7
            }
        }

        private fun u32(): Long {
            if (p + 4 > h.size) fail("header field runs past its header")
            return readU32Le(h, p).also { p += 4 }
        }

        private fun bytes(count: Int): ByteArray {
            if (p + count > h.size) fail("header field runs past its header")
            return h.copyOfRange(p, p + count).also { p += count }
        }

        /** Read the header at [position]: its bytes into [h], returning the offset just past it on disk. */
        private fun header(position: Long, end: Long): Long {
            val cipher = headerCipher
            if (cipher == null) {
                // CRC-32, then the header size as a variable-length number, then the header.
                val head = source.readFully(position, minOf(end - position, 7L).toInt())
                h = head; p = 4
                if (head.size < 5) fail("block header at $position is truncated", position)
                val headerSize = vint()
                val sizeBytes = p - 4
                if (headerSize < 2 || headerSize > MAX_HEADER || position + 4 + sizeBytes + headerSize > end) {
                    fail("block header at $position has size $headerSize", position)
                }
                h = source.readFully(position, (4 + sizeBytes + headerSize).toInt())
                if (Crc32().apply { update(h, 4, h.size - 4) }.value() != readU32Le(h, 0)) fail("block header CRC mismatch", position)
                p = 4 + sizeBytes
                return position + h.size
            }
            // An IV, then the header encrypted and padded to whole blocks.
            if (position + 32 > end) fail("encrypted block header at $position is truncated", position)
            val key = rar5Key(cipher, null, position)
            val iv = source.readFully(position, 16)
            val first = decryptCbc(crypto, key.key, iv, source.readFully(position + 16, 16))
            h = first; p = 4
            val headerSize = vint()
            val sizeBytes = p - 4
            val total = 4 + sizeBytes + headerSize
            val padded = (total + 15) and 15L.inv()
            if (headerSize < 2 || headerSize > MAX_HEADER || position + 16 + padded > end) {
                fail("block header at $position has size $headerSize", position)
            }
            h = decryptCbc(crypto, key.key, iv, source.readFully(position + 16, padded.toInt())).copyOf(total.toInt())
            if (Crc32().apply { update(h, 4, h.size - 4) }.value() != readU32Le(h, 0)) {
                // A check value caught a wrong password already; without one this is how it shows.
                throw ArchivePasswordException("RAR: wrong password or damaged headers", position)
            }
            p = 4 + sizeBytes
            return position + 16 + padded
        }

        /** List one volume, from [begin] to [end]; returns whether the set continues in a next volume. */
        fun parse(begin: Long, end: Long): Boolean {
            var position = begin + RAR5_SIGNATURE.size
            var volume = false
            while (position < end) {
                val after = header(position, end)
                val type = vint().toInt()
                val flags = vint().toInt()
                val extraSize = if (flags and HAS_EXTRA != 0) vint() else 0
                val dataSize = if (flags and HAS_DATA != 0) vint() else 0
                if (dataSize < 0 || dataSize > end - after) fail("block data at $after runs past the end of its volume", position)
                when (type) {
                    TYPE_MAIN -> volume = vint().toInt() and MAIN5_VOLUME != 0
                    TYPE_FILE -> file(flags, extraSize, after, dataSize)
                    TYPE_ENCRYPTION -> {
                        if (vint() != 0L) throw ArchiveUnsupportedException("RAR: an unknown header encryption version", position)
                        val encryptionFlags = vint().toInt()
                        val count = bytes(1)[0].toInt() and 0xFF
                        val salt = bytes(16)
                        val check = if (encryptionFlags and 1 != 0) bytes(12) else null
                        headerCipher = Cipher(true, salt, count, check = check)
                    }
                    TYPE_END -> return volume && vint().toInt() and END5_NOT_LAST != 0
                }
                position = after + dataSize
            }
            return false
        }

        private fun file(flags: Int, extraSize: Long, dataOffset: Long, dataSize: Long) {
            val headerStart = dataOffset - h.size
            val fileFlags = vint().toInt()
            var unpacked = vint()
            val attributes = vint()
            var modified = if (fileFlags and FILE_HAS_TIME != 0) ArchiveTime(u32()) else null
            var created: ArchiveTime? = null
            var accessed: ArchiveTime? = null
            val crc = if (fileFlags and FILE_HAS_CRC != 0) u32() else null
            val compression = vint()
            val host = vint().toInt()
            val nameLength = vint()
            if (nameLength > h.size - p) fail("file name runs past its header", headerStart)
            val raw = h.copyOfRange(p, p + nameLength.toInt())
            p += nameLength.toInt()
            val name = ArchiveNameDecoder.UTF8.decodeStoredName(raw, headerStart)

            var cipher: Cipher? = null
            var unknownEncryption = false
            var target: ByteArray? = null
            var linkTo: String? = null
            var blake: ByteArray? = null
            if (extraSize > 0) {
                if (extraSize > h.size) fail("extra area is larger than its header", headerStart)
                var at = h.size - extraSize.toInt()
                while (at < h.size) {
                    p = at
                    val recordSize = vint()
                    val recordStart = p
                    if (recordSize > h.size - recordStart) fail("extra record runs past its header", headerStart)
                    val recordEnd = recordStart + recordSize.toInt()
                    when (vint().toInt()) {
                        EXTRA_ENCRYPTION -> {
                            if (vint() != 0L) {
                                unknownEncryption = true
                            } else {
                                val encryptionFlags = vint().toInt()
                                if (recordEnd - p < 33) fail("encryption record runs past its record", headerStart)
                                val count = bytes(1)[0].toInt() and 0xFF
                                val salt = bytes(16)
                                val iv = bytes(16)
                                val check = if (encryptionFlags and 1 != 0 && recordEnd - p >= 12) bytes(12) else null
                                cipher = Cipher(true, salt, count, listOf(iv), check, encryptionFlags and 2 != 0)
                            }
                        }
                        EXTRA_HASH -> {
                            // Type 0, BLAKE2sp, is the only hash RAR5 defines; others go unchecked.
                            if (vint() == 0L && recordEnd - p >= 32) blake = bytes(32)
                        }
                        EXTRA_TIME -> {
                            // Modified, created and accessed, each when flagged, as Unix seconds or FILETIME;
                            // Unix times may be followed by their nanoseconds, in the same order.
                            val timeFlags = vint().toInt()
                            val unixTime = timeFlags and TIME_UNIX != 0
                            val present = listOf(TIME_MODIFIED, TIME_CREATED, TIME_ACCESSED).filter { timeFlags and it != 0 }
                            if (recordEnd - p < present.size * (if (unixTime) 4 else 8)) fail("time record runs past its record", headerStart)
                            val times = present.map { if (unixTime) ArchiveTime(u32()) else ArchiveTime.fromFileTime(u32() or (u32() shl 32)) }.toMutableList()
                            if (unixTime && timeFlags and TIME_UNIX_NANOS != 0 && recordEnd - p >= present.size * 4) {
                                for (i in times.indices) {
                                    val nanos = u32()
                                    if (nanos < 1_000_000_000L) times[i] = ArchiveTime(times[i].epochSeconds, nanos.toInt())
                                }
                            }
                            for ((i, flag) in present.withIndex()) when (flag) {
                                TIME_MODIFIED -> modified = times[i]
                                TIME_CREATED -> created = times[i]
                                else -> accessed = times[i]
                            }
                        }
                        EXTRA_REDIRECTION -> {
                            val kind = vint().toInt()
                            vint() // flags
                            val length = vint()
                            if (length > recordEnd - p) fail("link target runs past its record", headerStart)
                            val bytes = h.copyOfRange(p, p + length.toInt())
                            when (kind) {
                                REDIRECT_UNIX_SYMLINK, REDIRECT_WINDOWS_SYMLINK, REDIRECT_JUNCTION -> target = bytes
                                REDIRECT_HARD_LINK, REDIRECT_FILE_COPY -> linkTo = ArchiveNameDecoder.UTF8.decodeStoredName(bytes, headerStart)
                            }
                        }
                    }
                    at = recordEnd
                }
            }
            val encrypted = cipher != null || unknownEncryption
            val isDirectory = fileFlags and FILE_DIRECTORY != 0
            val method = ((compression ushr 7) and 7).toInt()
            val splitBefore = flags and SPLIT_BEFORE5 != 0
            val splitAfter = flags and SPLIT_AFTER5 != 0
            if (fileFlags and FILE_UNKNOWN_SIZE != 0) unpacked = if (method == 0 && cipher == null) dataSize else 0
            if (target != null) unpacked = target.size.toLong()
            val refusal = when {
                unknownEncryption -> "the member uses an unknown RAR5 encryption version"
                isDirectory || target != null || linkTo != null -> null
                method != 0 && compression and 0x3F != 0L -> "RAR 7 compression (algorithm version ${compression and 0x3F}) is not supported"
                method != 0 -> null
                !splitBefore && !splitAfter && cipher == null && dataSize != unpacked -> "a stored member holds $dataSize bytes for $unpacked"
                !splitBefore && !splitAfter && cipher != null && (dataSize < unpacked || dataSize - unpacked >= 16) ->
                    "an encrypted stored member holds $dataSize bytes for $unpacked"
                else -> null
            }
            val entry = ArchiveEntry(if (isDirectory) "$name/" else name, if (isDirectory) 0 else unpacked, isDirectory) {
                lastModified = modified
                this.created = created
                lastAccessed = accessed
                windowsAttributes = if (host == HOST5_WINDOWS) attributes.toInt() else null
                compressedSize = if (isDirectory) 0 else dataSize
                codec = if (method == 0 || isDirectory) CodecId.STORE else CodecId("rar5")
                isEncrypted = encrypted
                encryption = if (cipher != null) RAR5_AES_256 else if (encrypted) ArchiveEncryption.UNSUPPORTED else null
                unixMode = if (host == HOST5_UNIX) attributes.toInt() and 0xFFFF else null
                isSymbolicLink = target != null
                isHardLink = linkTo != null
                linkTarget = target?.decodeToString() ?: linkTo
            }.withNameBytes(raw).locatedAt(dataOffset)
            val compressed = refusal == null && method != 0 && !isDirectory && target == null && linkTo == null
            listing.accept(Part(
                entry,
                Item(
                    dataOffset, dataSize, if (splitAfter) null else crc, refusal, target, linkTo,
                    if (compressed) compression else -1, unpacked, cipher = if (refusal == null) cipher else null, name = entry.name,
                    // The last part's hash covers the whole member, as its CRC-32 does.
                    blake = if (splitAfter) null else blake,
                ),
                raw, splitBefore, splitAfter,
                // A non-last part's CRC-32 covers its packed data; RAR may tweak it when encrypted.
                if (splitAfter && cipher?.tweakedChecksums != true) crc else null,
            ))
        }
    }

    public companion object {
        /** RAR's descriptor: the `Rar!` signature that RAR4 and RAR5 share. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.RAR, { header, _ ->
            header.hasPrefix(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)
        }) { source, options -> RarReader(source, options) }
        private val RAR4_SIGNATURE = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
        private val RAR5_SIGNATURE = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)

        // RAR4 blocks and flags
        private const val MAIN_HEADER = 0x73
        private const val FILE_HEADER = 0x74
        private const val SERVICE_HEADER = 0x7A
        private const val END_HEADER = 0x7B
        private val CHECKED_BLOCKS = setOf(MAIN_HEADER, FILE_HEADER, SERVICE_HEADER)
        private const val LONG_BLOCK = 0x8000
        private const val MAIN_VOLUME = 0x0001
        private const val MAIN_SOLID = 0x0008
        private const val MAIN_COMMENT = 0x0002
        private const val FILE_COMMENT = 0x0008
        private const val MAIN_ENCRYPTED_HEADERS = 0x0080
        private const val MAIN_ENCRYPT_VERSION = 0x0200
        private const val END_NEXT_VOLUME = 0x0001
        private const val SPLIT_BEFORE = 0x0001
        private const val SPLIT_AFTER = 0x0002
        private const val ENCRYPTED = 0x0004
        private const val DIRECTORY_MASK = 0x00E0
        private const val LARGE = 0x0100
        private const val UNICODE_NAME = 0x0200
        private const val SALT = 0x0400
        private const val EXT_TIME = 0x1000
        private const val METHOD_STORE = 0x30
        private const val SOLID4 = 0x0010
        private const val RAR15_WINDOW = 0x10000L
        private const val RAR20_WINDOW = 0x100000L
        private const val RAR29_WINDOW = 0x400000L
        private val SUPPORTED_VERSIONS = setOf(15, 20, 26, 29, 36)

        /** Keys kept for reuse: one per salt, and RAR uses one salt for a whole archive or volume. */
        private const val MAX_KEYS = 8
        private val RAR4_AES_128 = ArchiveEncryption("rar-aes-128")
        private val RAR5_AES_256 = ArchiveEncryption("rar5-aes-256")

        /** The pieces packed data is read in. */
        private const val PIECE = 1L shl 16
        private val METHOD_NAMES = listOf("store", "fastest", "fast", "normal", "good", "best")
        private const val HOST_MSDOS = 0
        private const val HOST_OS2 = 1
        private const val HOST_WIN32 = 2
        private const val HOST_UNIX = 3
        private const val HOST_BEOS = 5

        // RAR5 blocks and flags
        private const val MAX_HEADER = 2L * 1024 * 1024
        private const val TYPE_MAIN = 1
        private const val TYPE_FILE = 2
        private const val TYPE_ENCRYPTION = 4
        private const val TYPE_END = 5
        private const val MAIN5_VOLUME = 0x0001
        private const val END5_NOT_LAST = 0x0001
        private const val HAS_EXTRA = 0x0001
        private const val HAS_DATA = 0x0002
        private const val SPLIT_BEFORE5 = 0x0008
        private const val SPLIT_AFTER5 = 0x0010
        private const val FILE_DIRECTORY = 0x0001
        private const val FILE_HAS_TIME = 0x0002
        private const val FILE_HAS_CRC = 0x0004
        private const val FILE_UNKNOWN_SIZE = 0x0008
        private const val HOST5_WINDOWS = 0
        private const val HOST5_UNIX = 1
        private const val EXTRA_ENCRYPTION = 1
        private const val EXTRA_HASH = 2
        private const val EXTRA_TIME = 3
        private const val EXTRA_REDIRECTION = 5
        private const val TIME_UNIX = 0x0001
        private const val TIME_MODIFIED = 0x0002
        private const val TIME_CREATED = 0x0004
        private const val TIME_ACCESSED = 0x0008
        private const val TIME_UNIX_NANOS = 0x0010
        private const val REDIRECT_UNIX_SYMLINK = 1
        private const val REDIRECT_WINDOWS_SYMLINK = 2
        private const val REDIRECT_JUNCTION = 3
        private const val REDIRECT_HARD_LINK = 4
        private const val REDIRECT_FILE_COPY = 5
        private const val SOLID_FLAG = 0x40L
        private const val DICTIONARY_UNIT = 128L * 1024
        private const val MAX_WINDOW = 1L shl 30

        /**
         * RAR4's compact Unicode name, after the NUL that ends the 8-bit name: a high byte for
         * the name, then two-bit opcodes that take a low byte, a low byte with that high byte,
         * a whole character, or a run copied from the 8-bit name with an optional correction.
         */
        private fun decodeUnicode(raw: ByteArray, zero: Int): String? {
            val ansi = raw.copyOf(zero)
            var p = zero + 1
            if (p >= raw.size) return null
            fun next(): Int? = if (p < raw.size) raw[p++].toInt() and 0xFF else null
            val high = next() ?: return null
            val out = StringBuilder()
            var flags = 0
            var flagBits = 0
            while (p < raw.size) {
                if (flagBits == 0) {
                    flags = next() ?: break
                    flagBits = 8
                }
                flagBits -= 2
                when ((flags ushr flagBits) and 3) {
                    0 -> out.append((next() ?: return null).toChar())
                    1 -> out.append(((high shl 8) or (next() ?: return null)).toChar())
                    2 -> {
                        val low = next() ?: return null
                        out.append((((next() ?: return null) shl 8) or low).toChar())
                    }
                    else -> {
                        var length = next() ?: return null
                        if (length and 0x80 != 0) {
                            val correction = next() ?: return null
                            length = (length and 0x7F) + 2
                            repeat(length) {
                                val i = out.length
                                if (i >= ansi.size) return null
                                out.append(((high shl 8) or (((ansi[i].toInt() and 0xFF) + correction) and 0xFF)).toChar())
                            }
                        } else {
                            repeat(length + 2) {
                                val i = out.length
                                if (i >= ansi.size) return null
                                out.append((ansi[i].toInt() and 0xFF).toChar())
                            }
                        }
                    }
                }
            }
            return out.toString()
        }
    }
}
