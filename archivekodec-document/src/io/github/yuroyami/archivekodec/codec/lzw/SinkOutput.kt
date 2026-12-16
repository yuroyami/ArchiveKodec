package io.github.yuroyami.archivekodec.codec.lzw

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * A streaming decoder's output, shared by the document codecs: a fixed buffer written to [sink]
 * when full, with [limits] checked before every write and the ratio measured against
 * [compressed], the input read so far.
 * A decoder writes into [bytes] from [size] after [reserve] makes room.
 */
internal class SinkOutput(
    private val sink: ByteSink, private val limits: ArchiveLimits, private val compressed: () -> Long,
    capacity: Int = 64 * 1024,
) {
    val bytes = ByteArray(capacity)
    var size = 0
    /** Bytes already written to the sink. */
    private var written = 0L

    /** All output so far. */
    val produced: Long get() = written + size

    /** Make room for [extra] bytes, at most the capacity, by writing what is buffered. */
    fun reserve(extra: Int) {
        if (size + extra > bytes.size) flush()
    }

    fun put(value: Byte) {
        if (size == bytes.size) flush()
        bytes[size++] = value
    }

    fun put(source: ByteArray, offset: Int, length: Int) {
        var at = offset
        val end = offset + length
        while (at < end) {
            if (size == bytes.size) flush()
            val n = minOf(end - at, bytes.size - size)
            source.copyInto(bytes, size, at, at + n)
            size += n
            at += n
        }
    }

    fun fill(value: Byte, count: Int) {
        var left = count
        while (left > 0) {
            if (size == bytes.size) flush()
            val n = minOf(left, bytes.size - size)
            bytes.fill(value, size, size + n)
            size += n
            left -= n
        }
    }

    fun flush() {
        if (size == 0) return
        val total = written + size
        limits.checkOutputSize(total)
        limits.checkRatio(compressed(), total)
        sink.write(bytes, 0, size)
        written = total
        size = 0
    }

    /** Write the rest and return the byte count. */
    fun finish(): Long {
        flush()
        limits.checkOutputSize(written)
        limits.checkRatio(compressed(), written)
        return written
    }
}
