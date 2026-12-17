package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * Test-only encoders for the Apple formats the library only decodes: ADC (literal runs and
 * greedy matches within the chunk), LZVN made of literals only, and LZFSE's uncompressed block,
 * enough to make valid DMG chunks and `decmpfs` files without Apple's tools.
 */
internal object AppleTestCodecs {
    /** ADC: greedy matches of 4 to 67 bytes at distances up to 65 536 found through a 3-byte hash, else literal runs. */
    fun adc(data: ByteArray): ByteArray {
        val out = ByteArrayBuilder(data.size + data.size / 64 + 8)
        val heads = HashMap<Int, Int>()
        var literalStart = 0
        var i = 0
        fun flush(end: Int) {
            var p = literalStart
            while (p < end) {
                val n = minOf(128, end - p)
                out.append((0x80 or (n - 1)).toByte())
                out.append(data, p, n)
                p += n
            }
        }
        while (i < data.size) {
            var length = 0
            var distance = 0
            if (i + 4 <= data.size) {
                val h = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8) or (data[i + 2].toInt() and 0xFF)
                val candidate = heads[h]
                heads[h] = i
                if (candidate != null && i - candidate <= 65536) {
                    var n = 0
                    while (i + n < data.size && n < 67 && data[candidate + n] == data[i + n]) n++
                    if (n >= 4) { length = n; distance = i - candidate }
                }
            }
            if (length == 0) { i++; continue }
            flush(i)
            out.append((0x40 or (length - 4)).toByte())
            out.append(((distance - 1) ushr 8).toByte())
            out.append((distance - 1).toByte())
            i += length
            literalStart = i
        }
        flush(data.size)
        return out.takeByteArray()
    }

    /** LZVN of literals only (opcodes `E0 | n` and `E0 n-16`), ended by the 8-byte end-of-stream mark. */
    fun lzvnLiterals(data: ByteArray): ByteArray {
        val out = ByteArrayBuilder(data.size + data.size / 200 + 16)
        var p = 0
        while (p < data.size) {
            val n = minOf(271, data.size - p)
            if (n < 16) out.append((0xE0 or n).toByte()) else { out.append(0xE0.toByte()); out.append((n - 16).toByte()) }
            out.append(data, p, n)
            p += n
        }
        out.append(byteArrayOf(6, 0, 0, 0, 0, 0, 0, 0))
        return out.takeByteArray()
    }

    /** An LZFSE stream of one uncompressed (`bvx-`) block and the end-of-stream block. */
    fun lzfseRaw(data: ByteArray): ByteArray {
        val out = ByteArrayBuilder(data.size + 16)
        out.append("bvx-".encodeToByteArray())
        out.append(byteArrayOf(data.size.toByte(), (data.size ushr 8).toByte(), (data.size ushr 16).toByte(), (data.size ushr 24).toByte()))
        out.append(data)
        out.append("bvx$".encodeToByteArray())
        return out.takeByteArray()
    }

    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())

    /** A `com.apple.decmpfs` attribute: `fpmc`, the type and the size, little-endian, then [inline]. */
    fun decmpfs(type: Int, size: Long, inline: ByteArray = ByteArray(0)): ByteArray =
        "fpmc".encodeToByteArray() + le32(type.toLong()) + le32(size) + le32(size ushr 32) + inline

    /** A type-4 resource fork: a resource holding a table of zlib blocks, and a `cmpf` resource map. */
    fun zlibResourceFork(blocks: List<ByteArray>): ByteArray {
        val table = ByteArrayBuilder()
        table.append(le32(blocks.size.toLong()))
        var offset = 4L + 8L * blocks.size
        for (b in blocks) { table.append(le32(offset)); table.append(le32(b.size.toLong())); offset += b.size }
        for (b in blocks) table.append(b)
        val resource = table.takeByteArray()
        val dataLength = 4 + resource.size
        val map = ByteArray(0x32)
        fun be32(b: ByteArray, at: Int, v: Long) { b[at] = (v ushr 24).toByte(); b[at + 1] = (v ushr 16).toByte(); b[at + 2] = (v ushr 8).toByte(); b[at + 3] = v.toByte() }
        val header = ByteArray(16)
        be32(header, 0, 0x100); be32(header, 4, 0x100L + dataLength); be32(header, 8, dataLength.toLong()); be32(header, 12, 0x32)
        header.copyInto(map)
        map[0x18] = 0; map[0x19] = 0x1C; map[0x1A] = 0; map[0x1B] = 0x32
        map[0x1C] = 0; map[0x1D] = 0
        "cmpf".encodeToByteArray().copyInto(map, 0x1E)
        map[0x22] = 0; map[0x23] = 0; map[0x24] = 0; map[0x25] = 0x0A
        map[0x26] = 0; map[0x27] = 1; map[0x28] = 0xFF.toByte(); map[0x29] = 0xFF.toByte()
        val head = ByteArray(0x100)
        header.copyInto(head)
        val length = ByteArray(4); be32(length, 0, resource.size.toLong())
        return head + length + resource + map
    }

    /** A type-8 or type-12 resource fork: a table of block offsets, then the blocks. */
    fun offsetTableFork(blocks: List<ByteArray>): ByteArray {
        val out = ByteArrayBuilder()
        var offset = 4L * (blocks.size + 1)
        out.append(le32(offset))
        for (b in blocks) { offset += b.size; out.append(le32(offset)) }
        for (b in blocks) out.append(b)
        return out.takeByteArray()
    }
}
