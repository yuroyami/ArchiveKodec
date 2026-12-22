package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi

/** Decoded blocks by [K], the last ones used, up to [budget] bytes together; the newest is always kept. */
@ArchiveKodecSpi public class BlockCache<K>(private val budget: Long) {
    // In order of use, the oldest first.
    private val blocks = LinkedHashMap<K, ByteArray>()
    private var held = 0L

    public operator fun get(key: K): ByteArray? {
        val block = blocks.remove(key) ?: return null
        blocks[key] = block
        return block
    }

    public operator fun set(key: K, block: ByteArray) {
        blocks.remove(key)?.let { held -= it.size }
        blocks[key] = block
        held += block.size
        while (held > budget && blocks.size > 1) {
            val oldest = blocks.keys.first()
            held -= blocks.remove(oldest)!!.size
        }
    }

    /** Drop old blocks until [size] more bytes fit, before a block of that size is decoded. */
    public fun reserve(size: Long) {
        while (blocks.isNotEmpty() && held + size > budget) {
            val oldest = blocks.keys.first()
            held -= blocks.remove(oldest)!!.size
        }
    }

    public fun clear() {
        blocks.clear()
        held = 0
    }
}
