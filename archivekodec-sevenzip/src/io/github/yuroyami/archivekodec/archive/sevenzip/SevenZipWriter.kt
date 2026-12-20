package io.github.yuroyami.archivekodec.archive.sevenzip

import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSink
import io.github.yuroyami.archivekodec.archive.StagedArchiveWrite
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.codec.MethodEncoderSession
import io.github.yuroyami.archivekodec.codec.MethodModules
import io.github.yuroyami.archivekodec.codec.lzma.LzmaMethods
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.describeName
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * 7z writer: the mirror of [SevenZipReader]. Files are compressed in folders by the coders of
 * [SevenZipWriteOptions.methods] (LZMA2 by default; Copy, LZMA, PPMd, bzip2, Deflate, Deflate64,
 * Delta, the branch filters and BCJ2), solid or one folder per file, optionally AES-256
 * encrypted, and the header is LZMA-compressed and optionally encrypted, as `7z a` writes them.
 *
 * [writeEntries] builds the archive in memory; the overload that takes a [RandomAccessSink], and
 * [SevenZipStreamWriter], stream each folder's packed data to the sink as it is encoded and write
 * the header at the end and the start header last, so memory stays near the coders' buffers and
 * the header (a BCJ2 folder is held whole). Output is a function of the entries and options: no
 * clock is read, and only encryption takes random bytes (from the options' crypto provider).
 *
 * What 7z keeps of an [EntrySpec]: the name (UTF-16; a directory's trailing `/` dropped), files,
 * directories and symbolic links (stored as 7-Zip and p7zip store them: the target as the data,
 * Unix mode 0o120777 or the given mode in the attributes' high half), the modification, creation
 * and access times (100 ns precision), the Windows attributes and the Unix mode. It drops the uid
 * and gid, owner and group names, the status-change time, extended attributes and the comment;
 * with [ArchiveWriteOptions.strict] an entry that sets any of those is refused. Hard links,
 * devices, FIFOs and sockets are refused. A sparse file's holes are stored as their zeros.
 * Anti-items are never written. An empty file has no data stream, as 7-Zip writes it.
 *
 * Names are checked, never rewritten: an empty name, a NUL, an unpaired surrogate, a leading `/`
 * or a `..` component is refused with [ArchiveFormatException].
 *
 * Import this writer directly; it is not reachable from the `ArchiveKodec` object.
 */
public object SevenZipWriter {
    /**
     * The coders a 7z writer encodes without being given a registry, beyond Copy, BCJ2 and AES,
     * which it implements itself: LZMA, LZMA2, Delta and the branch filters. To write PPMd,
     * bzip2, Deflate or Deflate64, pass a registry with their modules registered, such as the
     * umbrella's `Codecs.REGISTRY` or `Bzip2Codecs.register(SevenZipWriter.METHODS)`. A writer
     * looks a coder up in its registry first and here second.
     */
    @JvmField
    public val METHODS: CodecRegistry = LzmaMethods.SEVEN_ZIP_BRANCH_ENCODERS.entries.fold(
        CodecRegistry.EMPTY.withMethodEncoder("7z", "030101", LzmaMethods.SEVEN_ZIP_LZMA_ENCODER)
            .withMethodEncoder("7z", "21", LzmaMethods.SEVEN_ZIP_LZMA2_ENCODER)
            .withMethodEncoder("7z", "03", LzmaMethods.SEVEN_ZIP_DELTA_ENCODER),
    ) { registry, (id, encoder) -> registry.withMethodEncoder("7z", id, encoder) }

    /**
     * Write [entries] as a 7z archive in memory, with the strictness and codec registry of
     * [options] and the 7z settings of [sevenZip]. Every entry is checked before anything is
     * encoded. Data given as a source is read once.
     *
     * @throws ArchiveFormatException for a name 7z cannot hold, an entry type it cannot hold, a
     *   time outside the FILETIME range, data shorter or longer than its size, or, when strict,
     *   metadata 7z would drop.
     * @throws ArchiveUnsupportedException if the registry has no encoder for a coder, or 7z has
     *   no coder for an entry's method; the message names the module that has one.
     * @throws IllegalArgumentException if a coder's options do not suit it.
     * @throws ArchiveSizeException if the archive cannot fit in one ByteArray.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        entries: List<EntrySpec>,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
        sevenZip: SevenZipWriteOptions = SevenZipWriteOptions.DEFAULT,
    ): ByteArray {
        val sink = ByteArrayRandomAccessSink()
        writeEntries(entries, sink, options, sevenZip)
        return sink.toByteArray()
    }

    /**
     * Write [entries] as a 7z archive to [sink] from its offset 0 and return the archive's size,
     * as [SevenZipStreamWriter] does; the caller closes the sink. Every entry is checked before
     * anything is written. Throws as the in-memory [writeEntries] does, and whatever the sink throws.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        entries: List<EntrySpec>,
        sink: RandomAccessSink,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
        sevenZip: SevenZipWriteOptions = SevenZipWriteOptions.DEFAULT,
    ): Long {
        val writer = SevenZipStreamWriter(sink, options, sevenZip)
        for (entry in entries) writer.precheck(entry)
        for (entry in entries) writer.put(entry)
        return writer.finish()
    }

    /**
     * [entries] as the in-memory [writeEntries] writes them, as a [StagedArchiveWrite] whose pieces
     * are the folders: each is encoded on its own, then [StagedArchiveWrite.assemble] lays them out
     * and writes the header. The bytes are [writeEntries]'s, whatever order or threads the pieces
     * are encoded on; archivekodec-parallel encodes them at once. Encrypted folders share one key,
     * as [writeEntries] writes them, and each takes its own random IV.
     *
     * Every entry is checked here; its data is read when its folder is encoded. A staged write
     * keeps every encoded folder in memory until [StagedArchiveWrite.assemble].
     *
     * @throws ArchiveFormatException, ArchiveUnsupportedException or IllegalArgumentException as
     *   [writeEntries] throws them.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun staged(
        entries: List<EntrySpec>,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
        sevenZip: SevenZipWriteOptions = SevenZipWriteOptions.DEFAULT,
    ): StagedArchiveWrite = SevenZipStreamWriter.Staged(entries, options, sevenZip)
}

/**
 * A 7z writer that takes entries one by one and streams each folder's packed data to [sink] as
 * it is encoded (see [SevenZipWriter] for what is kept of each entry). [finish] writes the header
 * after the data and then the start header at offset 0, which points to it; nothing is readable
 * before. Fail-stop: after a failed [put] or [finish], only [finish] may be called again, and
 * it throws. Not thread-safe. The caller closes [sink].
 *
 * Threads: not thread-safe, and single use (docs/threads.md).
 */
public class SevenZipStreamWriter @JvmOverloads public constructor(
    private val sink: RandomAccessSink,
    private val options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    private val sevenZip: SevenZipWriteOptions = SevenZipWriteOptions.DEFAULT,
) {
    private val codecs: CodecRegistry = options.codecs ?: SevenZipWriter.METHODS
    private val crypto: CryptoProvider = sevenZip.crypto ?: BuiltInCryptoProvider
    private val password: CharArray? = sevenZip.password
    private var key: ByteArray? = null
    private var salt = ByteArray(0)

    /** Where the next packed byte goes. */
    private var position = SIGNATURE_SIZE
    private val files = ArrayList<FileRecord>()
    private val folders = ArrayList<FolderRecord>()
    private var open: OpenFolder? = null
    private var state = OPEN

    init {
        for (coder in sevenZip.methods) check(coder)
        // The start header is written last; zeros hold its place, so the sink is never shorter than it.
        sink.write(0, ByteArray(SIGNATURE_SIZE.toInt()))
    }

    /** One file as the header lists it. */
    private class FileRecord(
        val name: String, val hasStream: Boolean, val isDirectory: Boolean,
        val modified: Long?, val created: Long?, val accessed: Long?, val attributes: Long?,
    )

    /** One coder of a folder: its id, its input and output counts and its properties. */
    private class CoderRecord(val method: String, val inputs: Int, val outputs: Int, val properties: ByteArray)

    /** A finished folder: coders, bindings, packed streams and sizes, and its files' sizes and CRCs. */
    private class FolderRecord(
        val coders: List<CoderRecord>, val bindPairs: List<IntArray>, val packed: IntArray, val unpackSizes: LongArray,
        val packSizes: LongArray, val crc: Long?,
    ) {
        val fileSizes = ArrayList<Long>()
        val fileCrcs = ArrayList<Long>()
    }

    /** What [prepare] makes of an entry. */
    private class Prepared(
        val record: FileRecord, val chain: List<SevenZipCoder>?, val linkData: ByteArray?,
    )

    /**
     * Write [entry]: a file's data goes into the open folder, or a new one when the solid limits
     * or a different method say so.
     * @throws ArchiveFormatException, ArchiveUnsupportedException or IllegalArgumentException as
     *   [SevenZipWriter.writeEntries] does, or whatever the sink throws.
     * @throws IllegalStateException after [finish] or a failure.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun put(entry: EntrySpec) {
        check(state == OPEN) { if (state == FINISHED) "the 7z writer is finished" else "the 7z writer failed earlier" }
        try {
            val prepared = prepare(entry)
            val chain = prepared.chain
            if (chain != null) {
                val size = if (prepared.linkData != null) prepared.linkData.size.toLong() else entry.size
                var folder = open
                if (folder != null && (!sevenZip.solid || folder.chain != chain || folder.files >= sevenZip.solidBlockFiles ||
                        size > sevenZip.solidBlockSize - folder.size)
                ) {
                    closeFolder()
                    folder = null
                }
                if (folder == null) folder = OpenFolder(chain).also { open = it }
                if (prepared.linkData != null) folder.add(prepared.linkData) else folder.add(entry)
            } else {
                checkNoData(entry)
            }
            files += prepared.record
        } catch (error: Throwable) {
            state = FAILED
            throw error
        }
    }

    /**
     * Close the open folder, write the header and the start header, and return the archive's
     * size in bytes. Later calls return the same size.
     * @throws IllegalStateException after a failure.
     */
    @Throws(ArchiveException::class)
    public fun finish(): Long {
        if (state == FINISHED) return position
        check(state == OPEN) { "the 7z writer failed earlier" }
        try {
            closeFolder()
            val header = header()
            val crc = Crc32.of(header)
            val next: ByteArray
            if (files.isEmpty()) {
                // An empty archive is the start header alone, as 7-Zip writes it.
                next = ByteArray(0)
            } else if (sevenZip.compressHeaders || sevenZip.encryptHeaders) {
                val stream = Stream(if (sevenZip.compressHeaders) listOf(HEADER_CODER) else emptyList(), sevenZip.encryptHeaders)
                stream.top.write(header, 0, header.size)
                val packStart = stream.start
                val folder = stream.finish(crc)
                val out = HeaderBuilder()
                out.byte(ENCODED_HEADER)
                out.streamsInfo(packStart - SIGNATURE_SIZE, listOf(folder), substreams = false)
                next = out.bytes()
            } else {
                next = header
            }
            val nextOffset = position - SIGNATURE_SIZE
            sink.write(position, next)
            position += next.size
            val start = ByteArray(SIGNATURE_SIZE.toInt())
            SIGNATURE.copyInto(start)
            start[6] = 0
            start[7] = 4
            putLong(start, 12, nextOffset)
            putLong(start, 20, next.size.toLong())
            putInt(start, 28, Crc32.of(next))
            putInt(start, 8, Crc32().apply { update(start, 12, 20) }.value())
            sink.write(0, start)
            state = FINISHED
            return position
        } catch (error: Throwable) {
            state = FAILED
            throw error
        } finally {
            key?.fill(0)
            password?.fill('\u0000')
            if (state != FINISHED) open = null
        }
    }

    /** Check [entry] as [put] does, without writing anything. */
    internal fun precheck(entry: EntrySpec) {
        prepare(entry)
    }

    /** Check [entry] and make its header record, without writing anything. */
    private fun prepare(entry: EntrySpec): Prepared {
        val dropped = listOfNotNull(
            "uid".takeIf { entry.uid != null }, "gid".takeIf { entry.gid != null },
            "ownerName".takeIf { entry.ownerName != null }, "groupName".takeIf { entry.groupName != null },
            "statusChanged".takeIf { entry.statusChanged != null }, "xattrs".takeIf { entry.xattrs.isNotEmpty() },
            "comment".takeIf { entry.comment != null },
        )
        if (options.strict && dropped.isNotEmpty()) {
            throw ArchiveFormatException("7z cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
        }
        var name = entry.name
        if (entry.type == EntryType.DIRECTORY) name = name.trimEnd('/')
        checkName(entry.name, name)
        val windows = entry.windowsAttributes?.toLong()?.and(0xFFFFFFFFL)
        val typeBits: Int
        var chain: List<SevenZipCoder>? = null
        var linkData: ByteArray? = null
        val isDirectory: Boolean
        when (entry.type) {
            EntryType.FILE -> {
                typeBits = 0x8000
                isDirectory = false
                if (windows != null && windows and 0x10L != 0L) {
                    throw ArchiveFormatException("7z: a file's Windows attributes mark it a directory", entryName = entry.name)
                }
                val method = entry.method
                val coders = if (method == null) sevenZip.methods else {
                    val coder = SevenZipCoder.of(method, entry.options) ?: if (SevenZipCoder.of(method, null) != null) {
                        throw IllegalArgumentException("7z: ${method.name} takes no options")
                    } else {
                        throw ArchiveUnsupportedException("7z has no coder for ${method.name}", entryName = entry.name)
                    }
                    listOf(coder)
                }
                if (method != null) for (coder in coders) check(coder)
                if (entry.size > 0) chain = coders
            }
            EntryType.DIRECTORY -> {
                typeBits = 0x4000
                isDirectory = true
            }
            EntryType.SYMBOLIC_LINK -> {
                typeBits = 0xA000
                isDirectory = false
                linkData = entry.linkTarget!!.encodeToByteArray()
                chain = sevenZip.methods
            }
            else -> throw ArchiveFormatException("7z cannot hold a ${entry.type}", entryName = entry.name)
        }
        val mode = entry.mode ?: if (entry.type == EntryType.SYMBOLIC_LINK) 0x1FF else null
        val attributes = if (mode != null) {
            if (windows != null && windows and 0xFFFF8000L != 0L) {
                throw ArchiveFormatException("7z: Windows attributes above 0x7FFF cannot go with a Unix mode", entryName = entry.name)
            }
            (windows ?: if (isDirectory) 0x10L else 0L) or (if (isDirectory) 0x10L else 0L) or 0x8000L or ((typeBits or mode).toLong() shl 16)
        } else if (isDirectory) {
            (windows ?: 0L) or 0x10L
        } else windows
        val record = FileRecord(
            name, hasStream = chain != null, isDirectory = isDirectory,
            modified = fileTime(entry.lastModified, entry.name), created = fileTime(entry.created, entry.name),
            accessed = fileTime(entry.lastAccessed, entry.name), attributes = attributes,
        )
        return Prepared(record, chain, linkData)
    }

    private fun checkName(original: String, name: String) {
        fun fail(why: String): Nothing = throw ArchiveFormatException("7z: the name \"${describeName(original)}\" $why", entryName = original)
        if (name.isEmpty()) fail("is empty")
        if (name.startsWith('/')) fail("is absolute")
        var i = 0
        while (i < name.length) {
            val c = name[i]
            if (c == '\u0000') fail("holds a NUL")
            if (c.isHighSurrogate()) {
                if (i + 1 >= name.length || !name[i + 1].isLowSurrogate()) fail("holds an unpaired surrogate")
                i++
            } else if (c.isLowSurrogate()) fail("holds an unpaired surrogate")
            i++
        }
        if (name.split('/').any { it == ".." }) fail("has a '..' component")
    }

    /** The 100 ns ticks since 1601 of [time], or null. */
    private fun fileTime(time: ArchiveTime?, name: String): Long? {
        if (time == null) return null
        val seconds = time.epochSeconds + FILETIME_UNIX_EPOCH_SECONDS
        if (seconds < 0 || seconds > Long.MAX_VALUE / 10_000_000L - 1) {
            throw ArchiveFormatException("7z: time $time is outside the FILETIME range", entryName = name)
        }
        return seconds * 10_000_000L + time.nanoseconds / 100
    }

    /** The encoder of [coder], from the registry or [SevenZipWriter.METHODS]; null for Copy and BCJ2. */
    private fun encoderOf(coder: SevenZipCoder): MethodEncoder? {
        if (coder.kind == SevenZipCoder.Kind.BCJ2 || coder.method == SevenZipCoder.COPY.method) return null
        return codecs.methodEncoder("7z", coder.method) ?: SevenZipWriter.METHODS.methodEncoder("7z", coder.method)
            ?: throw ArchiveUnsupportedException(MethodModules.missingEncoder("7z coder ${coder.method}", coder.codec))
    }

    private fun check(coder: SevenZipCoder) {
        encoderOf(coder)?.check(coder.options)
    }

    private fun closeFolder() {
        val folder = open ?: return
        open = null
        folders += folder.finish()
    }

    /**
     * The staged form of [SevenZipWriter.writeEntries]: every entry checked and its folder chosen
     * by [put]'s rules here, each folder encoded on its own by [encodePiece] (a writer of its own
     * over its own sink, sharing this writer's key and salt), and [assemble] laying the folders
     * out in order and finishing as [finish] does. The bytes are [SevenZipWriter.writeEntries]'s.
     */
    @OptIn(io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi::class)
    internal class Staged(
        private val entries: List<EntrySpec>,
        private val options: ArchiveWriteOptions,
        private val sevenZip: SevenZipWriteOptions,
    ) : io.github.yuroyami.archivekodec.archive.StagedArchiveWrite {
        private val out = ByteArrayRandomAccessSink()
        private val main = SevenZipStreamWriter(out, options, sevenZip)
        private val prepared = entries.map { main.prepare(it) }

        /** Each entry's folder, or -1 for an entry with no stream. */
        private val folderOf = IntArray(entries.size)
        private val members: List<List<Int>>
        private val encoded: Array<Pair<ByteArray, FolderRecord>?>

        init {
            val groups = ArrayList<MutableList<Int>>()
            var chain: List<SevenZipCoder>? = null
            var files = 0
            var size = 0L
            for ((index, entry) in entries.withIndex()) {
                val p = prepared[index]
                val next = p.chain
                if (next == null) {
                    main.checkNoData(entry)
                    folderOf[index] = -1
                    continue
                }
                val length = p.linkData?.size?.toLong() ?: entry.size
                // put's rule for closing the open folder.
                if (chain != null && (!sevenZip.solid || chain != next || files >= sevenZip.solidBlockFiles || length > sevenZip.solidBlockSize - size)) {
                    chain = null
                }
                if (chain == null) {
                    groups += mutableListOf<Int>()
                    chain = next
                    files = 0
                    size = 0
                }
                groups.last() += index
                folderOf[index] = groups.size - 1
                files++
                size += length
            }
            members = groups
            encoded = arrayOfNulls(groups.size)
            // The salt is drawn before any folder's IV, as the one-pass writer draws them.
            if (main.password != null && groups.isNotEmpty()) main.key()
        }

        override val pieceCount: Int get() = members.size

        override fun encodePiece(index: Int) {
            val sink = ByteArrayRandomAccessSink()
            val worker = SevenZipStreamWriter(sink, options, sevenZip)
            worker.key = main.key?.copyOf()
            worker.salt = main.salt
            try {
                for (entry in members[index]) {
                    val p = prepared[entry]
                    val folder = worker.open ?: worker.OpenFolder(p.chain!!).also { worker.open = it }
                    if (p.linkData != null) folder.add(p.linkData) else folder.add(entries[entry])
                }
                worker.closeFolder()
                val bytes = sink.toByteArray().copyOfRange(SIGNATURE_SIZE.toInt(), worker.position.toInt())
                encoded[index] = bytes to worker.folders.single()
            } finally {
                worker.key?.fill(0)
                worker.open = null
            }
        }

        override fun assemble(): ByteArray {
            for (index in encoded.indices) check(encoded[index] != null) { "folder $index of the 7z write was not encoded" }
            try {
                for ((index, p) in prepared.withIndex()) {
                    val folder = folderOf[index]
                    if (folder >= 0 && members[folder].first() == index) {
                        val (bytes, record) = encoded[folder]!!
                        out.write(main.position, bytes)
                        main.position += bytes.size
                        main.folders += record
                    }
                    main.files += p.record
                }
            } catch (error: Throwable) {
                main.state = FAILED
                throw error
            }
            main.finish()
            return out.toByteArray()
        }
    }

    /** The AES key, derived once per writer from the password and a random salt. */
    private fun key(): ByteArray {
        key?.let { return it }
        val secret = password ?: throw IllegalStateException("no password")
        salt = crypto.randomBytes(SALT_SIZE)
        if (salt.size != SALT_SIZE) throw IllegalStateException("crypto provider returned ${salt.size} random bytes for $SALT_SIZE")
        return SevenZipAes.deriveKey(secret, salt, sevenZip.keyDerivationPower).also { key = it }
    }

    /**
     * One packed stream being written at [start]: [coders] (filters and a compression method, in
     * header order) applied to what [top] takes, then AES when [encrypted]. With no coders and no
     * AES the bytes are stored as they come.
     */
    private inner class Stream(private val coders: List<SevenZipCoder>, encrypted: Boolean) {
        val start = position
        private var packed = 0L
        private val counts = LongArray(coders.size + 1)
        private val sessions = arrayOfNulls<MethodEncoderSession>(coders.size)
        private var aes: SevenZipAes.Encrypting? = null
        private var aesProperties = ByteArray(0)
        val top: ByteSink

        init {
            var next: ByteSink = ByteSink { bytes, offset, length ->
                sink.write(start + packed, bytes, offset, length)
                packed += length
            }
            if (encrypted) {
                val k = key()
                val iv = crypto.randomBytes(16)
                if (iv.size != 16) throw IllegalStateException("crypto provider returned ${iv.size} random bytes for 16")
                aesProperties = SevenZipAes.properties(sevenZip.keyDerivationPower, salt, iv)
                val cipher = SevenZipAes.Encrypting(crypto, k.copyOf(), iv, next)
                aes = cipher
                next = counting(coders.size, cipher)
            }
            for (i in coders.indices.reversed()) {
                val coder = coders[i]
                val session = encoderOf(coder)?.encoder(next, coder.options)
                sessions[i] = session
                val target = next
                next = counting(i, if (session == null) target else ByteSink { bytes, offset, length -> session.write(bytes, offset, length) })
            }
            top = next
        }

        private fun counting(index: Int, target: ByteSink) = ByteSink { bytes, offset, length ->
            counts[index] += length
            target.write(bytes, offset, length)
        }

        /**
         * Finish the coders in turn, then AES, and return the folder of this stream alone, with
         * folder CRC [crc] if given. Its coders are listed from the packed side, as 7-Zip lists
         * them (AES, the method, then the filters), each bound to the one before.
         */
        fun finish(crc: Long? = null): FolderRecord {
            for (session in sessions) session?.finish()
            aes?.finish()
            position = start + packed
            val records = records().asReversed()
            val n = records.size
            return FolderRecord(
                records, List(maxOf(0, n - 1)) { intArrayOf(it + 1, it) }, intArrayOf(0),
                unpackSizes().reversedArray(), longArrayOf(packed), crc,
            )
        }

        /** The coder records in encoding order, AES last. */
        fun records(): List<CoderRecord> = coders.indices.map { CoderRecord(coders[it].method, 1, 1, sessions[it]?.properties ?: ByteArray(0)) } +
            (if (aes != null) listOf(CoderRecord(AES, 1, 1, aesProperties)) else emptyList())

        /** The coders' unpacked sizes in encoding order: what each takes in. */
        fun unpackSizes(): LongArray = LongArray(coders.size + (if (aes != null) 1 else 0)) { counts[it] }

        val packedSize: Long get() = packed
    }

    /** The folder files are being added to. */
    /** A file written without a stream has size 0: a streamed source must hold no byte either. */
    internal fun checkNoData(entry: EntrySpec) {
        if (entry.type != EntryType.FILE || !entry.isStreamed) return
        if (entry.openData().read(ByteArray(1), 0, 1) >= 0) {
            throw ArchiveFormatException("7z: the data of ${describeName(entry.name)} is longer than its size ${entry.size}", entryName = entry.name)
        }
    }

    private inner class OpenFolder(val chain: List<SevenZipCoder>) {
        private val encrypted = password != null
        private val bcj2 = chain.first().kind == SevenZipCoder.Kind.BCJ2
        private val stream: Stream? = if (bcj2) null else Stream(chain, encrypted)
        private val held: ByteArrayBuilder? = if (bcj2) ByteArrayBuilder(64 * 1024) else null
        private val sizes = ArrayList<Long>()
        private val crcs = ArrayList<Long>()
        var size = 0L
            private set
        val files: Int get() = sizes.size
        private val buffer = ByteArray(PIECE)

        private fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (held != null) {
                if (held.size.toLong() + length > MAX_HELD) {
                    throw ArchiveSizeException("7z: a BCJ2 folder is held in memory and cannot pass $MAX_HELD bytes; lower solidBlockSize")
                }
                held.append(bytes, offset, length)
            } else stream!!.top.write(bytes, offset, length)
        }

        fun add(data: ByteArray) {
            write(data, 0, data.size)
            sizes += data.size.toLong()
            crcs += Crc32.of(data)
            size += data.size
        }

        fun add(entry: EntrySpec) {
            val source = entry.openData()
            val crc = Crc32()
            var done = 0L
            while (done < entry.size) {
                val want = minOf(buffer.size.toLong(), entry.size - done).toInt()
                var got = 0
                while (got < want) {
                    val n = source.read(buffer, got, want - got)
                    if (n < 0) {
                        throw ArchiveFormatException("7z: the data of ${describeName(entry.name)} ended after ${done + got} of ${entry.size} bytes", entryName = entry.name)
                    }
                    got += n
                }
                crc.update(buffer, 0, want)
                write(buffer, 0, want)
                done += want
            }
            if (source.read(ByteArray(1), 0, 1) >= 0) {
                throw ArchiveFormatException("7z: the data of ${describeName(entry.name)} is longer than its size ${entry.size}", entryName = entry.name)
            }
            sizes += entry.size
            crcs += crc.value()
            size += entry.size
        }

        fun finish(): FolderRecord {
            val record = if (held != null) finishBcj2(held.takeByteArray()) else stream!!.finish()
            record.fileSizes += sizes
            record.fileCrcs += crcs
            return record
        }

        /**
         * BCJ2 over [data], then its main stream through the folder's compression method, its
         * CALL and JUMP streams through LZMA and its range-coder stream stored, each encrypted
         * when the folder is: four packed streams, bound to BCJ2's four inputs. Coders, bindings
         * and packed streams are laid out as `7z a -mf=BCJ2` lays them out (libarchive reads
         * only that form): coders from the packed side, layer by layer in the order JUMP, CALL,
         * range coder, main, BCJ2 last; packed streams in the order main, range coder, CALL, JUMP.
         */
        private fun finishBcj2(data: ByteArray): FolderRecord {
            val parts = Bcj2.encode(data, data.size.toLong())
            val bytes = listOf(parts.main, parts.call, parts.jump, parts.rc)
            val coderLists = listOf(chain.drop(1), listOf(BCJ2_SIDE_CODER), listOf(BCJ2_SIDE_CODER), emptyList())
            val streams = arrayOfNulls<Stream>(4)
            for (k in PACKED_ORDER) {
                val stream = Stream(coderLists[k], encrypted)
                stream.top.write(bytes[k], 0, bytes[k].size)
                stream.finish()
                streams[k] = stream
            }
            // Each stream's coders and sizes from the packed side.
            val records = Array(4) { streams[it]!!.records().asReversed() }
            val sizes = Array(4) { streams[it]!!.unpackSizes().reversedArray() }
            val index = Array(4) { IntArray(records[it].size) }
            val coders = ArrayList<CoderRecord>()
            val unpack = ArrayList<Long>()
            val depth = records.maxOf { it.size }
            for (layer in 0 until depth) for (k in LAYER_ORDER) {
                if (layer < records[k].size) {
                    index[k][layer] = coders.size
                    coders += records[k][layer]
                    unpack += sizes[k][layer]
                }
            }
            // Every coder but BCJ2 has one input and one output, so coder i has input i and output i.
            val last = coders.size
            coders += CoderRecord(SevenZipCoder.BCJ2.method, 4, 1, ByteArray(0))
            unpack += data.size.toLong()
            val consumer = IntArray(last)
            for (k in 0 until 4) for (layer in records[k].indices) {
                consumer[index[k][layer]] = if (layer + 1 < records[k].size) index[k][layer + 1] else last + k
            }
            val bindPairs = List(last) { intArrayOf(consumer[it], it) }
            val packed = IntArray(4) { val k = PACKED_ORDER[it]; if (records[k].isEmpty()) last + k else index[k][0] }
            val packSizes = LongArray(4) { streams[PACKED_ORDER[it]]!!.packedSize }
            return FolderRecord(coders, bindPairs, packed, unpack.toLongArray(), packSizes, null)
        }
    }

    /** The header: streams, then files. */
    private fun header(): ByteArray {
        val out = HeaderBuilder()
        out.byte(HEADER)
        if (folders.isNotEmpty()) {
            out.byte(MAIN_STREAMS)
            out.streamsInfo(0, folders, substreams = true)
        }
        if (files.isNotEmpty()) {
            out.byte(FILES_INFO)
            out.filesInfo(files)
        }
        out.byte(END)
        return out.bytes()
    }

    /** The header's byte layout, with 7z's variable-length numbers. */
    private class HeaderBuilder {
        private val out = ByteArrayBuilder(256)

        fun bytes(): ByteArray = out.toByteArray()

        fun byte(value: Int) = out.append(value.toByte())

        fun number(value: Long) {
            var first = 0
            var mask = 0x80
            var i = 0
            while (i < 8) {
                if (value >= 0 && value < (1L shl (7 * (i + 1)))) {
                    first = first or (value ushr (8 * i)).toInt()
                    break
                }
                first = first or mask
                mask = mask ushr 1
                i++
            }
            byte(first)
            var v = value
            repeat(i) { byte(v.toInt() and 0xFF); v = v ushr 8 }
        }

        fun bits(values: List<Boolean>) {
            var current = 0
            var mask = 0x80
            for (value in values) {
                if (value) current = current or mask
                mask = mask ushr 1
                if (mask == 0) { byte(current); current = 0; mask = 0x80 }
            }
            if (mask != 0x80) byte(current)
        }

        /** A defined-vector: 1 when all are defined, else 0 and the bits. */
        fun defined(values: List<Boolean>) {
            if (values.all { it }) byte(1) else { byte(0); bits(values) }
        }

        fun u32(value: Long) { for (k in 0 until 4) byte((value ushr (8 * k)).toInt() and 0xFF) }

        fun u64(value: Long) { for (k in 0 until 8) byte((value ushr (8 * k)).toInt() and 0xFF) }

        fun streamsInfo(packPosition: Long, folders: List<FolderRecord>, substreams: Boolean) {
            byte(PACK_INFO)
            number(packPosition)
            number(folders.sumOf { it.packSizes.size }.toLong())
            byte(SIZE)
            for (folder in folders) for (size in folder.packSizes) number(size)
            byte(END)
            byte(UNPACK_INFO)
            byte(FOLDER)
            number(folders.size.toLong())
            byte(0)
            for (folder in folders) folder(folder)
            byte(CODERS_UNPACK_SIZE)
            for (folder in folders) for (size in folder.unpackSizes) number(size)
            if (folders.any { it.crc != null }) {
                byte(CRC)
                defined(folders.map { it.crc != null })
                for (folder in folders) folder.crc?.let { u32(it) }
            }
            byte(END)
            if (substreams) {
                byte(SUBSTREAMS_INFO)
                if (folders.any { it.fileSizes.size != 1 }) {
                    byte(NUM_UNPACK_STREAM)
                    for (folder in folders) number(folder.fileSizes.size.toLong())
                }
                if (folders.any { it.fileSizes.size > 1 }) {
                    byte(SIZE)
                    for (folder in folders) for (k in 0 until folder.fileSizes.size - 1) number(folder.fileSizes[k])
                }
                val crcs = folders.flatMap { it.fileCrcs }
                if (crcs.isNotEmpty()) {
                    byte(CRC)
                    byte(1)
                    for (crc in crcs) u32(crc)
                }
                byte(END)
            }
            byte(END)
        }

        private fun folder(folder: FolderRecord) {
            number(folder.coders.size.toLong())
            for (coder in folder.coders) {
                val id = ByteArray(coder.method.length / 2) { coder.method.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
                val simple = coder.inputs == 1 && coder.outputs == 1
                byte(id.size or (if (simple) 0 else 0x10) or (if (coder.properties.isNotEmpty()) 0x20 else 0))
                out.append(id)
                if (!simple) { number(coder.inputs.toLong()); number(coder.outputs.toLong()) }
                if (coder.properties.isNotEmpty()) { number(coder.properties.size.toLong()); out.append(coder.properties) }
            }
            for (pair in folder.bindPairs) { number(pair[0].toLong()); number(pair[1].toLong()) }
            if (folder.packed.size > 1) for (index in folder.packed) number(index.toLong())
        }

        fun filesInfo(files: List<FileRecord>) {
            number(files.size.toLong())
            val emptyStream = files.map { !it.hasStream }
            if (emptyStream.any { it }) {
                property(EMPTY_STREAM) { bits(emptyStream) }
                val empties = files.filter { !it.hasStream }
                if (empties.any { !it.isDirectory }) property(EMPTY_FILE) { bits(empties.map { !it.isDirectory }) }
            }
            property(NAME) {
                byte(0)
                for (file in files) {
                    for (c in file.name) { byte(c.code and 0xFF); byte(c.code ushr 8) }
                    byte(0); byte(0)
                }
            }
            times(CREATED_TIME, files.map { it.created })
            times(ACCESSED_TIME, files.map { it.accessed })
            times(MODIFIED_TIME, files.map { it.modified })
            // Attributes are written for every file once any has them, as 7-Zip writes them:
            // libarchive misreads a partly defined attribute vector. A file without its own gets
            // FILE_ATTRIBUTE_ARCHIVE, as 7-Zip gives files, and a directory FILE_ATTRIBUTE_DIRECTORY.
            if (files.any { it.attributes != null }) {
                property(ATTRIBUTES) {
                    byte(1)
                    byte(0)
                    for (file in files) u32(file.attributes ?: if (file.isDirectory) 0x10L else 0x20L)
                }
            }
            byte(END)
        }

        private fun times(id: Int, values: List<Long?>) {
            if (values.all { it == null }) return
            property(id) {
                defined(values.map { it != null })
                byte(0)
                for (value in values) value?.let { u64(it) }
            }
        }

        /** A file property: its id, its size, then what [body] writes. */
        private fun property(id: Int, body: HeaderBuilder.() -> Unit) {
            val inner = HeaderBuilder().apply(body).bytes()
            byte(id)
            number(inner.size.toLong())
            out.append(inner)
        }
    }

    private companion object {
        const val OPEN = 0
        const val FINISHED = 1
        const val FAILED = 2

        const val SIGNATURE_SIZE = 32L
        val SIGNATURE = byteArrayOf('7'.code.toByte(), 'z'.code.toByte(), 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
        const val PIECE = 1 shl 16
        const val SALT_SIZE = 16
        const val MAX_HELD = Int.MAX_VALUE - 64L
        const val AES = "06f10701"
        const val FILETIME_UNIX_EPOCH_SECONDS = 11_644_473_600L

        /** BCJ2's streams by its input order: main, CALL, JUMP, range coder. Packed in this order: */
        val PACKED_ORDER = intArrayOf(0, 3, 1, 2)

        /** and its coders listed, a layer at a time, in this one. */
        val LAYER_ORDER = intArrayOf(2, 1, 3, 0)

        /** The coder of BCJ2's CALL and JUMP streams: LZMA, as 7-Zip's. */
        val BCJ2_SIDE_CODER: SevenZipCoder = SevenZipCoder.lzma()

        /** The header's coder: LZMA, as 7-Zip compresses headers. */
        val HEADER_CODER: SevenZipCoder = SevenZipCoder.lzma()

        const val END = 0x00
        const val HEADER = 0x01
        const val MAIN_STREAMS = 0x04
        const val FILES_INFO = 0x05
        const val PACK_INFO = 0x06
        const val UNPACK_INFO = 0x07
        const val SUBSTREAMS_INFO = 0x08
        const val SIZE = 0x09
        const val CRC = 0x0A
        const val FOLDER = 0x0B
        const val CODERS_UNPACK_SIZE = 0x0C
        const val NUM_UNPACK_STREAM = 0x0D
        const val EMPTY_STREAM = 0x0E
        const val EMPTY_FILE = 0x0F
        const val NAME = 0x11
        const val CREATED_TIME = 0x12
        const val ACCESSED_TIME = 0x13
        const val MODIFIED_TIME = 0x14
        const val ATTRIBUTES = 0x15
        const val ENCODED_HEADER = 0x17

        fun putInt(bytes: ByteArray, at: Int, value: Long) { for (k in 0 until 4) bytes[at + k] = (value ushr (8 * k)).toByte() }
        fun putLong(bytes: ByteArray, at: Int, value: Long) { for (k in 0 until 8) bytes[at + k] = (value ushr (8 * k)).toByte() }
    }
}
