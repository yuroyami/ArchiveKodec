package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.archive.ArchiveWriter
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.codec.MethodEncoder
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.deflate.Deflate
import io.github.yuroyami.archivekodec.codec.deflate.DeflateEncoderSession
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.le16
import io.github.yuroyami.archivekodec.util.le32
import io.github.yuroyami.archivekodec.util.le64

/**
 * Writes a ZIP archive to a [ByteSink] one entry at a time, so neither the archive nor an
 * entry ever sits in memory whole, and the archive may pass 4 GiB. Use it instead of
 * [ZipWriter] when the data is large or arrives as a stream, of a known size or not. Both keep
 * and drop the same things of an [EntrySpec], under the same name rules.
 *
 * Sizes and the CRC-32 are known only once an entry's data has passed, so each nonempty file
 * has general purpose bit 3 set: its local header holds zeros, and a data descriptor with the
 * signature `PK\x07\x08` follows the data. The central directory holds the real values. An
 * empty file and a directory have no descriptor, as [ZipWriter] writes them.
 *
 * ZIP64 is written where it is needed, as `java.util.zip` and Go's `archive/zip` write it: a
 * data descriptor has 8-byte sizes when a size exceeds 0xFFFFFFFF; a size or local header
 * offset of 0xFFFFFFFF or more goes in a ZIP64 extra field in the central directory, never in
 * the local header, and the entry then needs version 4.5; the ZIP64 end records are written
 * when there are more than 65535 entries, or the central directory's size or offset reaches
 * 0xFFFFFFFF.
 *
 * The writer keeps one small record per entry (its name, comment, sizes and offset) until
 * [finish] writes the central directory; ZIP puts that directory at the end, so this memory
 * grows with the entry count, not with the data.
 *
 * With [ZipWriteOptions.encryption] each entry's data is encrypted as it passes. A
 * [ZipMethod.STORED] file with a descriptor reads
 * through the central directory, as [ZipReader], `unzip` and `java.util.zip.ZipFile` read, and
 * forward with [ZipStreamReader], which finds the end at the signed descriptor; other
 * forward-only readers such as `java.util.zip.ZipInputStream` cannot find where stored data
 * ends, so use [ZipMethod.DEFLATED] for those.
 *
 * Arguments are checked before anything is written, so a rejected put leaves the archive as
 * it was, and so does a source that fails on its first read. A failure after a call has
 * written anything to the sink, from the source, the sink or the encoder, leaves the archive
 * incomplete, so the writer stops: every later [put] and [finish] call
 * throws that same failure again and writes nothing. Not thread-safe.
 *
 * Methods beyond STORED and DEFLATED come from the codec registry of the [ZipWriteOptions] given
 * ([ZipWriter.METHODS] by default), as [ZipMethod] describes, and stream through their encoders'
 * sessions: LZMA with a 4 MiB dictionary (level 3) unless the entry's options say otherwise.
 *
 * Threads: not thread-safe, and single use. It does not close the sink it was given (docs/threads.md).
 */
public class ZipStreamWriter(private val sink: ByteSink, private val options: ZipWriteOptions) : ArchiveWriter {
    /** A writer with [ZipWriteOptions.DEFAULT]: ZIP's own methods, not strict, not encrypted. */
    public constructor(sink: ByteSink) : this(sink, ZipWriteOptions.DEFAULT)

    private val codecs = options.codecs ?: ZipWriter.METHODS

    private class Record(
        val item: ZipItem,
        val flags: Int,
        val method: Int,
        val crc: Long,
        val compressed: Long,
        val size: Long,
        val offset: Long,
        val extra: ByteArray,
        val versionNeeded: Int,
    )

    private val records = ArrayList<Record>()
    private val buffer = ByteArray(64 * 1024)
    private var position = 0L
    /** Central directory records kept verbatim from an archive this writer appends to ([ZipEditor]). */
    private var kept: List<ByteArray> = emptyList()

    /**
     * A writer that continues an existing archive for [ZipEditor]: the sink starts at the ZIP
     * offset [start], and [finish] writes the [kept] central directory records, unchanged and
     * in order, before those of the entries put here.
     */
    internal constructor(sink: ByteSink, options: ZipWriteOptions, start: Long, kept: List<ByteArray>) : this(sink, options) {
        position = start
        this.kept = kept
    }

    /** The ZIP offset of the next byte to write: the end of the archive once [finish] returned. */
    internal val offset: Long get() = position
    private var finished = false
    /** Keeps the failure that stopped the writer after output was written; later calls rethrow it. */
    private val failure = FailStop()

    private fun checkUsable() {
        failure.check()
        check(!finished) { "the ZIP stream is finished" }
    }

    /**
     * Write [entry], reading its data as it goes, in memory bounded by the encoder: about 1 MiB for
     * DEFLATE. [ZipWriter] says what ZIP keeps of it. Its method comes from the writer's registry.
     *
     * @throws ArchiveFormatException if the name breaks the rules [ZipWriter] states, the entry is a
     *   type ZIP cannot hold, or, when the writer is strict, it sets metadata ZIP drops.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException if the registry has
     *   no encoder for the entry's method.
     * @throws IllegalArgumentException if the options do not suit the method, or the comment is
     *   not valid Unicode or too long.
     * @throws IllegalStateException after [finish], or when the entry's data source was read already.
     * @throws ArchiveException for a failure of the data or the sink, or the failure that stopped the writer.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun put(entry: EntrySpec) {
        checkUsable()
        val item = ZipWriter.item(entry, options.strict)
        val encoder = ZipWriter.encoderFor(codecs, item.method)
        encoder?.check(item.options)
        if (item.isDirectory) {
            val offset = position
            failure.guarded { localHeader(item, item.timestamp, UTF8_FLAG, ZipMethod.STORED.code, 0, ZipMethod.STORED.versionNeeded) }
            records += Record(item, UTF8_FLAG, ZipMethod.STORED.code, 0, 0, 0, offset, item.timestamp, ZipMethod.STORED.versionNeeded)
            return
        }
        val data = item.openData()
        val first = readSome(data, item.name)
        failure.guarded { if (first < 0) writeEmpty(item, encoder) else writeFile(item, encoder, data, first) }
    }

    /**
     * An empty member: its sizes are known, so it needs no descriptor, and it is stored unless its
     * method is DEFLATE, as [ZipWriter] writes it.
     */
    private fun writeEmpty(item: ZipItem, encoder: MethodEncoder?) {
        if (item.size > 0) throw ArchiveFormatException("ZIP: '${item.name}' ended after 0 of ${item.size} bytes", entryName = item.name)
        val method = if (item.method.code > 8) ZipMethod.STORED else item.method
        val plain = when {
            method == ZipMethod.STORED -> ByteArray(0)
            encoder != null -> encoder.encodeToArray(ByteArray(0), item.options)
            else -> Deflate.encode(ByteArray(0), item.options as DeflateOptions? ?: DeflateOptions.DEFAULT)
        }
        val head = head(item, method)
        val stored = options.encryption?.encrypt(plain, 0) ?: plain
        val offset = position
        localHeader(item, head.extra, head.flags, head.method, stored.size.toLong(), head.versionNeeded)
        emit(stored, 0, stored.size)
        records += Record(item, head.flags, head.method, 0, stored.size.toLong(), 0, offset, head.extra, head.versionNeeded)
    }

    private fun writeFile(item: ZipItem, methodEncoder: MethodEncoder?, data: ByteSource, first: Int) {
        val head = head(item, item.method)
        val flags = head.flags or DESCRIPTOR_FLAG
        val offset = position
        localHeader(item, head.extra, flags, head.method, 0, head.versionNeeded)
        val dataStart = position
        val declared = item.size
        val crc = Crc32()
        var size = 0L
        // The CRC is not known yet, so ZipCrypto's check byte is the high byte of the DOS time.
        val cipher = options.encryption?.let { MemberCipher(it, item.dosDateTime ushr 8 and 0xFF, ::emit) }
        try {
            val stored: ByteSink = cipher ?: ByteSink(::emit)
            val encoder = when {
                item.method == ZipMethod.STORED -> null
                methodEncoder != null -> methodEncoder.encoder(stored, item.options)
                else -> DeflateEncoderSession(item.options as DeflateOptions? ?: DeflateOptions.DEFAULT, stored)
            }
            var n = first
            while (n >= 0) {
                if (declared != EntrySpec.UNKNOWN_SIZE && n > declared - size) {
                    throw ArchiveFormatException("ZIP: '${item.name}' has more data than its size $declared", entryName = item.name)
                }
                crc.update(buffer, 0, n)
                size += n
                (encoder ?: stored).write(buffer, 0, n)
                n = readSome(data, item.name)
            }
            encoder?.finish()
            cipher?.finish()
        } finally {
            cipher?.close()
        }
        if (declared != EntrySpec.UNKNOWN_SIZE && declared != size) {
            throw ArchiveFormatException("ZIP: '${item.name}' ended after $size of $declared bytes", entryName = item.name)
        }
        val compressed = position - dataStart
        // AE-2 stores no CRC: the authentication code covers the data instead.
        val value = if (head.method == ZipWriter.AES_METHOD) 0L else crc.value()
        val descriptor = ByteArrayBuilder(24)
        descriptor.le32(ZipFormat.DATA_DESCRIPTOR)
        descriptor.le32(value)
        if (compressed >= MAX_32 || size >= MAX_32) {
            descriptor.le64(compressed); descriptor.le64(size)
        } else {
            descriptor.le32(compressed); descriptor.le32(size)
        }
        flush(descriptor)
        records += Record(item, flags, head.method, value, compressed, size, offset, head.extra, head.versionNeeded)
    }

    /** What a member's method and the encryption make of its headers. */
    private class Head(val flags: Int, val method: Int, val extra: ByteArray, val versionNeeded: Int)

    private fun head(item: ZipItem, method: ZipMethod): Head {
        val encryption = options.encryption
        val flags = UTF8_FLAG or method.flags
        return when {
            encryption == null -> Head(flags, method.code, item.timestamp, method.versionNeeded)
            encryption.zipCrypto -> Head(flags or ZipWriter.ENCRYPTED_FLAG, method.code, item.timestamp, method.versionNeeded)
            else -> Head(
                flags or ZipWriter.ENCRYPTED_FLAG, ZipWriter.AES_METHOD,
                item.timestamp + ZipWriter.aesExtra(encryption.strength, method.code), maxOf(ZipWriter.AES_VERSION, method.versionNeeded),
            )
        }
    }

    /**
     * Write the central directory and the end records, with the options' comment, which end the archive. Later calls do
     * nothing, unless this one failed: then they throw its failure again.
     * @throws ArchiveException for a failure of the sink, or the failure that stopped the writer.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun finish(): Unit = finishRaw(options.commentBytes)

    /** Finish with the archive comment's stored bytes, kept verbatim by [ZipEditor]. */
    internal fun finishRaw(comment: ByteArray) {
        failure.check()
        if (finished) return
        require(comment.size <= 0xFFFF) { "ZIP: an archive comment of ${comment.size} bytes exceeds 65535" }
        failure.guarded { end(comment) }
    }

    private fun end(archiveComment: ByteArray) {
        val cdStart = position
        val out = ByteArrayBuilder(64 * 1024)
        for (record in kept) {
            out.append(record)
            if (out.size >= 60 * 1024) flush(out)
        }
        for (r in records) {
            val zip64 = ByteArrayBuilder(28)
            if (r.size >= MAX_32) zip64.le64(r.size)
            if (r.compressed >= MAX_32) zip64.le64(r.compressed)
            if (r.offset >= MAX_32) zip64.le64(r.offset)
            val item = r.item
            val extra = if (zip64.size == 0) r.extra else ByteArrayBuilder(r.extra.size + 4 + zip64.size).apply {
                append(r.extra)
                le16(0x0001); le16(zip64.size)
                append(zip64.toByteArray())
            }.toByteArray()
            val versionNeeded = if (zip64.size == 0) r.versionNeeded else maxOf(45, r.versionNeeded)
            out.le32(ZipFormat.CEN)
            out.le16(ZipWriter.versionMadeBy(versionNeeded, item.unixMode))
            out.le16(versionNeeded)
            out.le16(r.flags)
            out.le16(r.method)
            out.le16(item.dosDateTime and 0xFFFF); out.le16(item.dosDateTime ushr 16)
            out.le32(r.crc)
            out.le32(minOf(r.compressed, MAX_32)); out.le32(minOf(r.size, MAX_32))
            out.le16(item.nameBytes.size)
            out.le16(extra.size)
            out.le16(item.comment.size)
            out.le16(0)                        // disk start
            out.le16(0)                        // internal attrs
            out.le32(ZipWriter.externalAttributes(item.name, item.unixMode))
            out.le32(minOf(r.offset, MAX_32))
            out.append(item.nameBytes)
            out.append(extra)
            out.append(item.comment)
            if (out.size >= 60 * 1024) flush(out)
        }
        val cdSize = position + out.size - cdStart
        val count = kept.size + records.size
        if (count > 0xFFFF || cdSize >= MAX_32 || cdStart >= MAX_32) {
            val z64Pos = position + out.size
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
        out.le32(minOf(cdSize, MAX_32)); out.le32(minOf(cdStart, MAX_32))
        out.le16(archiveComment.size)
        out.append(archiveComment)
        flush(out)
        finished = true
        records.clear()
        kept = emptyList()
    }

    private fun localHeader(item: ZipItem, extra: ByteArray, flags: Int, method: Int, compressed: Long, versionNeeded: Int) {
        val out = ByteArrayBuilder(30 + item.nameBytes.size + extra.size)
        out.le32(ZipFormat.LOC)
        out.le16(versionNeeded)
        out.le16(flags)
        out.le16(method)
        out.le16(item.dosDateTime and 0xFFFF); out.le16(item.dosDateTime ushr 16)
        out.le32(0)                            // CRC-32: zero for an empty entry, else in the descriptor
        out.le32(compressed); out.le32(0)
        out.le16(item.nameBytes.size)
        out.le16(extra.size)
        out.append(item.nameBytes)
        out.append(extra)
        flush(out)
    }

    /** Read the next piece of [data] into [buffer]: its length, or -1 at the end. */
    private fun readSome(data: ByteSource, name: String): Int {
        val n = data.read(buffer, 0, buffer.size)
        if (n < 0) return -1
        FailStop.checkRead(n, buffer.size, "ZIP", name)
        return n
    }

    private fun flush(out: ByteArrayBuilder) {
        val bytes = out.takeByteArray()
        emit(bytes, 0, bytes.size)
    }

    private fun emit(bytes: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        sink.write(bytes, offset, length)
        position += length
    }

    private companion object {
        const val UTF8_FLAG = 0x0800
        const val DESCRIPTOR_FLAG = 0x0008
        const val MAX_32 = 0xFFFFFFFFL
    }
}
