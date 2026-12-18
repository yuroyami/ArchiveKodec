package io.github.yuroyami.archivekodec.codec.zstd

import io.github.yuroyami.archivekodec.codec.StreamPart
import io.github.yuroyami.archivekodec.util.readI64Le
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le

/** Where the frames of a zstd stream lie, from their headers and block headers alone (RFC 8878, 3.1). */
internal object ZstdFrames {
    private const val MAGIC = 0xFD2FB528L
    private const val SKIPPABLE_MASK = 0xFFFFFFF0L
    private const val SKIPPABLE = 0x184D2A50L

    /**
     * The frames of [data] in order, each with the content size its header declares; skippable
     * frames, which decode to nothing, are left out. Null when a frame does not declare its size
     * or its layout does not hold, so the whole stream is decoded as usual.
     */
    fun parts(data: ByteArray): List<StreamPart>? {
        val parts = ArrayList<StreamPart>()
        var at = 0
        while (at < data.size) {
            if (data.size - at < 8) return null
            val magic = readU32Le(data, at)
            if (magic and SKIPPABLE_MASK == SKIPPABLE) {
                val end = at + 8L + readU32Le(data, at + 4)
                if (end > data.size) return null
                at = end.toInt()
                continue
            }
            if (magic != MAGIC) return null
            val start = at
            var p = at + 4
            val descriptor = data[p++].toInt() and 0xFF
            if (descriptor and 0x08 != 0) return null // reserved bit
            val sizeFlag = descriptor ushr 6
            val singleSegment = descriptor and 0x20 != 0
            val hasChecksum = descriptor and 0x04 != 0
            val dictionaryBytes = intArrayOf(0, 1, 2, 4)[descriptor and 3]
            val sizeBytes = when (sizeFlag) { 0 -> if (singleSegment) 1 else 0; 1 -> 2; 2 -> 4; else -> 8 }
            if (sizeBytes == 0) return null // the content size is not declared
            if (!singleSegment) p++
            p += dictionaryBytes
            if (data.size - p < sizeBytes) return null
            val contentSize = when (sizeBytes) {
                1 -> (data[p].toInt() and 0xFF).toLong()
                2 -> readU16Le(data, p) + 256L
                4 -> readU32Le(data, p)
                else -> readI64Le(data, p).also { if (it < 0) return null }
            }
            p += sizeBytes
            while (true) {
                if (data.size - p < 3) return null
                val header = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8) or ((data[p + 2].toInt() and 0xFF) shl 16)
                p += 3
                val body = when ((header ushr 1) and 3) {
                    0, 2 -> header ushr 3 // raw and compressed: the size is the block's
                    1 -> 1 // RLE: one byte repeated
                    else -> return null // reserved
                }
                if (data.size - p < body) return null
                p += body
                if (header and 1 != 0) break
            }
            if (hasChecksum) {
                if (data.size - p < 4) return null
                p += 4
            }
            parts += StreamPart(start, p, contentSize)
            at = p
        }
        return parts
    }
}
