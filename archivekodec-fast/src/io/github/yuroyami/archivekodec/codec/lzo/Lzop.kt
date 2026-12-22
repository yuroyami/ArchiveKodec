package io.github.yuroyami.archivekodec.codec.lzo

import io.github.yuroyami.archivekodec.codec.runSteps
import io.github.yuroyami.archivekodec.codec.SteppedSource
import io.github.yuroyami.archivekodec.codec.Steps
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Adler32
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * The lzop format (`.lzo`): a 9-byte magic, a header with its own Adler-32 or CRC-32, then
 * blocks of an uncompressed and a compressed size, optional checksums of either side, and the
 * data, which is LZO1X unless both sizes are equal; a zero size ends the file. Filters and
 * multi-part files are refused.
 */
@ArchiveKodecSpi public object Lzop {
    private val MAGIC = byteArrayOf(0x89.toByte(), 0x4C, 0x5A, 0x4F, 0x00, 0x0D, 0x0A, 0x1A, 0x0A)
    private const val F_ADLER32_D = 0x0001
    private const val F_ADLER32_C = 0x0002
    private const val F_H_EXTRA_FIELD = 0x0040
    private const val F_CRC32_D = 0x0100
    private const val F_CRC32_C = 0x0200
    private const val F_MULTIPART = 0x0400
    private const val F_H_FILTER = 0x0800
    private const val F_H_CRC32 = 0x1000
    private const val F_OS_UNIX = 0x03000000
    private const val MAX_BLOCK = 64 shl 20
    private const val BLOCK = 256 shl 10

    public fun isLzop(bytes: ByteArray): Boolean = bytes.size >= MAGIC.size && MAGIC.indices.all { bytes[it] == MAGIC[it] }

    public fun decompress(input: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = ByteArrayBuilder(minOf(maxOf(256, input.size * 3), 1 shl 20))
        runSteps { decode(SourceBuffer(ByteSource.of(input)), { b, o, n -> out.append(b, o, n) }, limits) { limits.checkRatio(input.size.toLong(), it) } }
        return out.takeByteArray()
    }

    /**
     * Decode the file read from [source] to [sink] and return the byte count. Memory is one
     * block, as the file's writer chose it: 256 KiB for `lzop`, at most 64 MiB.
     */
    public fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        return runSteps { decode(input, sink, limits) { limits.checkStreamRatio(input.streamPosition, it) } }
    }

    /** The output of [decompress] as a source, decoded a block at a time. */
    internal fun source(source: ByteSource, limits: ArchiveLimits): ByteSource {
        val input = SourceBuffer(source)
        return SteppedSource(source) { decode(input, it, limits) { limits.checkStreamRatio(input.streamPosition, it) } }
    }

    /** Decode the one file at the start of [source] to [sink]; return the bytes of [source] it took. */
    public fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long {
        val input = SourceBuffer(source)
        runSteps { decode(input, sink, limits, member = true) { limits.checkStreamRatio(input.streamPosition, it) } }
        return input.streamPosition
    }

    /** The decoder; [checkRatio] checks the output so far against the compressed size, whole or read so far. */
    private suspend fun Steps.decode(input: SourceBuffer, sink: ByteSink, limits: ArchiveLimits, member: Boolean = false, checkRatio: (Long) -> Unit): Long {
        limits.checkOutputSize(0)
        val magic = ByteArray(MAGIC.size)
        if (!input.ensure(MAGIC.size)) throw ArchiveFormatException("lzop: missing magic", 0)
        input.readFully(magic, 0, magic.size, "lzop magic")
        if (!isLzop(magic)) throw ArchiveFormatException("lzop: missing magic", 0)
        // The header's bytes as read, for its checksum.
        val header = ByteArrayBuilder(64)
        fun u8(): Int {
            val b = input.read()
            if (b < 0) throw ArchiveFormatException("lzop: truncated", input.streamPosition)
            header.append(b.toByte())
            return b
        }
        fun u16(): Int = (u8() shl 8) or u8()
        fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()

        val version = u16()
        u16() // library version
        if (version >= 0x0940) {
            val needed = u16()
            if (needed > 0x1040) throw ArchiveUnsupportedException("lzop: version ${needed.toString(16)} is needed to extract", input.streamPosition - 2)
        }
        val method = u8()
        if (method !in 1..3) throw ArchiveUnsupportedException("lzop: method $method is not LZO1X", input.streamPosition - 1)
        if (version >= 0x0940) u8() // level
        val flags = u32().toInt()
        if (flags and F_H_FILTER != 0) throw ArchiveUnsupportedException("lzop: filters are not supported", input.streamPosition - 4)
        if (flags and F_MULTIPART != 0) throw ArchiveUnsupportedException("lzop: multi-part files are not supported", input.streamPosition - 4)
        u32() // mode
        u32() // modification time, low
        if (version >= 0x0940) u32() // modification time, high
        repeat(u8()) { u8() } // name
        val headerBytes = header.toByteArray()
        val headerSum = checksum(flags and F_H_CRC32 != 0, headerBytes, 0, headerBytes.size)
        if (u32() != headerSum) throw ArchiveFormatException("lzop: header checksum mismatch", input.streamPosition - 4)
        if (flags and F_H_EXTRA_FIELD != 0) {
            var skip = u32() + 4
            while (skip > 0) {
                if (!input.ensure(1)) throw ArchiveFormatException("lzop: extra field passes the end", input.streamPosition)
                val n = minOf(skip, input.available.toLong()).toInt()
                input.position += n
                skip -= n
            }
        }

        var total = 0L
        while (true) {
            val blockStart = input.streamPosition
            val size = u32()
            if (size == 0L) break
            if (size > MAX_BLOCK) throw ArchiveFormatException("lzop: block of $size bytes is larger than 64 MiB", blockStart)
            val packed = u32()
            if (packed > size) throw ArchiveFormatException("lzop: compressed block is larger than its data", blockStart + 4)
            // The compressed block and its output are held at once.
            limits.checkDecoderMemory(size + packed, "lzop: a $size B block")
            val dataAdler = if (flags and F_ADLER32_D != 0) u32() else null
            val dataCrc = if (flags and F_CRC32_D != 0) u32() else null
            val isCompressed = packed < size
            val packedAdler = if (isCompressed && flags and F_ADLER32_C != 0) u32() else null
            val packedCrc = if (isCompressed && flags and F_CRC32_C != 0) u32() else null
            val from = input.streamPosition
            // Read in pieces, so a block that claims more than the input holds allocates only what arrives.
            val data = ByteArrayBuilder(minOf(packed, 1L shl 20).toInt())
            while (data.size < packed) {
                if (!input.ensure(1)) throw ArchiveFormatException("lzop: truncated", input.streamPosition)
                val n = minOf(packed - data.size, input.available.toLong()).toInt()
                data.append(input.buffer, input.position, n)
                input.position += n
            }
            val bytes = data.takeByteArray()
            limits.checkOutputSize(total + size)
            checkRatio(total + size)
            if (packedAdler != null && packedAdler != checksum(false, bytes, 0, bytes.size)) throw ArchiveFormatException("lzop: compressed block Adler-32 mismatch", from)
            if (packedCrc != null && packedCrc != checksum(true, bytes, 0, bytes.size)) throw ArchiveFormatException("lzop: compressed block CRC-32 mismatch", from)
            val block = if (isCompressed) Lzo1x.decode(bytes, 0, bytes.size, size.toInt()) else bytes
            if (block.size.toLong() != size) throw ArchiveFormatException("lzop: block decodes to ${block.size} bytes, not $size", from)
            if (dataAdler != null && dataAdler != checksum(false, block, 0, block.size)) throw ArchiveFormatException("lzop: block Adler-32 mismatch", from)
            if (dataCrc != null && dataCrc != checksum(true, block, 0, block.size)) throw ArchiveFormatException("lzop: block CRC-32 mismatch", from)
            sink.write(block, 0, block.size)
            total += size
            yield(Unit)
        }
        if (!member && !input.atEnd()) throw ArchiveFormatException("lzop: bytes follow the end", input.streamPosition)
        return total
    }

    public fun compress(data: ByteArray): ByteArray = compress(data, DEFAULT_LEVEL)

    /**
     * Compress at lzop's [level], 1 to 9: LZO1X-1(15) at 1, LZO1X-1 at 2 to 6 and LZO1X-999 at 7
     * to 9, the header naming the method and level as lzop does.
     */
    public fun compress(data: ByteArray, level: Int): ByteArray {
        require(level in 1..9) { "lzop levels are 1 to 9, not $level" }
        val out = ByteArrayBuilder(maxOf(64, data.size / 2 + 64))
        header(out, level)
        var at = 0
        while (at < data.size) {
            val end = minOf(at + BLOCK, data.size)
            block(data.copyOfRange(at, end), out, level)
            at = end
        }
        u32(out, 0)
        return out.takeByteArray()
    }

    private fun u16(out: ByteArrayBuilder, v: Int) { out.append((v ushr 8).toByte()); out.append(v.toByte()) }
    private fun u32(out: ByteArrayBuilder, v: Long) { u16(out, (v ushr 16).toInt() and 0xFFFF); u16(out, v.toInt() and 0xFFFF) }

    /** The level the plain [compress] writes: LZO1X-1, which levels 2 to 6 share. */
    internal const val DEFAULT_LEVEL = 5

    private fun header(out: ByteArrayBuilder, level: Int) {
        out.append(MAGIC)
        val headerStart = out.size
        u16(out, 0x1040) // lzop version
        u16(out, 0x20A0) // LZO library version
        u16(out, 0x0940) // version needed to extract
        out.append(if (level == 1) 2 else if (level <= 6) 1 else 3) // LZO1X-1(15), LZO1X-1 or LZO1X-999
        out.append(level.toByte())
        u32(out, (F_ADLER32_D or F_OS_UNIX).toLong())
        u32(out, 0x81A4) // mode 0100644
        u32(out, 0); u32(out, 0) // modification time
        out.append(0) // no name
        val header = out.toByteArray()
        u32(out, checksum(false, header, headerStart, header.size))
    }

    private fun block(block: ByteArray, out: ByteArrayBuilder, level: Int) {
        val packed = Lzo1xLevels.compress(block, level)
        u32(out, block.size.toLong())
        val stored = packed.size >= block.size
        u32(out, if (stored) block.size.toLong() else packed.size.toLong())
        u32(out, checksum(false, block, 0, block.size))
        out.append(if (stored) block else packed)
    }

    /** Streaming [compress]: the same bytes, a 256 KiB block at a time; flushing ends a block early. */
    public class Session(private val sink: ByteSink, private val level: Int) : io.github.yuroyami.archivekodec.codec.EncoderSession {
        /** At the plain [compress]'s level. */
        public constructor(sink: ByteSink) : this(sink, DEFAULT_LEVEL)

        private val pending = ByteArray(BLOCK)
        private var size = 0
        private var finished = false

        init {
            require(level in 1..9) { "lzop levels are 1 to 9, not $level" }
            write(ByteArrayBuilder(64).also { header(it, level) })
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(!finished) { "the session is finished" }
            require(offset >= 0 && length >= 0 && offset <= bytes.size && length <= bytes.size - offset) { "invalid slice" }
            var at = offset
            val end = offset + length
            while (at < end) {
                val n = minOf(end - at, pending.size - size)
                bytes.copyInto(pending, size, at, at + n)
                size += n
                at += n
                if (size == pending.size) emit()
            }
        }

        override fun flush() {
            check(!finished) { "the session is finished" }
            emit()
        }

        /** Blocks never refer to each other, so this is [flush]. */
        override fun fullFlush(): Unit = flush()

        override fun finish() {
            if (finished) return
            finished = true
            emit()
            write(ByteArrayBuilder(16).also { u32(it, 0) })
        }

        private fun emit() {
            if (size == 0) return
            val out = ByteArrayBuilder(size / 2 + 64)
            block(pending.copyOf(size), out, level)
            write(out)
            size = 0
        }

        private fun write(out: ByteArrayBuilder) {
            val bytes = out.takeByteArray()
            sink.write(bytes, 0, bytes.size)
        }
    }

    private fun checksum(crc: Boolean, bytes: ByteArray, from: Int, to: Int): Long =
        if (crc) Crc32().apply { update(bytes, from, to - from) }.value() else Adler32().apply { update(bytes, from, to - from) }.value()
}
