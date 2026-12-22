package io.github.yuroyami.archivekodec.archive.sevenzip

import io.github.yuroyami.archivekodec.archive.asByteSource
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.archive.FormatSpec
import kotlin.jvm.JvmField
import io.github.yuroyami.archivekodec.archive.hasPrefix
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipAes
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.crypto.ArchiveEncryption
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.ReaderSource
import io.github.yuroyami.archivekodec.archive.ConcatenatedSource
import io.github.yuroyami.archivekodec.archive.VolumeResolver
import io.github.yuroyami.archivekodec.archive.issuedBy
import io.github.yuroyami.archivekodec.archive.readFully
import io.github.yuroyami.archivekodec.archive.readFullyChecked
import io.github.yuroyami.archivekodec.archive.resolveIssued
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.MethodModules
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.lzma.FilterSink
import io.github.yuroyami.archivekodec.archive.EntrySinks
import io.github.yuroyami.archivekodec.archive.RangeSplitter
import io.github.yuroyami.archivekodec.archive.inArchiveOrder
import io.github.yuroyami.archivekodec.archive.requireRange
import io.github.yuroyami.archivekodec.archive.requireByteArraySize
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.codec.lzma.LzmaMethods
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.readI64Le
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.jvm.JvmSynthetic
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider

/**
 * 7z reader. Lists files from the header, decoding an LZMA-compressed header first, and
 * reads each file from its folder. A folder is one compressed stream holding several files
 * (a solid block): reading a file decodes its whole folder, and the most recently decoded
 * folder is cached, so reading the files of one folder in turn decodes it once. The read
 * limits apply to the folder's decoded size, since a file cannot be reached without it.
 *
 * Supported coders: copy, LZMA, LZMA2, PPMd, Deflate, Deflate64, bzip2, delta, the x86,
 * PowerPC, IA-64, ARM, ARM-Thumb, SPARC, ARM64 and RISC-V branch filters, BCJ2 with its four
 * inputs, and AES-256, chained through bind pairs. Other coders are refused
 * with [ArchiveUnsupportedException] naming the method. AES needs a password from
 * [ArchiveOpenOptions.password] (asked with a null name for encrypted headers) and uses
 * [ArchiveOpenOptions.crypto]. The reader derives the key once for each password and salt.
 * 7z AES has no authentication, so a wrong password surfaces as
 * [io.github.yuroyami.archivekodec.base.ArchivePasswordException] when the decrypted data fails
 * to decode or to match its CRC. Folder and file CRC-32s are verified.
 * Entries report UTC modification times, Unix modes from p7zip's attribute extension, and
 * for solid folders a share of the packed size proportional to each file's size.
 *
 * A multi-volume archive (`7z a -v`: `name.7z.001`, `name.7z.002`, ...) is one archive cut into
 * byte pieces. Open the reader on the first piece with [ArchiveOpenOptions.volumes]: when the
 * header lies past the first piece's end, the reader joins the others in a [ConcatenatedSource]
 * and reads them as one. Without a resolver such an archive fails with a message saying so.
 *
 * Owns the supplied source; close this reader to release it, including after a failed
 * operation. This reader is not thread-safe.
 */
public class SevenZipReader public constructor(
    source: RandomAccessSource,
    private val options: ArchiveOpenOptions,
) : ArchiveReader, DecodeGroups {
    /** Read [source] with [ArchiveOpenOptions.DEFAULT]. */
    public constructor(source: RandomAccessSource) : this(source, ArchiveOpenOptions.DEFAULT)

    override val limits: ArchiveLimits = options.limits
    private val passwords: ArchivePasswordProvider? = options.password
    private val crypto: CryptoProvider = options.crypto ?: BuiltInCryptoProvider

    /** The coders this reader decodes: [METHODS] unless the options give a registry. */
    private val codecs: CodecRegistry = options.codecs ?: METHODS

    /** The other volumes of a `.7z.001` set. */
    private val volumes: VolumeResolver? = options.volumes

    private val keys = SevenZipAes.KeyCache()

    private class Coder(val method: String, val inputs: Int, val outputs: Int, val properties: ByteArray)

    private class Folder(
        val coders: List<Coder>,
        val bindPairs: List<IntArray>,
        val packedStreams: IntArray,
        val unpackSizes: LongArray,
        var crc: Long? = null,
    ) {
        var firstPackStream = 0
        val mainOutput: Int = BooleanArray(unpackSizes.size).also { bound -> for (pair in bindPairs) bound[pair[1]] = true }.indexOf(false)
        val size: Long get() = unpackSizes[mainOutput]
    }

    private class Streams(
        val packPosition: Long,
        val packSizes: LongArray,
        val folders: List<Folder>,
        val unpackStreams: IntArray,
        val substreamSizes: LongArray,
        val substreamCrcs: Array<Long?>,
    ) {
        private val packStarts = LongArray(packSizes.size + 1).also { starts ->
            for (i in packSizes.indices) starts[i + 1] = starts[i] + packSizes[i]
        }

        fun packOffset(stream: Int): Long = SIGNATURE_SIZE + packPosition + packStarts[stream]
    }

    /** Where a listed file's bytes are: a folder, an offset in it, and a CRC. */
    private class Location(val folder: Int, val offset: Long, val crc: Long?)

    private class Directory(val entries: List<ArchiveEntry>, val locations: List<Location?>, val streams: Streams?) {
        /** How many listed files each folder holds, counted once. */
        val filesInFolder: IntArray by lazy {
            IntArray(streams?.folders?.size ?: 0).also { counts -> for (l in locations) if (l != null) counts[l.folder]++ }
        }
    }

    private val ownedSource = ReaderSource<Directory>(source)
    private val source: RandomAccessSource get() = ownedSource.source
    private var cachedFolder = -1
    private var cachedBytes: ByteArray? = null

    /** File-data folder decodes so far; tests use it to show that a solid folder is decoded once. */
    @get:JvmSynthetic
    @io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
    public var folderDecodes: Int = 0
        private set

    override val format: ArchiveFormat = ArchiveFormat.SEVEN_ZIP

    /** Describe the owned source without listing or extracting members. */
    override fun toString(): String = "SevenZipReader(source=$ownedSource)"

    @Throws(ArchiveException::class)
    override fun entries(): List<ArchiveEntry> = directory().entries

    /** The folder holding [entry]'s data, or -1 for an entry with none. */
    @io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
    @Throws(ArchiveException::class)
    override fun decodeGroup(entry: ArchiveEntry): Int {
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "7z")
        return directory.locations[listed.slotIn(this)]?.folder ?: -1
    }

    private fun directory(): Directory = ownedSource.metadata { parse() }

    @Throws(ArchiveException::class)
    override fun close() {
        cachedBytes = null
        cachedFolder = -1
        keys.clear()
        ownedSource.close()
    }

    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, limits: ArchiveLimits): ByteArray {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "7z")
        val location = directory.locations[listed.slotIn(this)]
        val contextOffset = location?.let { directory.streams?.run { packOffset(folders[it.folder].firstPackStream) } } ?: -1L
        return withEntryContext(listed.name, contextOffset) {
            limits.checkOutputSize(listed.size)
            if (location == null || listed.size == 0L) return@withEntryContext ByteArray(0)
            val streams = directory.streams!!
            val folder = streams.folders[location.folder]
            // A cached folder skips its decode, not this call's ratio limit.
            limits.checkRatio(folder.packedStreams.indices.sumOf { streams.packSizes[folder.firstPackStream + it] }, folder.size)
            // A folder that is too large to keep is decoded up to this file, and only the file is held.
            if (cachedFolder != location.folder && folder.size > minOf(KEEP_FOLDER, limits.maxUncompressedBytes) && chain(folder) != null) {
                // The declared size is not trusted with memory before the data backs it.
                val out = ByteArrayBuilder(minOf(listed.size, 1L shl 20).toInt())
                requireByteArraySize(listed.size, contextOffset)
                streamFolder(streams, location.folder, listOf(listed to location), limits, { ByteSink { b, o, n -> out.append(b, o, n) } }) { _, _ -> }
                return@withEntryContext out.takeByteArray()
            }
            val bytes = if (cachedFolder == location.folder) cachedBytes!! else {
                folderDecodes++
                cachedFolder = -1
                cachedBytes = null // the old folder goes before the new one is made
                decodeFolder(streams, location.folder, limits, listed.name).also { cachedFolder = location.folder; cachedBytes = it }
            }
            val out = bytes.copyOfRange(location.offset.toInt(), (location.offset + listed.size).toInt())
            if (location.crc != null && Crc32.of(out) != location.crc) {
                // 7z AES has no authentication: in an encrypted folder a wrong password shows up here.
                if (folder.coders.any { it.method == AES }) {
                    throw ArchivePasswordException("7z: wrong password or corrupt data", entryName = listed.name)
                }
                throw ArchiveFormatException("7z: file CRC-32 mismatch", entryName = listed.name)
            }
            out
        }
    }

    /**
     * Stream a file to [sink] when its folder streams (see [chain]): the packed data is read and
     * decrypted as the decoder needs it, filters run over the decoder's output as it comes, and
     * only the file's range is written, its CRC-32 checked at the end. A folder streams for a
     * read of one file when it holds only that file or is larger than 8 MiB and not cached;
     * below that, decoding the folder whole and keeping it serves the files after it.
     */
    @Throws(ArchiveException::class)
    override fun read(entry: ArchiveEntry, sink: ByteSink, limits: ArchiveLimits): Long {
        withEntryContext(entry.name, entry.dataOffset) { ownedSource.source }
        val directory = directory()
        val listed = directory.entries.resolveIssued(this, entry, "7z")
        val location = directory.locations[listed.slotIn(this)]
        val streams = directory.streams
        if (location == null || listed.size == 0L || streams == null || cachedFolder == location.folder) return super.read(listed, sink, limits)
        val folder = streams.folders[location.folder]
        val alone = directory.filesInFolder[location.folder] == 1
        if ((!alone && folder.size <= STREAM_FOLDER) || chain(folder) == null) return super.read(listed, sink, limits)
        var written = 0L
        streamFolder(streams, location.folder, listOf(listed to location), limits, { _ -> sink }) { _, count -> written = count }
        return written
    }

    /**
     * Read [entries] in archive order, decoding each folder that streams once for all of its
     * selected files; files of other folders are read one by one, through the folder cache.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun readEach(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, sinks: EntrySinks) {
        val directory = directory()
        val ordered = directory.entries.inArchiveOrder(entries.map { directory.entries.resolveIssued(this, it, "7z") })
        val streams = directory.streams
        var i = 0
        while (i < ordered.size) {
            val entry = ordered[i]
            val location = directory.locations[entry.slotIn(this)]
            if (location == null || entry.size == 0L || streams == null || cachedFolder == location.folder ||
                chain(streams.folders[location.folder]) == null
            ) {
                sinks.open(entry)?.let { sinks.done(entry, read(entry, it, limits)) }
                i++
                continue
            }
            // The selected files of this folder, which follow each other in archive order.
            val group = ArrayList<Pair<ArchiveEntry, Location>>()
            while (i < ordered.size) {
                val next = ordered[i]
                val at = directory.locations[next.slotIn(this)]
                if (at == null || at.folder != location.folder) break
                if (next.size > 0) group += next to at else sinks.open(next)?.let { sinks.done(next, read(next, it, limits)) }
                i++
            }
            group.sortBy { it.second.offset }
            streamFolder(streams, location.folder, group, limits, { e -> sinks.open(e) }) { e, count -> sinks.done(e, count) }
        }
    }

    /**
     * The coders of [folder] from its output back to its packed stream, when they form a chain
     * that streams: filters (delta and the branch filters), one decoder or Copy, and AES first
     * or not. Null when the folder takes the whole route.
     */
    private fun chain(folder: Folder): IntArray? {
        val coders = folder.coders
        if (coders.any { it.inputs != 1 || it.outputs != 1 } || folder.packedStreams.size != 1) return null
        val order = ArrayList<Int>()
        var at = folder.mainOutput
        while (true) {
            if (at in order) return null
            order += at
            at = folder.bindPairs.firstOrNull { it[0] == at }?.get(1) ?: break
        }
        if (order.size != coders.size || folder.packedStreams[0] != order.last()) return null
        var decoder = order.size - 1
        if (coders[order[decoder]].method == AES) decoder--
        if (decoder < 0) return null
        val method = coders[order[decoder]].method
        if (method == AES || FilterSink.streams(method)) return null
        if (method != COPY && codecs.method("7z", method) == null) return null
        for (k in 0 until decoder) {
            val coder = coders[order[k]]
            if (codecs.method("7z", coder.method) == null || !FilterSink.streams(coder.method)) return null
        }
        return order.toIntArray()
    }

    /**
     * Decode folder [index] once, writing each of [files] (by folder offset) to the sink [open]
     * gives and telling [done] its byte count once its CRC-32 checked out.
     */
    private fun streamFolder(
        streams: Streams, index: Int, files: List<Pair<ArchiveEntry, Location>>, limits: ArchiveLimits,
        open: (ArchiveEntry) -> ByteSink?, done: (ArchiveEntry, Long) -> Unit,
    ) {
        val folder = streams.folders[index]
        val order = chain(folder)!!
        val packed = folder.firstPackStream
        val packedSize = streams.packSizes[packed]
        val packStart = streams.packOffset(packed)
        val name = files.first().first.name
        withEntryContext(name, packStart) {
            for ((entry, location) in files) {
                limits.checkOutputSize(entry.size)
                if (location.offset + entry.size > folder.size) throw ArchiveFormatException("7z: file extends past its folder")
            }
            // The output limit covers the files asked for. The rest is decoded only to reach them.
            val last = files.last().let { (entry, location) -> location.offset + entry.size }
            limits.checkRatio(packedSize, folder.size)
            limits.checkSkipped(packedSize, last - files.sumOf { it.first.size })
            source.requireRange(packStart, packedSize)
            val coders = folder.coders
            val encrypted = coders[order.last()].method == AES
            val decoder = if (encrypted) order.size - 2 else order.size - 1
            val password = if (encrypted) {
                val password = passwords?.password(name)?.copyOf() ?: throw ArchivePasswordException("7z: entry is encrypted and no password was supplied", entryName = name)
                if (password.isEmpty()) throw ArchivePasswordException("7z: entry is encrypted and the password is empty", entryName = name)
                password
            } else null
            var decrypting: SevenZipAes.Decrypting? = null
            val stop = StopFolder()
            try {
                var input: ByteSource = source.asByteSource(packStart, packedSize)
                if (password != null) {
                    val aes = order.last()
                    val (key, iv) = SevenZipAes.keyAndIv(crypto, password, coders[aes].properties, keys)
                    val cipher = SevenZipAes.Decrypting(key, iv, input, packedSize).also { decrypting = it }
                    // The cipher works in 16-byte blocks; the coder's size drops the padding.
                    input = limited(cipher, folder.unpackSizes[aes])
                }
                val size = folder.size
                val folderCrc = Crc32()
                val splitter = RangeSplitter(
                    LongArray(files.size) { files[it].second.offset }, LongArray(files.size) { files[it].first.size },
                    { i -> open(files[i].first) },
                ) { i, crc ->
                    val (entry, location) = files[i]
                    if (location.crc != null && crc != location.crc) {
                        // 7z AES has no authentication: in an encrypted folder a wrong password shows up here.
                        throw if (encrypted) ArchivePasswordException("7z: wrong password or corrupt data", entryName = entry.name)
                        else ArchiveFormatException("7z: file CRC-32 mismatch", entryName = entry.name)
                    }
                    done(entry, entry.size)
                }
                var count = 0L
                val counted = ByteSink { bytes, offset, length ->
                    if (count + length > size) throw DecompressionBombException("7z: coder output passes its declared size $size")
                    folderCrc.update(bytes, offset, length)
                    count += length
                    splitter.write(bytes, offset, length)
                    // What follows the last file asked for is not decoded.
                    if (count < size && splitter.complete) throw stop
                }
                // Filters wrap the output from the outside in, so the decoder writes to the innermost.
                val filters = ArrayList<FilterSink>()
                var target: ByteSink = counted
                for (k in 0 until decoder) {
                    val coder = coders[order[k]]
                    target = FilterSink.of(coder.method, coder.properties, target)!!.also { filters += it }
                }
                val coder = coders[order[decoder]]
                val decoded = folder.unpackSizes[order[decoder]]
                var produced = 0L
                val capped = ByteSink { bytes, offset, length ->
                    if (produced + length > decoded) throw DecompressionBombException("7z: coder output passes its declared size $decoded")
                    produced += length
                    target.write(bytes, offset, length)
                }
                if (coder.method == COPY) {
                    val chunk = ByteArray(minOf(decoded, 1L shl 20).toInt().coerceAtLeast(1))
                    while (true) {
                        val n = input.read(chunk, 0, chunk.size)
                        if (n < 0) break
                        capped.write(chunk, 0, n)
                    }
                } else {
                    codecs.method("7z", coder.method)!!.decode(
                        MethodInput("7z", coder.method, coder.properties, decoded, limits.forCoder(decoded), input), capped,
                    )
                }
                if (produced != decoded) throw ArchiveFormatException("7z: coder produced $produced bytes, expected $decoded")
                for (filter in filters.asReversed()) filter.finish()
                if (count != size) throw ArchiveFormatException("7z: coder produced $count bytes, expected $size")
                folder.crc?.let { if (folderCrc.value() != it) throw ArchiveFormatException("7z: folder CRC-32 mismatch") }
                if (!splitter.complete) throw ArchiveFormatException("7z: folder data ends before its files do")
                folderDecodes++
            } catch (error: ArchiveException) {
                if (stop.ended(error)) {
                    folderDecodes++
                    return@withEntryContext
                }
                // 7z AES has no authentication code: a wrong password yields data that fails to decode.
                if (password == null || error is DecompressionBombException || error is ArchiveUnsupportedException || error is ArchivePasswordException) throw error
                throw ArchivePasswordException("7z: wrong password or corrupt data", entryName = name, cause = error)
            } finally {
                password?.fill('\u0000')
                decrypting?.close()
            }
        }
    }

    /** These limits for a coder that gives [size] bytes, which [streamFolder] has checked already. */
    private fun ArchiveLimits.forCoder(size: Long): ArchiveLimits =
        if (size <= maxUncompressedBytes) this else copy { maxUncompressedBytes = size }

    /** Ends a folder's decode after the last file asked for. */
    private class StopFolder : ArchiveException("7z folder pass stopped") {
        /** Whether [error] is this, or a decoder's wrapper around it. */
        fun ended(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(16).any { it === this }
    }

    /** The first [limit] bytes of [input]. */
    private fun limited(input: ByteSource, limit: Long): ByteSource {
        var position = 0L
        return ByteSource { into, offset, count ->
            if (position >= limit) -1 else {
                val n = input.read(into, offset, minOf(count.toLong(), limit - position).toInt())
                if (n > 0) position += n
                n
            }
        }
    }

    private fun parse(): Directory {
        val total = source.size
        if (total < SIGNATURE_SIZE) throw ArchiveFormatException("7z: file is too small", 0)
        val start = source.readFully(0, SIGNATURE_SIZE.toInt())
        for (i in SIGNATURE.indices) if (start[i] != SIGNATURE[i]) throw ArchiveFormatException("7z: missing signature", 0)
        if (start[6].toInt() != 0) throw ArchiveUnsupportedException("7z: format version ${start[6]}.${start[7]} is not supported", 6)
        if (Crc32().apply { update(start, 12, 20) }.value() != readU32Le(start, 8)) {
            throw ArchiveFormatException("7z: start header CRC mismatch", 8)
        }
        val nextOffset = readI64Le(start, 12)
        val nextSize = readI64Le(start, 20)
        val nextCrc = readU32Le(start, 28)
        if (nextSize == 0L) return Directory(emptyList<ArchiveEntry>().issuedBy(this, options), emptyList(), null)
        if (nextOffset < 0 || nextSize < 0 || nextOffset > Long.MAX_VALUE - SIGNATURE_SIZE - nextSize) {
            throw ArchiveFormatException("7z: next header lies outside the file", 12)
        }
        val end = SIGNATURE_SIZE + nextOffset + nextSize
        if (end > total) {
            // A `.7z.001` set is one archive cut into byte pieces: its header is in the last one.
            val resolver = volumes
                ?: throw ArchiveFormatException(
                    "7z: next header lies outside the file, ${end - total} bytes past its end: if this is the first " +
                        "volume of a multi-volume archive (.7z.001), give a VolumeResolver (ArchiveOpenOptions.volumes) to read it", 12,
                )
            if (source !is ConcatenatedSource) ownedSource.replace { ConcatenatedSource(it, resolver, limits.maxSegments) }
            val joined = source as ConcatenatedSource
            if (end > joined.size) {
                val missing = joined.volumeCount
                throw ArchiveFormatException(
                    "7z: next header lies ${end - joined.size} bytes past the end of ${joined.volumeCount} volumes: " +
                        "${resolver.name(missing)} is missing (volume $missing)", 12,
                )
            }
        }
        var header = source.readFullyChecked(SIGNATURE_SIZE + nextOffset, nextSize)
        if (Crc32.of(header) != nextCrc) throw ArchiveFormatException("7z: header CRC mismatch", SIGNATURE_SIZE + nextOffset)
        // An encoded header is a streams description whose single folder decodes to the real header.
        var depth = 0
        while (header.isNotEmpty() && header[0].toInt() == ENCODED_HEADER) {
            if (++depth > 4) throw ArchiveFormatException("7z: header encoded too many times", SIGNATURE_SIZE + nextOffset)
            val reader = HeaderReader(header, 1)
            val streams = reader.streamsInfo()
            if (streams.folders.isEmpty()) throw ArchiveFormatException("7z: encoded header has no folder", SIGNATURE_SIZE + nextOffset)
            header = decodeFolder(streams, 0, limits, null)
        }
        val reader = HeaderReader(header, 0)
        if (reader.byte() != HEADER) throw ArchiveFormatException("7z: header does not start with a header record", SIGNATURE_SIZE + nextOffset)
        var id = reader.byte()
        if (id == ARCHIVE_PROPERTIES) { reader.skipArchiveProperties(); id = reader.byte() }
        if (id == ADDITIONAL_STREAMS) { reader.streamsInfo(); id = reader.byte() }
        var streams: Streams? = null
        if (id == MAIN_STREAMS) { streams = reader.streamsInfo(); id = reader.byte() }
        val (entries, locations) = if (id == FILES_INFO) {
            reader.filesInfo(streams).also { reader.expect(END) }
        } else {
            if (id != END) throw ArchiveFormatException("7z: unexpected header property $id")
            Pair(emptyList(), emptyList())
        }
        return Directory(entries.issuedBy(this, options), locations, streams)
    }

    /**
     * Decode a folder's main output, checking its CRC. [name] is the file being read, or
     * null for a header; an encrypted folder asks the password provider for it.
     */
    private fun decodeFolder(streams: Streams, index: Int, limits: ArchiveLimits, name: String?): ByteArray {
        val folder = streams.folders[index]
        val packedTotal = folder.packedStreams.indices.sumOf { streams.packSizes[folder.firstPackStream + it] }
        limits.checkOutputSize(folder.size)
        limits.checkRatio(packedTotal, folder.size)
        // Decoded whole, a folder holds every coder's output until the last coder runs. Each is
        // checked against the limits as it runs; together they may hold no more than one output
        // may, so a folder of many coders cannot multiply what the limits allow.
        var held = 0L
        for (i in folder.unpackSizes.indices) if (i != folder.mainOutput) held = saturatingAdd(held, folder.unpackSizes[i])
        limits.checkOutputSize(held)
        if (folder.size > Int.MAX_VALUE - 8) {
            // A folder that streams never comes here; one that does not (BCJ2, several packed
            // streams) is decoded whole, which an array cannot hold above 2 GiB.
            throw ArchiveUnsupportedException("7z: a folder of ${folder.size} bytes with this coder chain is decoded whole and exceeds an array", entryName = name)
        }
        val encrypted = folder.coders.any { it.method == AES }
        val password = if (encrypted) {
            val subject = if (name == null) "7z: the header is encrypted" else "7z: entry is encrypted"
            val password = passwords?.password(name)?.copyOf() ?: throw ArchivePasswordException("$subject and no password was supplied", entryName = name)
            if (password.isEmpty()) throw ArchivePasswordException("$subject and the password is empty", entryName = name)
            password
        } else null
        try {
            val out = decodeOutput(streams, folder, folder.mainOutput, limits, 0, password, packedTotal)
            folder.crc?.let { if (Crc32.of(out) != it) throw ArchiveFormatException("7z: folder CRC-32 mismatch") }
            return out
        } catch (error: ArchiveException) {
            // 7z AES has no authentication code: a wrong password yields data that fails to decode.
            if (password == null || error is DecompressionBombException || error is ArchiveUnsupportedException || error is ArchivePasswordException) throw error
            throw ArchivePasswordException("7z: wrong password or corrupt data", entryName = name, cause = error)
        } finally {
            password?.fill('\u0000')
        }
    }

    private fun decodeOutput(
        streams: Streams, folder: Folder, output: Int, limits: ArchiveLimits, depth: Int, password: CharArray?, packedTotal: Long,
    ): ByteArray {
        if (depth > folder.coders.size) throw ArchiveFormatException("7z: coder bindings form a cycle")
        var outputBase = 0
        var inputBase = 0
        var coderIndex = 0
        while (output >= outputBase + folder.coders[coderIndex].outputs) {
            outputBase += folder.coders[coderIndex].outputs
            inputBase += folder.coders[coderIndex].inputs
            coderIndex++
        }
        val coder = folder.coders[coderIndex]
        if (coder.method == BCJ2 && coder.inputs == 4 && coder.outputs == 1) {
            val size = folder.unpackSizes[output]
            if (size < 0 || size > Int.MAX_VALUE - 8) throw ArchiveUnsupportedException("7z: a $size B BCJ2 output is larger than an array can hold")
            limits.checkOutputSize(size)
            limits.checkRatio(maxOf(packedTotal, 1L), size)
            val parts = Array(4) { inputData(streams, folder, inputBase + it, limits, depth, password, packedTotal) }
            // BCJ2 writes each byte of the main stream once and four for each call or jump.
            if (size > parts[0].size.toLong() + parts[1].size + parts[2].size) {
                throw ArchiveFormatException("7z: BCJ2 output of $size B is larger than its input streams can give")
            }
            return Bcj2.decode(parts[0], parts[1], parts[2], parts[3], size.toInt())
        }
        if (coder.inputs != 1 || coder.outputs != 1) throw unsupported(coder.method)
        val data = inputData(streams, folder, inputBase, limits, depth, password, packedTotal)
        return runCoder(coder, data, folder.unpackSizes[output], limits, password, packedTotal)
    }

    /** The bytes on coder input [input] of [folder]: another coder's output, or a packed stream. */
    private fun inputData(
        streams: Streams, folder: Folder, input: Int, limits: ArchiveLimits, depth: Int, password: CharArray?, packedTotal: Long,
    ): ByteArray {
        val bound = folder.bindPairs.firstOrNull { it[0] == input }
        if (bound != null) return decodeOutput(streams, folder, bound[1], limits, depth + 1, password, packedTotal)
        val packed = folder.packedStreams.indexOf(input)
        if (packed < 0) throw ArchiveFormatException("7z: coder input is neither bound nor packed")
        val stream = folder.firstPackStream + packed
        return source.readFullyChecked(streams.packOffset(stream), streams.packSizes[stream])
    }

    /**
     * Run one coder of a folder. Every coder's declared [size] is measured against the
     * folder's [packedTotal], not against its own input, which may be another coder's large
     * output; and a decoder that does not stop at [size] by itself is capped there, so a chain
     * of coders cannot expand past the limits before the size check at the end.
     */
    private fun runCoder(coder: Coder, input: ByteArray, size: Long, limits: ArchiveLimits, password: CharArray?, packedTotal: Long): ByteArray {
        limits.checkOutputSize(size)
        limits.checkRatio(packedTotal, size)
        // A coder that runs past its declared size fails with a DecompressionBombException naming that size.
        val out = decodeCoder(coder, input, size, limits, password)
        if (out.size.toLong() != size) throw ArchiveFormatException("7z: coder produced ${out.size} bytes, expected $size")
        return out
    }

    private fun decodeCoder(coder: Coder, input: ByteArray, size: Long, limits: ArchiveLimits, password: CharArray?): ByteArray =
        when (coder.method) {
            COPY -> input
            AES -> {
                val plain = SevenZipAes.decrypt(crypto, password!!, coder.properties, input, keys)
                // The cipher works in 16-byte blocks; the coder's size drops the padding.
                if (plain.size < size) throw ArchiveFormatException("7z: AES output is shorter than its declared size")
                plain.copyOf(size.toInt())
            }
            else -> {
                val method = codecs.method("7z", coder.method) ?: throw unsupported(coder.method)
                method.decodeToArray(MethodInput("7z", coder.method, coder.properties, size, limits, ByteSource.of(input)))
            }
        }

    private fun unsupported(method: String): ArchiveUnsupportedException {
        val name = when (method) {
            "0303011b" -> "BCJ2 filter with other than four inputs"
            else -> "method $method"
        }
        BOUND_ELSEWHERE[method]?.let { return ArchiveUnsupportedException("7z: " + MethodModules.missing(name, it)) }
        return ArchiveUnsupportedException("7z: $name is not supported")
    }

    /** Cursor over a decoded header, with 7z's variable-length numbers. */
    private inner class HeaderReader(private val bytes: ByteArray, private var pos: Int) {
        fun fail(message: String): Nothing = throw ArchiveFormatException("7z: $message (header byte $pos)")

        fun byte(): Int {
            if (pos >= bytes.size) fail("truncated header")
            return bytes[pos++].toInt() and 0xFF
        }

        fun expect(id: Int) { if (byte() != id) fail("expected property $id") }

        fun number(): Long {
            val first = byte()
            var mask = 0x80
            var value = 0L
            for (i in 0 until 8) {
                if (first and mask == 0) return value or ((first and (mask - 1)).toLong() shl (8 * i))
                value = value or (byte().toLong() shl (8 * i))
                mask = mask ushr 1
            }
            return value
        }

        /** A count bounded by the header size, since each item needs at least one byte. */
        fun count(): Int {
            val n = number()
            if (n < 0 || n > bytes.size) fail("count $n exceeds the header")
            return n.toInt()
        }

        fun size(): Long = number().also { if (it < 0) fail("size exceeds Long") }

        fun skip(n: Long) {
            if (n < 0 || n > bytes.size - pos) fail("property runs past the header")
            pos += n.toInt()
        }

        fun bits(n: Int): BooleanArray {
            val out = BooleanArray(n)
            var mask = 0
            var current = 0
            for (i in 0 until n) {
                if (mask == 0) { current = byte(); mask = 0x80 }
                out[i] = current and mask != 0
                mask = mask ushr 1
            }
            return out
        }

        fun definedBits(n: Int): BooleanArray = if (byte() != 0) BooleanArray(n) { true } else bits(n)

        fun u32(): Long {
            if (bytes.size - pos < 4) fail("truncated header")
            return readU32Le(bytes, pos).also { pos += 4 }
        }

        fun u64(): Long {
            if (bytes.size - pos < 8) fail("truncated header")
            return readI64Le(bytes, pos).also { pos += 8 }
        }

        fun digests(n: Int): Array<Long?> {
            val defined = definedBits(n)
            return Array(n) { if (defined[it]) u32() else null }
        }

        fun skipArchiveProperties() {
            while (true) {
                if (byte() == END) return
                skip(size())
            }
        }

        fun streamsInfo(): Streams {
            var packPosition = 0L
            var packSizes = LongArray(0)
            var folders = emptyList<Folder>()
            var id = byte()
            if (id == PACK_INFO) {
                packPosition = size()
                val count = count()
                packSizes = LongArray(count)
                id = byte()
                if (id == SIZE) { for (i in 0 until count) packSizes[i] = size(); id = byte() }
                if (id == CRC) { digests(count); id = byte() }
                if (id != END) fail("unexpected pack info property $id")
                id = byte()
            }
            if (id == UNPACK_INFO) {
                expect(FOLDER)
                val count = count()
                if (byte() != 0) throw ArchiveUnsupportedException("7z: external folder records are not supported")
                folders = List(count) { folder() }
                expect(CODERS_UNPACK_SIZE)
                for (folder in folders) for (i in folder.unpackSizes.indices) folder.unpackSizes[i] = size()
                id = byte()
                if (id == CRC) {
                    val crcs = digests(count)
                    folders.forEachIndexed { i, folder -> folder.crc = crcs[i] }
                    id = byte()
                }
                if (id != END) fail("unexpected unpack info property $id")
                id = byte()
            }
            var packStream = 0
            for (folder in folders) {
                folder.firstPackStream = packStream
                packStream += folder.packedStreams.size
            }
            if (packStream > packSizes.size) fail("folders use more packed streams than exist")
            val unpackStreams = IntArray(folders.size) { 1 }
            var substreamSizes = LongArray(folders.size) { folders[it].size }
            var substreamCrcs = Array(folders.size) { folders[it].crc }
            if (id == SUBSTREAMS_INFO) {
                id = byte()
                if (id == NUM_UNPACK_STREAM) {
                    for (i in folders.indices) unpackStreams[i] = count()
                    id = byte()
                }
                // Each count alone is bounded by the header, but their sum is not: every
                // substream is a file, so the sum answers to maxEntries before anything is
                // allocated for it. It is summed as a Long, since it can pass Int.MAX_VALUE, which
                // no maxEntries allows.
                val declared = unpackStreams.fold(0L) { total, n -> total + n }
                if (declared > limits.maxEntries) throw DecompressionBombException("entry count $declared exceeds limit ${limits.maxEntries}")
                val totalStreams = declared.toInt()
                substreamSizes = LongArray(totalStreams)
                var k = 0
                val hasSizes = id == SIZE
                for (i in folders.indices) {
                    if (unpackStreams[i] == 0) continue
                    var sum = 0L
                    for (j in 0 until unpackStreams[i] - 1) {
                        val s = if (hasSizes) size() else 0L
                        substreamSizes[k++] = s
                        sum += s
                        if (sum < 0 || sum > folders[i].size) fail("substream sizes exceed their folder")
                    }
                    substreamSizes[k++] = folders[i].size - sum
                }
                if (hasSizes) id = byte()
                substreamCrcs = arrayOfNulls(totalStreams)
                var needed = 0
                for (i in folders.indices) if (!(unpackStreams[i] == 1 && folders[i].crc != null)) needed += unpackStreams[i]
                if (id == CRC) {
                    val crcs = digests(needed)
                    var c = 0
                    k = 0
                    for (i in folders.indices) {
                        if (unpackStreams[i] == 1 && folders[i].crc != null) substreamCrcs[k++] = folders[i].crc
                        else repeat(unpackStreams[i]) { substreamCrcs[k++] = crcs[c++] }
                    }
                    id = byte()
                } else {
                    k = 0
                    for (i in folders.indices) {
                        if (unpackStreams[i] == 1) substreamCrcs[k++] = folders[i].crc else k += unpackStreams[i]
                    }
                }
                if (id != END) fail("unexpected substreams property $id")
                id = byte()
            }
            if (id != END) fail("unexpected streams property $id")
            return Streams(packPosition, packSizes, folders, unpackStreams, substreamSizes, substreamCrcs)
        }

        private fun folder(): Folder {
            val coderCount = count()
            if (coderCount !in 1..64) fail("folder has $coderCount coders")
            val coders = List(coderCount) {
                val flags = byte()
                if (flags and 0x80 != 0) throw ArchiveUnsupportedException("7z: alternative coder methods are not supported")
                val idSize = flags and 0x0F
                if (bytes.size - pos < idSize) fail("truncated coder id")
                val method = (0 until idSize).joinToString("") { (bytes[pos + it].toInt() and 0xFF).toString(16).padStart(2, '0') }
                pos += idSize
                val inputs: Int
                val outputs: Int
                if (flags and 0x10 != 0) { inputs = count(); outputs = count() } else { inputs = 1; outputs = 1 }
                if (inputs !in 1..64 || outputs !in 1..64) fail("coder has $inputs inputs and $outputs outputs")
                val properties = if (flags and 0x20 != 0) {
                    val n = size()
                    skip(n)
                    bytes.copyOfRange(pos - n.toInt(), pos)
                } else ByteArray(0)
                Coder(method, inputs, outputs, properties)
            }
            val totalOutputs = coders.sumOf { it.outputs }
            val totalInputs = coders.sumOf { it.inputs }
            // 7-Zip's own bound. Real folders stay far below it: BCJ2 has 4 inputs.
            if (totalInputs > MAX_STREAMS || totalOutputs > MAX_STREAMS) fail("folder has $totalInputs inputs and $totalOutputs outputs, above $MAX_STREAMS")
            val bindPairs = List(totalOutputs - 1) {
                val input = count(); val output = count()
                if (input >= totalInputs || output >= totalOutputs) fail("bind pair out of range")
                intArrayOf(input, output)
            }
            val packedCount = totalInputs - bindPairs.size
            if (packedCount < 1) fail("folder has no packed stream")
            val packed = if (packedCount == 1) {
                intArrayOf((0 until totalInputs).first { input -> bindPairs.none { it[0] == input } })
            } else IntArray(packedCount) { count().also { if (it >= totalInputs) fail("packed stream index out of range") } }
            if (bindPairs.map { it[1] }.toSet().size != bindPairs.size) fail("duplicate bind pair output")
            return Folder(coders, bindPairs, packed, LongArray(totalOutputs))
        }

        fun filesInfo(streams: Streams?): Pair<List<ArchiveEntry>, List<Location?>> {
            val count = count()
            limits.checkEntryCount(count)
            var emptyStream = BooleanArray(count)
            var emptyFile = BooleanArray(0)
            var anti = BooleanArray(0)
            var names: List<Pair<String, ByteArray>>? = null
            var modified: Array<ArchiveTime?> = arrayOfNulls(count)
            var created: Array<ArchiveTime?> = arrayOfNulls(count)
            var accessed: Array<ArchiveTime?> = arrayOfNulls(count)
            var attributes: Array<Long?> = arrayOfNulls(count)
            while (true) {
                val type = byte()
                if (type == END) break
                val size = size()
                val end = pos + size
                if (size > bytes.size - pos) fail("file property runs past the header")
                when (type) {
                    EMPTY_STREAM -> emptyStream = bits(count)
                    EMPTY_FILE -> emptyFile = bits(emptyStream.count { it })
                    ANTI -> anti = bits(emptyStream.count { it })
                    NAME -> {
                        if (byte() != 0) throw ArchiveUnsupportedException("7z: external names are not supported")
                        names = List(count) {
                            val start = pos
                            while (true) {
                                if (end - pos < 2) fail("unterminated file name")
                                if (bytes[pos].toInt() == 0 && bytes[pos + 1].toInt() == 0) break
                                pos += 2
                            }
                            val raw = bytes.copyOfRange(start, pos)
                            pos += 2
                            CharArray(raw.size / 2) { i -> ((raw[2 * i].toInt() and 0xFF) or (raw[2 * i + 1].toInt() and 0xFF shl 8)).toChar() }
                                .concatToString() to raw
                        }
                    }
                    CREATED_TIME, ACCESSED_TIME, MODIFIED_TIME -> {
                        val defined = definedBits(count)
                        // Creation and access times are informational: external ones are skipped, as before.
                        if (byte() != 0) {
                            if (type == MODIFIED_TIME) throw ArchiveUnsupportedException("7z: external times are not supported")
                            pos = end.toInt()
                            continue
                        }
                        val times = Array(count) { if (defined[it]) ArchiveTime.fromFileTime(u64()) else null }
                        when (type) {
                            CREATED_TIME -> created = times
                            ACCESSED_TIME -> accessed = times
                            else -> modified = times
                        }
                    }
                    ATTRIBUTES -> {
                        val defined = definedBits(count)
                        if (byte() != 0) throw ArchiveUnsupportedException("7z: external attributes are not supported")
                        attributes = Array(count) { if (defined[it]) u32() else null }
                    }
                    else -> {}
                }
                pos = end.toInt()
            }
            val entries = ArrayList<ArchiveEntry>(count)
            val locations = ArrayList<Location?>(count)
            var emptyIndex = 0
            var folderIndex = 0
            var inFolder = 0
            var offset = 0L
            var substream = 0
            for (i in 0 until count) {
                val (name, raw) = names?.get(i) ?: fail("files have no names")
                val attribute = attributes[i]
                val hasStream = !emptyStream[i]
                var location: Location? = null
                var size = 0L
                var packedShare = 0L
                var codec = CodecId.STORE
                var encrypted = false
                val isDirectory: Boolean
                if (hasStream) {
                    if (streams == null) fail("file has data but the archive has no streams")
                    while (folderIndex < streams.folders.size && inFolder >= streams.unpackStreams[folderIndex]) {
                        folderIndex++; inFolder = 0; offset = 0
                    }
                    if (folderIndex >= streams.folders.size || substream >= streams.substreamSizes.size) fail("more files than streams")
                    val folder = streams.folders[folderIndex]
                    size = streams.substreamSizes[substream]
                    location = Location(folderIndex, offset, streams.substreamCrcs[substream])
                    val packed = folder.packedStreams.indices.sumOf { streams.packSizes[folder.firstPackStream + it] }
                    packedShare = if (folder.size == 0L) 0 else (packed.toDouble() * size / folder.size).toLong()
                    codec = codecOf(folder)
                    encrypted = folder.coders.any { it.method == AES }
                    offset += size
                    inFolder++
                    substream++
                    isDirectory = attribute?.let { it and 0x10L != 0L } ?: false
                } else {
                    val emptyIsFile = emptyFile.getOrElse(emptyIndex) { false }
                    val isAnti = anti.getOrElse(emptyIndex) { false }
                    emptyIndex++
                    if (isAnti) continue
                    isDirectory = !emptyIsFile || attribute?.let { it and 0x10L != 0L } == true
                }
                val mode = attribute?.takeIf { it and 0x8000L != 0L }?.let { (it ushr 16).toInt() }
                entries.add(ArchiveEntry(name, size, isDirectory) {
                    lastModified = modified[i]
                    lastAccessed = accessed[i]
                    this.created = created[i]
                    // The low half holds Windows attributes; 7-Zip's 0x8000 flag marks a Unix mode above them.
                    windowsAttributes = attribute?.let { if (it and 0x8000L != 0L) (it and 0x7FFFL).toInt() else it.toInt() }
                    compressedSize = packedShare
                    this.codec = codec
                    isEncrypted = encrypted
                    encryption = if (encrypted) ArchiveEncryption.SEVEN_ZIP_AES_256 else null
                    crc32 = location?.crc
                    unixMode = mode
                }.withNameBytes(raw))
                locations.add(location)
            }
            return entries to locations
        }
    }

    /** The folder's compression method, ignoring encryption and filters such as BCJ and delta. */
    private fun codecOf(folder: Folder): CodecId {
        val methods = folder.coders.map { it.method }
        return when {
            LZMA2 in methods -> CodecId.LZMA2
            LZMA in methods -> CodecId.LZMA
            BZIP2 in methods -> CodecId.BZIP2
            DEFLATE64 in methods -> CodecId.DEFLATE64
            DEFLATE in methods -> CodecId.DEFLATE
            PPMD in methods -> CodecId.PPMD
            ZSTD in methods -> CodecId.ZSTD
            methods.all { it == COPY || it == AES || it == DELTA || it == BCJ_X86 || it in BRANCH_FILTERS } -> CodecId.STORE
            else -> CodecId("7z-${methods.first()}")
        }
    }

    /** The format descriptor, and the reader's internal format constants. */
    public companion object {
        /** 7z's descriptor: its six-byte signature. */
        @JvmField
        public val FORMAT: FormatSpec = FormatSpec.byHeader(ArchiveFormat.SEVEN_ZIP, { header, _ ->
            header.hasPrefix(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)
        }) { source, options -> SevenZipReader(source, options) }
        private val SIGNATURE = byteArrayOf('7'.code.toByte(), 'z'.code.toByte(), 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
        private const val SIGNATURE_SIZE = 32L

        private const val END = 0x00
        private const val HEADER = 0x01
        private const val ARCHIVE_PROPERTIES = 0x02
        private const val ADDITIONAL_STREAMS = 0x03
        private const val MAIN_STREAMS = 0x04
        private const val FILES_INFO = 0x05
        private const val PACK_INFO = 0x06
        private const val UNPACK_INFO = 0x07
        private const val SUBSTREAMS_INFO = 0x08
        private const val SIZE = 0x09
        private const val CRC = 0x0A
        private const val FOLDER = 0x0B
        private const val CODERS_UNPACK_SIZE = 0x0C
        private const val NUM_UNPACK_STREAM = 0x0D
        private const val EMPTY_STREAM = 0x0E
        private const val EMPTY_FILE = 0x0F
        private const val ANTI = 0x10
        private const val NAME = 0x11
        private const val CREATED_TIME = 0x12
        private const val ACCESSED_TIME = 0x13
        private const val MODIFIED_TIME = 0x14
        private const val ATTRIBUTES = 0x15
        private const val ENCODED_HEADER = 0x17

        private const val COPY = "00"

        /** The folder size above which one file's read streams its folder rather than decoding it whole. */
        private const val STREAM_FOLDER = 8L shl 20

        /** The largest folder an array read decodes whole and keeps for the files after it. */
        private const val KEEP_FOLDER = 256L shl 20

        /** The most inputs, and the most outputs, the coders of one folder may have together. */
        private const val MAX_STREAMS = 64
        /** Branch filters by 7z method id, in the old 03 03 xx xx form and the new one-byte form. */
        private val BRANCH_FILTERS = mapOf(
            "03030205" to "ppc", "05" to "ppc", "03030401" to "ia64", "06" to "ia64",
            "03030501" to "arm", "07" to "arm", "03030701" to "armt", "08" to "armt",
            "03030805" to "sparc", "09" to "sparc", "0a" to "arm64",
        )
        private const val DELTA = "03"
        private const val LZMA = "030101"
        private const val LZMA2 = "21"
        private const val DEFLATE = "040108"
        private const val DEFLATE64 = "040109"
        private const val BZIP2 = "040202"
        /** 7-Zip-zstd's zstd coder. */
        private const val ZSTD = "04f71101"
        private const val PPMD = "030401"
        private const val AES = "06f10701"
        private const val BCJ_X86 = "03030103"

        /** The coders that the built-in registry binds and [METHODS] leaves out. */
        private const val BCJ2 = "0303011b"

        private val BOUND_ELSEWHERE = mapOf(
            DEFLATE to CodecId.DEFLATE, DEFLATE64 to CodecId.DEFLATE64, BZIP2 to CodecId.BZIP2, PPMD to CodecId.PPMD,
            ZSTD to CodecId.ZSTD,
        )

        /**
         * The coders a 7z reader decodes without being given a registry: Copy, LZMA, LZMA2, the
         * branch filters, Delta and AES. To read DEFLATE and Deflate64 coders too, pass
         * `FlateCodecs.register(METHODS)`; bzip2, PPMd and 7-Zip-zstd's zstd come the same way from
         * `Bzip2Codecs`, `PpmdCodecs` and `ZstdCodecs`. `Codecs.REGISTRY` of the umbrella artifact has them all, and
         * [io.github.yuroyami.archivekodec.ArchiveKodec.open] passes it already.
         */
        @JvmField
        public val METHODS: CodecRegistry = LzmaMethods.SEVEN_ZIP_BRANCH.entries.fold(
            CodecRegistry.EMPTY.withMethod("7z", LZMA, LzmaMethods.SEVEN_ZIP_LZMA)
                .withMethod("7z", LZMA2, LzmaMethods.SEVEN_ZIP_LZMA2)
                .withMethod("7z", DELTA, LzmaMethods.SEVEN_ZIP_DELTA),
        ) { registry, (id, filter) -> registry.withMethod("7z", id, filter) }
    }
}

private fun saturatingAdd(a: Long, b: Long): Long = if (b > 0 && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
