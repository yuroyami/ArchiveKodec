package io.github.yuroyami.archivekodec.codec.deflate

import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * CAB's MSZIP method: one DEFLATE stream per data block, after a `CK` signature, with the
 * history carried from block to block. The CAB reader checks the signatures, block sizes and
 * offsets; this holds the shared history and the output.
 */
@InternalArchiveKodecApi public class Mszip(limits: ArchiveLimits, packed: Int, sizeHint: Long) {
    private val output = Inflate.Output(limits, packed, sizeHint = sizeHint)

    /** The bytes decoded so far. */
    public val size: Int get() = output.size

    /**
     * Inflate the stream in `block[from, block.size)` and return where it ended.
     * @throws InflateException with an offset relative to [block].
     */
    public fun block(block: ByteArray, from: Int): Int = Inflate.inflateInto(block, from, block.size, output, keepHistory = true)

    /** The output, which this decoder no longer holds. */
    public fun take(): ByteArray = output.takeByteArray()

    /** The encoder of MSZIP data blocks. */
    public companion object {
        /**
         * One MSZIP data block: `CK`, then [block] (at most 32 KiB) as a final DEFLATE stream whose
         * matches may reach into [previous], the folder's block before it, as Microsoft's encoder
         * writes it. Every Huffman code has at least two symbols, since Microsoft's decoder and
         * libmspack (cabextract) refuse a code of one. [options] give the level (0 to 9) and
         * strategy; their window must be 32 KiB and their dictionary unset.
         * @throws IllegalArgumentException for a level above 9, Zopfli iterations, another window or a dictionary.
         */
        @Throws(IllegalArgumentException::class)
        public fun encodeBlock(block: ByteArray, previous: ByteArray?, options: DeflateOptions): ByteArray {
            require(block.size <= 32768) { "an MSZIP block holds at most 32768 bytes, not ${block.size}" }
            require(options.level <= 9 && options.iterations == 0) { "MSZIP blocks take DEFLATE levels 0 to 9, not ${options.level}" }
            require(options.windowBits == 15 && options.dictionaryBytes == null) { "MSZIP blocks need a 32 KiB window and take no dictionary" }
            val primed = if (previous == null) options else options.copy { dictionary = previous }
            val packed = deflateComplete(block, primed)
            return ByteArray(2 + packed.size).also { it[0] = 0x43; it[1] = 0x4B; packed.copyInto(it, 2) }
        }
    }
}
