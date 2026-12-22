package io.github.yuroyami.archivekodec.codec.snappy

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32c
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.le32
import io.github.yuroyami.archivekodec.util.leBytes
import io.github.yuroyami.archivekodec.util.readI32Le
import io.github.yuroyami.archivekodec.util.readUIntLe

/** Standard Snappy framing: independent 64 KiB chunks with masked CRC-32C. */
@ArchiveKodecSpi public object SnappyFraming {
    private const val MAX_CHUNK_OUTPUT = 65536
    /** The checksum and the longest compressed form of a full chunk: 32 + n + n / 6 bytes. */
    private const val MAX_PAYLOAD = 4 + 32 + MAX_CHUNK_OUTPUT + MAX_CHUNK_OUTPUT / 6
    private val identifier = byteArrayOf(-1, 6, 0, 0, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59)

    public fun hasIdentifier(data: ByteArray, offset: Int = 0): Boolean {
        if (offset < 0 || offset > data.size || data.size - offset < identifier.size) return false
        return identifier.indices.all { data[offset + it] == identifier[it] }
    }

    internal fun decompress(src: ByteArray, limits: ArchiveLimits): ByteArray {
        if (!hasIdentifier(src)) throw ArchiveFormatException("snappy frame: missing stream identifier", 0)
        val maximum = minOf(limits.maxUncompressedBytes, Int.MAX_VALUE.toLong()).toInt()
        val out = ByteArrayBuilder(minOf(src.size, MAX_CHUNK_OUTPUT), maximum)
        fun checkSize(size: Long, offset: Int) {
            if (size > MAX_CHUNK_OUTPUT) {
                throw ArchiveFormatException("snappy frame: chunk output exceeds 65536 bytes", offset.toLong())
            }
            val total = out.size.toLong() + size
            limits.checkOutputSize(total)
            limits.checkRatio(src.size.toLong(), total)
            if (total > Int.MAX_VALUE) {
                throw DecompressionBombException("snappy frame: output exceeds ByteArray maximum ${Int.MAX_VALUE}")
            }
        }
        var position = 0
        while (position < src.size) {
            val header = position
            if (src.size - position < 4) {
                throw ArchiveFormatException("snappy frame: truncated chunk header", header.toLong())
            }
            val type = src[position].toInt() and 0xff
            val length = readUIntLe(src, position + 1, 3).toInt()
            position += 4
            if (length > src.size - position) {
                throw ArchiveFormatException("snappy frame: truncated chunk payload", position.toLong())
            }
            val end = position + length
            when (type) {
                0xff -> if (length != 6 || !hasIdentifier(src, header)) {
                    throw ArchiveFormatException("snappy frame: invalid stream identifier", header.toLong())
                }
                0, 1 -> {
                    if (length < 4) {
                        throw ArchiveFormatException("snappy frame: missing chunk checksum", position.toLong())
                    }
                    val expected = readI32Le(src, position)
                    val payload = position + 4
                    if (type == 0) {
                        val decoded = Snappy.decompressBlock(src, payload, end) { checkSize(it, payload) }
                        verifyChecksum(expected, decoded, 0, decoded.size, position)
                        out.append(decoded)
                    } else {
                        checkSize((length - 4).toLong(), payload)
                        verifyChecksum(expected, src, payload, length - 4, position)
                        out.append(src, payload, length - 4)
                    }
                }
                in 2..0x7f -> throw ArchiveUnsupportedException(
                    "snappy frame: reserved unskippable chunk type $type", header.toLong(),
                )
                // 0x80..0xfe are skippable, including padding; do not inspect their bytes.
            }
            position = end
        }
        return out.toByteArray()
    }

    internal fun compress(data: ByteArray): ByteArray {
        val out = ByteArrayBuilder(minOf(data.size, MAX_CHUNK_OUTPUT) + identifier.size)
        out.append(identifier)
        var position = 0
        while (position < data.size) {
            val length = minOf(data.size - position, MAX_CHUNK_OUTPUT)
            chunk(data.copyOfRange(position, position + length), out)
            position += length
        }
        return out.toByteArray()
    }

    /** One compressed chunk, or a stored one when compressing does not shrink it. */
    private fun chunk(chunk: ByteArray, out: ByteArrayBuilder) {
        val compressed = Snappy.compress(chunk)
        val stored = compressed.size >= chunk.size
        val payload = if (stored) chunk else compressed
        out.append((if (stored) 1 else 0).toByte())
        out.leBytes((payload.size + 4).toLong(), 3)
        out.le32(maskedChecksum(chunk, 0, chunk.size).toLong())
        out.append(payload)
    }

    /**
     * Decode the framed stream read from [input] to [sink] a chunk at a time and return the byte
     * count. Memory is one chunk; skippable chunks are read past in pieces.
     */
    internal fun decompress(
        input: io.github.yuroyami.archivekodec.codec.SourceBuffer, sink: io.github.yuroyami.archivekodec.codec.ByteSink, limits: ArchiveLimits,
    ): Long {
        val start = input.streamPosition
        val first = ByteArray(identifier.size)
        if (!input.ensure(identifier.size)) throw ArchiveFormatException("snappy frame: missing stream identifier", 0)
        input.readFully(first, 0, first.size, "snappy frame identifier")
        if (!hasIdentifier(first)) throw ArchiveFormatException("snappy frame: missing stream identifier", 0)
        val header = ByteArray(4)
        var payload = ByteArray(MAX_PAYLOAD)
        var total = 0L
        while (!input.atEnd()) {
            val at = input.streamPosition
            input.readFully(header, 0, 4, "snappy frame chunk header")
            val type = header[0].toInt() and 0xff
            val length = readUIntLe(header, 1, 3).toInt()
            when (type) {
                0xff -> {
                    if (length != 6) throw ArchiveFormatException("snappy frame: invalid stream identifier", at)
                    input.readFully(payload, 0, 6, "snappy frame identifier")
                    for (i in 0 until 6) if (payload[i] != identifier[4 + i]) throw ArchiveFormatException("snappy frame: invalid stream identifier", at)
                }
                0, 1 -> {
                    if (length < 4) throw ArchiveFormatException("snappy frame: missing chunk checksum", at + 4)
                    if (type == 1 && length > MAX_CHUNK_OUTPUT + 4) {
                        throw ArchiveFormatException("snappy frame: chunk output exceeds 65536 bytes", at + 8)
                    }
                    if (length > payload.size) {
                        // The format bounds only a chunk's output: a compressed chunk may be longer
                        // than any encoder writes, as the array decoder also accepts.
                        if (length > limits.maxDecoderMemory) {
                            throw io.github.yuroyami.archivekodec.security.DecompressionBombException(
                                "snappy frame: a $length B chunk exceeds the decoder memory limit ${limits.maxDecoderMemory} B",
                            )
                        }
                        payload = ByteArray(length)
                    }
                    input.readFully(payload, 0, length, "snappy frame chunk payload")
                    val expected = readI32Le(payload, 0)
                    val data: ByteArray
                    val size: Int
                    if (type == 0) {
                        data = Snappy.decompressBlock(payload, 4, length) {
                            if (it > MAX_CHUNK_OUTPUT) throw ArchiveFormatException("snappy frame: chunk output exceeds 65536 bytes", at + 8)
                        }
                        size = data.size
                        verifyChecksum(expected, data, 0, size, (at + 4).toInt())
                        limits.checkOutputSize(total + size)
                        limits.checkStreamRatio(input.streamPosition - start, total + size)
                        sink.write(data, 0, size)
                    } else {
                        size = length - 4
                        verifyChecksum(expected, payload, 4, size, (at + 4).toInt())
                        limits.checkOutputSize(total + size)
                        limits.checkStreamRatio(input.streamPosition - start, total + size)
                        sink.write(payload, 4, size)
                    }
                    total += size
                }
                in 2..0x7f -> throw ArchiveUnsupportedException("snappy frame: reserved unskippable chunk type $type", at)
                else -> {
                    // Skippable, including padding: read past without looking.
                    var left = length
                    while (left > 0) {
                        val n = minOf(left, payload.size)
                        input.readFully(payload, 0, n, "snappy frame skippable chunk")
                        left -= n
                    }
                }
            }
        }
        return total
    }

    /** Streaming [compress]: the same bytes, a 64 KiB chunk at a time; flushing ends a chunk early. */
    internal class Session(private val sink: io.github.yuroyami.archivekodec.codec.ByteSink) : io.github.yuroyami.archivekodec.codec.EncoderSession {
        private val pending = ByteArray(MAX_CHUNK_OUTPUT)
        private var size = 0
        private var finished = false

        init {
            sink.write(identifier, 0, identifier.size)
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
        }

        private fun emit() {
            if (size == 0) return
            val out = ByteArrayBuilder(size + 64)
            chunk(pending.copyOf(size), out)
            val bytes = out.toByteArray()
            sink.write(bytes, 0, bytes.size)
            size = 0
        }
    }

    private fun maskedChecksum(data: ByteArray, offset: Int, length: Int): Int {
        val crc = Crc32c().apply { update(data, offset, length) }.value().toInt()
        return ((crc ushr 15) or (crc shl 17)) + 0xa282ead8.toInt()
    }

    private fun verifyChecksum(expected: Int, data: ByteArray, offset: Int, length: Int, sourceOffset: Int) {
        if (expected != maskedChecksum(data, offset, length)) {
            throw ArchiveFormatException("snappy frame: CRC-32C mismatch", sourceOffset.toLong())
        }
    }
}
