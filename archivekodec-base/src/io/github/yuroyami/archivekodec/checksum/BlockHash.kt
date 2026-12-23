package io.github.yuroyami.archivekodec.checksum

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** What [Sha1] and [Sha256] share: 64-byte blocks, 32-bit words and a big-endian length at the end. */
@ArchiveKodecSpi public abstract class BlockHash internal constructor(initial: IntArray, private val digestSize: Int, words: Int) {
    private val initial = initial.copyOf()
    protected val h: IntArray = initial.copyOf()
    protected val w: IntArray = IntArray(words)
    private val block = ByteArray(64)
    private var blockSize = 0
    private var total = 0L

    /** Fill `w[0, 16)` is done; expand it and mix the block into [h]. */
    protected abstract fun compress()

    private fun compress(source: ByteArray, at: Int) {
        for (t in 0 until 16) {
            val o = at + 4 * t
            w[t] = (source[o].toInt() shl 24) or (source[o + 1].toInt() and 0xFF shl 16) or
                (source[o + 2].toInt() and 0xFF shl 8) or (source[o + 3].toInt() and 0xFF)
        }
        compress()
    }

    public fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        val end = checkedChecksumEnd(data.size, offset, length)
        var i = offset
        total += length
        if (blockSize > 0) {
            val n = minOf(64 - blockSize, end - i)
            data.copyInto(block, blockSize, i, i + n)
            blockSize += n
            i += n
            if (blockSize < 64) return
            compress(block, 0)
            blockSize = 0
        }
        // Whole blocks are hashed where they are, without a copy.
        while (end - i >= 64) {
            compress(data, i)
            i += 64
        }
        data.copyInto(block, 0, i, end)
        blockSize = end - i
    }

    /** Pad in place and write the hash to [out] at [offset]. Call [reset] or [restore] before the next message. */
    public fun digestInto(out: ByteArray, offset: Int) {
        checkedChecksumEnd(out.size, offset, digestSize)
        val bits = total * 8
        block[blockSize++] = 0x80.toByte()
        if (blockSize > 56) {
            block.fill(0, blockSize, 64)
            compress(block, 0)
            blockSize = 0
        }
        block.fill(0, blockSize, 56)
        for (i in 0 until 8) block[56 + i] = (bits ushr (56 - 8 * i)).toByte()
        compress(block, 0)
        for (i in 0 until digestSize) out[offset + i] = (h[i ushr 2] ushr (24 - 8 * (i and 3))).toByte()
    }

    /** Pad in place and return the hash. The object is spent until [reset]. */
    public fun digest(): ByteArray = ByteArray(digestSize).also { digestInto(it, 0) }

    /** Start a new message. */
    public fun reset(): Unit = restore(initial, 0)

    /** The chaining state. It means something only after a whole number of 64-byte blocks. */
    public fun state(): IntArray = h.copyOf()

    /** Continue from [state], which the first [length] bytes of a message left, a multiple of 64. */
    public fun restore(state: IntArray, length: Long) {
        state.copyInto(h)
        blockSize = 0
        total = length
    }

    /** Wipe everything the message left behind. */
    public fun clear() {
        block.fill(0)
        w.fill(0)
        reset()
    }
}
