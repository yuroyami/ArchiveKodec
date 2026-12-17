package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * A test-only writer of UDIF disk images (`.dmg`), laid out as `hdiutil` writes them: each
 * partition cut into chunks of [chunkSectors] sectors, all-zero chunks as zero fill and the rest
 * encoded by [encode] (which picks the chunk type), a `mish` block per partition with its CRC-32,
 * the XML property list after the data fork, and the `koly` trailer with the data fork's CRC-32.
 * `7z x` and `dmg2img` read what it writes.
 */
@OptIn(ExperimentalEncodingApi::class)
internal class UdifWriter(
    private val chunkSectors: Int = 2048,
    /** Encode one chunk: return its type and bytes, or null to store it raw. */
    private val encode: (index: Int, data: ByteArray) -> Pair<Long, ByteArray>?,
) {
    private val partitions = ArrayList<Pair<String, ByteArray>>()

    fun partition(name: String, data: ByteArray) {
        require(data.size % 512 == 0)
        partitions += name to data
    }

    private fun be32(out: ByteArray, at: Int, v: Long) {
        out[at] = (v ushr 24).toByte(); out[at + 1] = (v ushr 16).toByte(); out[at + 2] = (v ushr 8).toByte(); out[at + 3] = v.toByte()
    }

    private fun be64(out: ByteArray, at: Int, v: Long) { be32(out, at, v ushr 32); be32(out, at + 4, v) }

    fun build(): ByteArray {
        val fork = ByteArrayBuilder()
        val blocks = ArrayList<Triple<String, ByteArray, Long>>()
        var firstSector = 0L
        var chunkIndex = 0
        for ((p, part) in partitions.withIndex()) {
            val (name, data) = part
            val sectors = data.size / 512L
            val chunks = ArrayList<LongArray>()
            var s = 0L
            while (s < sectors) {
                val n = minOf(chunkSectors.toLong(), sectors - s)
                val bytes = data.copyOfRange((s * 512).toInt(), ((s + n) * 512).toInt())
                if (bytes.all { it == 0.toByte() }) {
                    chunks += longArrayOf(2, s, n, fork.size.toLong(), 0)
                } else {
                    val encoded = encode(chunkIndex++, bytes)
                    val (type, packed) = encoded ?: (1L to bytes)
                    chunks += longArrayOf(type, s, n, fork.size.toLong(), packed.size.toLong())
                    fork.append(packed)
                }
                s += n
            }
            chunks += longArrayOf(0xFFFFFFFFL, sectors, 0, fork.size.toLong(), 0)
            val mish = ByteArray(204 + 40 * chunks.size)
            "mish".encodeToByteArray().copyInto(mish)
            be32(mish, 4, 1)
            be64(mish, 8, firstSector)
            be64(mish, 16, sectors)
            be64(mish, 24, 0)
            be32(mish, 32, 0x208)
            be32(mish, 36, p.toLong())
            val crc = Crc32.of(data)
            be32(mish, 64, 2)
            be32(mish, 68, 32)
            be32(mish, 72, crc)
            be32(mish, 200, chunks.size.toLong())
            for ((i, c) in chunks.withIndex()) {
                val at = 204 + 40 * i
                be32(mish, at, c[0])
                be64(mish, at + 8, c[1])
                be64(mish, at + 16, c[2])
                be64(mish, at + 24, c[3])
                be64(mish, at + 32, c[4])
            }
            blocks += Triple(name, mish, crc)
            firstSector += sectors
        }
        val dataFork = fork.toByteArray()
        val xml = StringBuilder()
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        xml.append("<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n")
        xml.append("<plist version=\"1.0\">\n<dict>\n\t<key>resource-fork</key>\n\t<dict>\n\t\t<key>blkx</key>\n\t\t<array>\n")
        for ((i, b) in blocks.withIndex()) {
            val name = b.first.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            xml.append("\t\t\t<dict>\n\t\t\t\t<key>Attributes</key>\n\t\t\t\t<string>0x0050</string>\n")
            xml.append("\t\t\t\t<key>CFName</key>\n\t\t\t\t<string>$name</string>\n")
            xml.append("\t\t\t\t<key>Data</key>\n\t\t\t\t<data>\n")
            for (line in Base64.encode(b.second).chunked(52)) xml.append("\t\t\t\t$line\n")
            xml.append("\t\t\t\t</data>\n\t\t\t\t<key>ID</key>\n\t\t\t\t<string>${i - 1}</string>\n")
            xml.append("\t\t\t\t<key>Name</key>\n\t\t\t\t<string>$name</string>\n\t\t\t</dict>\n")
        }
        xml.append("\t\t</array>\n\t</dict>\n</dict>\n</plist>\n")
        val plist = xml.toString().encodeToByteArray()
        val koly = ByteArray(512)
        "koly".encodeToByteArray().copyInto(koly)
        be32(koly, 4, 4)
        be32(koly, 8, 512)
        be32(koly, 12, 1)
        be64(koly, 24, 0)
        be64(koly, 32, dataFork.size.toLong())
        be32(koly, 56, 1)
        be32(koly, 60, 1)
        be32(koly, 80, 2)
        be32(koly, 84, 32)
        be32(koly, 88, Crc32.of(dataFork))
        be64(koly, 216, dataFork.size.toLong())
        be64(koly, 224, plist.size.toLong())
        val master = Crc32()
        for (b in blocks) master.update(ByteArray(4).also { be32(it, 0, b.third) })
        be32(koly, 352, 2)
        be32(koly, 356, 32)
        be32(koly, 360, master.value())
        be32(koly, 488, 1)
        be64(koly, 492, firstSector)
        return dataFork + plist + koly
    }
}
