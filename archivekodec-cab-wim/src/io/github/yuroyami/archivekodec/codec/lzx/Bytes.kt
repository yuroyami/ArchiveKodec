package io.github.yuroyami.archivekodec.codec.lzx

/** A growing byte array that also takes writes behind its end, for encoders that reserve words ahead. */
internal class Bytes(capacity: Int = 256) {
    private var data = ByteArray(maxOf(16, capacity))
    var size: Int = 0
        private set

    fun append(b: Int) {
        if (size == data.size) data = data.copyOf(grow(1))
        data[size++] = b.toByte()
    }

    fun append(bytes: ByteArray, from: Int = 0, length: Int = bytes.size) {
        if (size + length > data.size) data = data.copyOf(grow(length))
        bytes.copyInto(data, size, from, from + length)
        size += length
    }

    operator fun set(at: Int, b: Byte) {
        data[at] = b
    }

    private fun grow(extra: Int): Int {
        val needed = size.toLong() + extra
        if (needed > Int.MAX_VALUE - 8) {
            throw io.github.yuroyami.archivekodec.base.ArchiveSizeException("compressed output above ${Int.MAX_VALUE - 8} bytes cannot fit in one ByteArray")
        }
        return maxOf(needed, minOf(Int.MAX_VALUE - 8L, data.size * 2L)).toInt()
    }

    /** A copy of the bytes, after which this buffer is empty and reusable. */
    fun takeCopy(): ByteArray = data.copyOf(size).also { size = 0 }

    fun takeByteArray(): ByteArray = if (size == data.size) data else data.copyOf(size)

    /** Write the bytes to [sink] and empty this buffer. */
    fun drainTo(sink: io.github.yuroyami.archivekodec.codec.ByteSink) {
        if (size > 0) sink.write(data, 0, size)
        size = 0
    }
}
