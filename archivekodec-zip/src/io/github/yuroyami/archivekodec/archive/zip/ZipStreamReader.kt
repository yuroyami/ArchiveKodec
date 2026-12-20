package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.DuplicateNames
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.archive.withEntryContext
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.codec.Store
import io.github.yuroyami.archivekodec.codec.deflate.Deflate64Decoding
import io.github.yuroyami.archivekodec.codec.deflate.DeflateDecoding
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.PathGuard
import io.github.yuroyami.archivekodec.util.DosTime
import io.github.yuroyami.archivekodec.util.readI64Le
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.jvm.JvmOverloads

/**
 * Reads a ZIP forward from a non-seekable [ByteSource], local header by local header, in the
 * sequential profile: [next] moves to the next entry, skipping what of the current one was not
 * read, and [read] streams the current entry's data to a sink, checking its CRC-32 and size.
 * The central directory ends the listing. Prefer [ZipReader] whenever the source can seek: the
 * central directory is what defines a ZIP, and this reader never sees it.
 *
 * What the profile reads:
 * - entries whose local header gives the sizes (ZIP64 included), with any method the
 *   [codecs] bind (STORE, DEFLATE and Deflate64 by default, as [ZipReader.METHODS]);
 * - entries sized by a data descriptor (general purpose bit 3) whose DEFLATE or Deflate64 data
 *   ends itself, and STORE entries whose descriptor carries its signature: the data ends at the
 *   first signed descriptor whose CRC-32 and sizes match the bytes before it. 4- and 8-byte
 *   descriptor sizes are told apart by those values.
 *
 * Its known limits:
 * - Refused with [ArchiveUnsupportedException]: encrypted entries; an entry sized only by a
 *   descriptor whose method does not end itself (or a STORE entry with an unsigned descriptor);
 *   a method the [codecs] lack.
 * - Unix modes, Windows attributes and comments live only in the central directory, so the
 *   entries lack them. The central directory also decides what the archive holds: a local
 *   record it leaves out (replaced or deleted by an appending tool) is listed here.
 * - A prefix before the first local header (a self-extracting stub) or a split archive is a
 *   damaged header.
 *
 * Names are checked as [ArchiveLimits.rejectUnsafeNames] and [ArchiveLimits.rejectDuplicateNames]
 * say, and entries count against [ArchiveLimits.maxEntries]. The reader is fail-stop like
 * [io.github.yuroyami.archivekodec.archive.tar.TarStreamReader] (in `archivekodec-unix`): after
 * an exception from [next] or [read], later calls rethrow it, except a size refusal by [read],
 * which consumes nothing and leaves [next] able to skip the entry. Not thread-safe.
 *
 * Threads: not thread-safe, and single use. It does not close the source it was given (docs/threads.md).
 */
public class ZipStreamReader @JvmOverloads public constructor(
    source: ByteSource,
    private val limits: ArchiveLimits = ArchiveLimits.DEFAULT,
    private val nameDecoder: ArchiveNameDecoder = ArchiveNameDecoder.CP437,
    /** Decoder bindings by ZIP method; custom codecs must enforce the supplied limits. */
    public val codecs: CodecRegistry = ZipReader.METHODS,
) {
    private val input = SourceBuffer(source)
    private val failure = FailStop()
    private val duplicates = if (limits.rejectDuplicateNames) DuplicateNames() else null
    private var count = 0
    private var ended = false
    private var pending: Local? = null

    /** The entry [next] returned last, or null before the first and after the end. */
    public var current: ArchiveEntry? = null
        private set

    private class Local(
        val entry: ArchiveEntry,
        val method: Int,
        val flags: Int,
        val crc: Long,
        /** -1 when a descriptor gives the sizes. */
        val compressedSize: Long,
        val size: Long,
        val dataStart: Long,
    ) {
        val descriptor: Boolean get() = flags and 0x08 != 0
        var consumed = false
    }

    /**
     * Move to the next entry and return it, or null at the central directory or the end of the
     * input. An entry sized by a descriptor has size and compressed size -1 until it is read.
     *
     * @throws ArchiveFormatException for a damaged or truncated header.
     * @throws ArchiveUnsupportedException when the entry not read before cannot be skipped
     *   (encrypted, or sized by a descriptor that cannot be found).
     * @throws io.github.yuroyami.archivekodec.security.ArchivePathException for an unsafe or
     *   repeated name, when the limits reject them.
     * @throws io.github.yuroyami.archivekodec.security.DecompressionBombException past
     *   [ArchiveLimits.maxEntries].
     */
    @Throws(ArchiveException::class)
    public fun next(): ArchiveEntry? = failure.guarded {
        pending?.let { if (!it.consumed) consume(it, null, ArchiveLimits.UNBOUNDED) }
        pending = null
        current = null
        if (ended) return@guarded null
        nextHeader()
    }

    /**
     * Stream the current entry's data to [sink] and return the bytes written. [limits] bound the
     * entry's size: when the local header gives a size they do not allow, nothing is consumed
     * and [next] can skip the entry. Each entry is read at most once.
     *
     * @throws ArchiveFormatException for damaged data, a CRC-32 or size mismatch, or truncation.
     * @throws ArchiveUnsupportedException for an entry outside the profile; see the class description.
     * @throws IllegalStateException with no current entry, or when it was already read.
     */
    @Throws(ArchiveException::class)
    @JvmOverloads
    public fun read(sink: ByteSink, limits: ArchiveLimits = this.limits): Long {
        failure.check()
        val local = pending ?: throw IllegalStateException("no current entry; call next() first")
        check(!local.consumed) { "the current entry was already read" }
        if (local.size >= 0) limits.checkOutputSize(local.size)
        return failure.guarded { consume(local, sink, limits) }
    }

    private fun nextHeader(): ArchiveEntry? {
        val at = input.streamPosition
        if (!input.ensure(4)) { ended = true; return null }
        when (readU32Le(input.buffer, input.position)) {
            ZipFormat.LOC -> Unit
            ZipFormat.CEN, ZipFormat.EOCD, ZipFormat.Z64_EOCD, ZipFormat.CEN_SIGNATURE -> { ended = true; return null }
            else -> throw ArchiveFormatException("ZIP: no local file header here; the sequential profile reads only from the archive's first byte", at)
        }
        val head = ByteArray(30)
        input.readFully(head, 0, 30, "ZIP local file header")
        val flags = readU16Le(head, 6)
        val method = readU16Le(head, 8)
        val dosTime = readU16Le(head, 10)
        val dosDate = readU16Le(head, 12)
        val crc = readU32Le(head, 14)
        var compressed = readU32Le(head, 18)
        var size = readU32Le(head, 22)
        val nameBytes = ByteArray(readU16Le(head, 26))
        val extra = ByteArray(readU16Le(head, 28))
        input.readFully(nameBytes, 0, nameBytes.size, "ZIP file name")
        input.readFully(extra, 0, extra.size, "ZIP extra field")
        val extraAt = at + 30 + nameBytes.size
        val diagnostic = nameBytes.decodeToString()

        if (compressed == 0xFFFFFFFFL || size == 0xFFFFFFFFL) {
            val zip64 = field(extra, 0x0001) ?: throw ArchiveFormatException("ZIP: missing required ZIP64 extra field", extraAt, diagnostic)
            var p = zip64.first
            fun value(what: String): Long {
                if (zip64.second - p < 8) throw ArchiveFormatException("ZIP: truncated ZIP64 extra field", extraAt + p, diagnostic)
                val v = readI64Le(extra, p)
                if (v < 0) throw ArchiveFormatException("ZIP: ZIP64 $what exceeds Long", extraAt + p, diagnostic)
                p += 8
                return v
            }
            // The local copy holds both sizes, uncompressed first.
            size = value("uncompressed size")
            compressed = value("compressed size")
        }
        val descriptor = flags and 0x08 != 0
        // With a descriptor the local sizes are usually zeros. A writer that knew them may fill
        // them in, and Info-ZIP writing to a pipe fills in only the uncompressed size, so they
        // count only with a compressed size.
        val known = !descriptor || compressed != 0L
        val utf8 = flags and 0x0800 != 0
        val name = if (utf8) ArchiveNameDecoder.UTF8.decodeStoredName(nameBytes, at + 30)
            else unicodePath(extra, nameBytes) ?: nameDecoder.decodeStoredName(nameBytes, at + 30)
        val metadata = ZipExtraMetadata.parse(extra, 0, extra.size)
        val aes = if (method == 99) field(extra, 0x9901)?.takeIf { it.second - it.first >= 7 }?.let { readU16Le(extra, it.first + 5) } else null
        val dataMethod = aes ?: method
        val entry = ArchiveEntry(name, if (known) size else -1, name.endsWith("/")) {
            compressedSize = if (known) compressed else -1
            codec = codecs.idForZipMethod(dataMethod) ?: ZipReader.binding(codecs, dataMethod)?.id ?: CodecId("zip-method-$dataMethod")
            isEncrypted = flags and 0x41 != 0 || method == 99
            crc32 = if (known && !descriptor) crc else null
            lastModified = metadata.modified ?: DosTime.toEpochSeconds(dosDate, dosTime)?.let { ArchiveTime(it) }
            lastAccessed = metadata.accessed
            created = metadata.created
            uid = metadata.uid
            gid = metadata.gid
        }.withZipMethod(method).withNameBytes(nameBytes).locatedAt(at)
        if (limits.rejectUnsafeNames && !PathGuard.isRootDirectory(name, entry.isDirectory)) PathGuard.sanitize(name)
        duplicates?.add(entry)
        limits.checkEntryCount(++count)
        val local = Local(entry, method, flags, crc, if (known) compressed else -1, if (known) size else -1, input.streamPosition)
        pending = local
        current = entry
        return entry
    }

    /** Read [local]'s data into [sink], or past it when [sink] is null, and its descriptor. */
    private fun consume(local: Local, sink: ByteSink?, limits: ArchiveLimits): Long {
        local.consumed = true
        val entry = local.entry
        if (sink == null && local.compressedSize >= 0) {
            // Skipping an entry whose size is known needs no decoding, encrypted or not.
            skip(local.compressedSize, entry.name)
            if (local.descriptor) descriptor(local, local.compressedSize, local.size)
            return 0
        }
        if (entry.isEncrypted) throw ArchiveUnsupportedException("ZIP: encrypted entries are outside the sequential profile; read them with ZipReader", local.dataStart, entry.name)
        val crc = Crc32()
        var written = 0L
        val out = ByteSink { bytes, offset, length ->
            // Checked before each write: stored data sized by a descriptor has no size to check first.
            if (sink != null) limits.checkOutputSize(written + length)
            crc.update(bytes, offset, length)
            written += length
            sink?.write(bytes, offset, length)
        }
        val compressed: Long
        try {
            compressed = if (local.compressedSize >= 0) decodeKnown(local, out, limits)
                else when (local.method) {
                    8, 9 -> inflate(local, out, limits)
                    0 -> storedUntilDescriptor(local, crc, out, limits)
                    else -> throw ArchiveUnsupportedException(
                        "ZIP: method ${local.method} sized by a data descriptor does not show where it ends; read it with ZipReader", local.dataStart, entry.name,
                    )
                }
        } catch (error: ArchiveException) {
            throw error.withEntryContext(entry.name, local.dataStart, relativeOffset = true)
        }
        val expectedCrc: Long
        val expectedSize: Long
        if (local.descriptor) {
            val described = descriptor(local, compressed, written)
            expectedCrc = described.first
            expectedSize = described.second
        } else {
            expectedCrc = local.crc
            expectedSize = local.size
        }
        if (written != expectedSize) throw ArchiveFormatException("ZIP: output size $written differs from declared size $expectedSize", local.dataStart, entry.name)
        if (crc.value() != expectedCrc) throw ArchiveFormatException("ZIP: CRC-32 mismatch", local.dataStart, entry.name)
        return written
    }

    /** Decode exactly [Local.compressedSize] bytes; returns them. */
    private fun decodeKnown(local: Local, out: ByteSink, limits: ArchiveLimits): Long {
        val entry = local.entry
        val total = local.compressedSize
        limits.checkOutputSize(local.size)
        limits.checkRatio(total, local.size)
        if (local.method == 0 && total != local.size) {
            throw ArchiveFormatException("ZIP: stored compressed size $total differs from output size ${local.size}", 0)
        }
        var left = total
        val view = ByteSource { into, offset, length ->
            when {
                left == 0L -> -1
                !input.ensure(1) -> throw ArchiveFormatException("ZIP: '${entry.name}' is truncated", input.streamPosition)
                else -> {
                    val n = minOf(left, input.available.toLong(), length.toLong()).toInt()
                    input.buffer.copyInto(into, offset, input.position, input.position + n)
                    input.position += n
                    left -= n
                    n
                }
            }
        }
        var produced = 0L
        val capped = ByteSink { bytes, offset, length ->
            if (produced + length > local.size) throw ArchiveFormatException("ZIP: output passes the declared size ${local.size}", 0)
            produced += length
            out.write(bytes, offset, length)
        }
        val relaxed = limits.copy { maxCompressionRatio = Int.MAX_VALUE }
        val binding = ZipReader.binding(codecs, local.method)
        val codec = codecs.decoderForZipMethod(local.method)
        when {
            binding != null -> binding.decode(MethodInput("zip", local.method.toString(), ZipLegacy.properties(local.method, local.flags), local.size, relaxed, view), capped)
            codec === Store -> {
                val chunk = ByteArray(minOf(maxOf(total, 1L), 1L shl 16).toInt())
                while (true) {
                    val n = view.read(chunk, 0, chunk.size)
                    if (n < 0) break
                    capped.write(chunk, 0, n)
                }
            }
            codec === DeflateDecoding || codec === Deflate64Decoding -> {
                val buffered = SourceBuffer(view)
                val output = Inflate.Output(relaxed, Int.MAX_VALUE, expectedSize = local.size, sink = capped, reserveInputSize = false)
                Inflate.inflateFrom(buffered, output, deflate64 = codec === Deflate64Decoding)
                if (!buffered.atEnd()) throw ArchiveFormatException("deflate: trailing bytes after stream", buffered.streamPosition)
                output.finish()
            }
            codec != null -> codec.decompress(view, capped, relaxed)
            else -> throw ArchiveUnsupportedException(ZipReader.missingMethod(local.method), 0)
        }
        // A decoder may stop before the end of its data; what is left belongs to this entry.
        while (left > 0) {
            if (!input.ensure(1)) throw ArchiveFormatException("ZIP: '${entry.name}' is truncated", input.streamPosition)
            val n = minOf(left, input.available.toLong()).toInt()
            input.position += n
            left -= n
        }
        return total
    }

    /** Inflate from the shared buffer, which the inflater leaves right after the stream; returns the bytes it took. */
    private fun inflate(local: Local, out: ByteSink, limits: ArchiveLimits): Long {
        val start = input.streamPosition
        val output = Inflate.Output(limits, Int.MAX_VALUE, sink = out, reserveInputSize = false)
        Inflate.inflateFrom(input, output, deflate64 = local.method == 9, origin = start)
        output.finish()
        return input.streamPosition - start
    }

    /**
     * Copy stored data up to the first signed descriptor whose CRC-32 and sizes match the data
     * before it. A false match needs the data to hold the signature followed by its own CRC-32
     * and length, which a writer never produces by chance.
     */
    private fun storedUntilDescriptor(local: Local, crc: Crc32, out: ByteSink, limits: ArchiveLimits): Long {
        var copied = 0L
        while (true) {
            // The longest descriptor is 24 bytes: signature, CRC-32 and two 8-byte sizes.
            input.ensure(24)
            if (input.available < 16) throw ArchiveFormatException("ZIP: stored data sized by a descriptor ends without one", input.streamPosition, local.entry.name)
            val last = input.position + input.available - 16
            var i = input.position
            while (i <= last) {
                if (input.buffer[i].toInt() == 0x50 && readU32Le(input.buffer, i) == ZipFormat.DATA_DESCRIPTOR) {
                    copied += flush(out, i) // the running CRC-32 now covers everything before the candidate
                    if (matches(i, crc.value(), copied, input.available)) return copied
                }
                i++
            }
            // Keep the last 15 bytes, where a descriptor's start may lie, and read on.
            copied += flush(out, last + 1)
            limits.checkOutputSize(copied)
        }
    }

    /** Write the buffered bytes before [until] and move past them; returns their count. */
    private fun flush(out: ByteSink, until: Int): Int {
        val n = until - input.position
        if (n > 0) {
            out.write(input.buffer, input.position, n)
            input.position = until
        }
        return maxOf(n, 0)
    }

    private fun skip(count: Long, name: String) {
        var left = count
        while (left > 0) {
            if (!input.ensure(1)) throw ArchiveFormatException("ZIP: '$name' is truncated", input.streamPosition, name)
            val n = minOf(left, input.available.toLong()).toInt()
            input.position += n
            left -= n
        }
    }

    /** Whether a descriptor at [at] (signature included) gives [crc] and, for both sizes, [size]. */
    private fun matches(at: Int, crc: Long, size: Long, available: Int): Boolean {
        val b = input.buffer
        if (readU32Le(b, at + 4) != crc) return false
        // The 8-byte layout first: an empty entry's ZIP64 descriptor also matches the 4-byte one.
        if (available >= 24 && readI64Le(b, at + 8) == size && readI64Le(b, at + 16) == size) return true
        return readU32Le(b, at + 8) == size && readU32Le(b, at + 12) == size
    }

    /**
     * Read the descriptor after the data: an optional signature, the CRC-32, then both sizes in
     * 4 or 8 bytes, told apart by matching what was read. Returns its CRC-32 and size.
     */
    private fun descriptor(local: Local, compressed: Long, size: Long): Pair<Long, Long> {
        val at = input.streamPosition
        input.ensure(24)
        if (input.available >= 4 && readU32Le(input.buffer, input.position) == ZipFormat.DATA_DESCRIPTOR) input.position += 4
        input.ensure(20)
        val available = input.available
        if (available < 12) throw ArchiveFormatException("ZIP: truncated data descriptor", at, local.entry.name)
        val b = input.buffer
        val p = input.position
        val described = readU32Le(b, p)
        val short = readU32Le(b, p + 4) == compressed && readU32Le(b, p + 8) == size
        val long = available >= 20 && readI64Le(b, p + 4) == compressed && readI64Le(b, p + 12) == size
        when {
            // The 8-byte layout first: an empty entry's ZIP64 descriptor, whose high halves are
            // zero, matches the 4-byte one too, and a 4-byte one followed by a signature cannot
            // match the 8-byte one.
            long -> input.position += 20
            short -> input.position += 12
            // Neither layout matches: report the sizes as the 4-byte layout reads them.
            else -> throw ArchiveFormatException(
                "ZIP: data descriptor sizes ${readU32Le(b, p + 4)}/${readU32Le(b, p + 8)} differ from the data's $compressed/$size", at, local.entry.name,
            )
        }
        if (local.compressedSize >= 0 && local.compressedSize != compressed) {
            throw ArchiveFormatException("ZIP: local and descriptor sizes disagree", at, local.entry.name)
        }
        return described to size
    }

    private companion object {
        /** The data range of extra field [id] in [extra], or null. */
        fun field(extra: ByteArray, id: Int): Pair<Int, Int>? {
            var p = 0
            while (extra.size - p >= 4) {
                val length = readU16Le(extra, p + 2)
                if (length > extra.size - p - 4) return null
                if (readU16Le(extra, p) == id) return (p + 4) to (p + 4 + length)
                p += 4 + length
            }
            return null
        }

        /** The Info-ZIP Unicode Path (0x7075) name, when its CRC-32 matches the stored name. */
        fun unicodePath(extra: ByteArray, stored: ByteArray): String? {
            val (start, end) = field(extra, 0x7075) ?: return null
            if (end - start < 5 || extra[start].toInt() != 1 || readU32Le(extra, start + 1) != Crc32.of(stored)) return null
            return try { extra.decodeToString(start + 5, end, throwOnInvalidSequence = true) } catch (_: CharacterCodingException) { null }
        }
    }
}
