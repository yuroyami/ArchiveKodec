package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.codec.deflate.Deflate

/**
 * A test-only writer of cabinet sets, laid out as Microsoft's makecab lays out a set with a
 * disk size: folders fill each cabinet's data area in turn, a folder that does not fit
 * continues as the first folder of the next cabinet, and a data block that does not fit is
 * split, its first piece expanding to nothing (an uncompressed size of 0) at the end of one
 * cabinet and the rest at the start of the next, through as many cabinets as it needs. Every
 * file of a continued folder is listed in each cabinet the folder reaches, flagged continued
 * from the previous cabinet, into the next, or both, as makecab flags them. Folders are stored
 * or MSZIP, each 32 KiB block deflated on its own.
 */
internal object CabinetSet {
    const val STORED = 0
    const val MSZIP = 1

    class Folder(val method: Int, val files: List<Pair<String, ByteArray>>)

    private class Piece(val bytes: ByteArray, val unpacked: Int)
    private class Segment(val folder: Int, val pieces: MutableList<Piece> = ArrayList())

    /**
     * The cabinets of a set holding [folders], named by [name] (1 for the first), each with at
     * most [capacity] bytes of data blocks, headers included. [checksums] stores block
     * checksums; [reserve] adds reserve areas to the header, folders and data blocks.
     */
    fun build(
        folders: List<Folder>, capacity: Int, name: (Int) -> String = { "set$it.cab" },
        checksums: Boolean = true, reserve: Boolean = false, setId: Int = 0x1234,
    ): List<Pair<String, ByteArray>> {
        val dataReserve = if (reserve) 6 else 0
        val cabinets = ArrayList<MutableList<Segment>>()
        var cabinet = ArrayList<Segment>().also { cabinets += it }
        var used = 0
        for ((index, folder) in folders.withIndex()) {
            // A folder starts in the next cabinet when this one has no room for a block's header and a byte.
            if (cabinet.isNotEmpty() && used + 8 + dataReserve >= capacity) {
                cabinet = ArrayList<Segment>().also { cabinets += it }
                used = 0
            }
            var segment = Segment(index).also { cabinet += it }
            for (block in blocks(folder)) {
                var bytes = block.bytes
                while (true) {
                    val header = 8 + dataReserve
                    if (used + header + bytes.size <= capacity) {
                        segment.pieces += Piece(bytes, block.unpacked)
                        used += header + bytes.size
                        break
                    }
                    val room = capacity - used - header
                    if (room > 0) {
                        segment.pieces += Piece(bytes.copyOfRange(0, room), 0)
                        bytes = bytes.copyOfRange(room, bytes.size)
                    }
                    cabinet = ArrayList<Segment>().also { cabinets += it }
                    segment = Segment(index).also { cabinet += it }
                    used = 0
                }
            }
        }
        return cabinets.mapIndexed { k, segments ->
            name(k + 1) to cabinet(k, cabinets.size, segments, folders, name, checksums, reserve, setId,
                continuedFrom = k > 0 && cabinets[k - 1].last().folder == segments.first().folder,
                continuedTo = k < cabinets.size - 1 && cabinets[k + 1].first().folder == segments.last().folder)
        }
    }

    private fun blocks(folder: Folder): List<Piece> {
        val all = ByteArray(folder.files.sumOf { it.second.size })
        var at = 0
        for ((_, bytes) in folder.files) { bytes.copyInto(all, at); at += bytes.size }
        return (0 until all.size step 32768).map { from ->
            val chunk = all.copyOfRange(from, minOf(all.size, from + 32768))
            Piece(if (folder.method == STORED) chunk else byteArrayOf(0x43, 0x4B) + Deflate.encode(chunk), chunk.size)
        }
    }

    private fun cabinet(
        k: Int, count: Int, segments: List<Segment>, folders: List<Folder>, name: (Int) -> String,
        checksums: Boolean, reserve: Boolean, setId: Int, continuedFrom: Boolean, continuedTo: Boolean,
    ): ByteArray {
        val out = ArrayList<Byte>()
        fun u8(v: Int) { out.add(v.toByte()) }
        fun u16(v: Int) { u8(v); u8(v ushr 8) }
        fun u32(v: Long) { u16((v and 0xFFFF).toInt()); u16(((v ushr 16) and 0xFFFF).toInt()) }
        fun sz(s: String) { s.encodeToByteArray().forEach { out.add(it) }; u8(0) }
        fun setU32(at: Int, v: Long) { for (i in 0 until 4) out[at + i] = (v ushr (8 * i)).toByte() }

        val headerReserve = if (reserve) 20 else 0
        val folderReserve = if (reserve) 4 else 0
        val dataReserve = if (reserve) 6 else 0
        // Files: every file of each folder segment, flagged when its folder continues.
        class Listed(val name: String, val size: Int, val offset: Int, val index: Int)
        val listed = ArrayList<Listed>()
        for ((j, segment) in segments.withIndex()) {
            val from = j == 0 && continuedFrom
            val to = j == segments.size - 1 && continuedTo
            val index = when {
                from && to -> 0xFFFF
                from -> 0xFFFD
                to -> 0xFFFE
                else -> j
            }
            var offset = 0
            for ((fileName, bytes) in folders[segment.folder].files) {
                listed += Listed(fileName, bytes.size, offset, index)
                offset += bytes.size
            }
        }
        var flags = 0
        if (k > 0) flags = flags or 1
        if (k < count - 1) flags = flags or 2
        if (reserve) flags = flags or 4

        "MSCF".forEach { u8(it.code) }
        u32(0); u32(0); u32(0); u32(0); u32(0)
        u8(3); u8(1); u16(segments.size); u16(listed.size); u16(flags); u16(setId); u16(k)
        if (reserve) { u16(headerReserve); u8(folderReserve); u8(dataReserve); repeat(headerReserve) { u8(0x5A) } }
        if (k > 0) { sz(name(k)); sz("Disk $k") }
        if (k < count - 1) { sz(name(k + 2)); sz("Disk ${k + 2}") }
        val folderRecords = out.size
        for (segment in segments) { u32(0); u16(segment.pieces.size); u16(folders[segment.folder].method); repeat(folderReserve) { u8(0x46) } }
        setU32(16, out.size.toLong())
        for (file in listed) {
            u32(file.size.toLong()); u32(file.offset.toLong()); u16(file.index); u16(0x5821); u16(0x6000); u16(0x20)
            sz(file.name)
        }
        for ((j, segment) in segments.withIndex()) {
            setU32(folderRecords + j * (8 + folderReserve), out.size.toLong())
            for (piece in segment.pieces) {
                val sizes = piece.bytes.size.toLong() or (piece.unpacked.toLong() shl 16)
                u32(if (checksums) (checksum(piece.bytes) xor sizes) and 0xFFFFFFFFL else 0L)
                u16(piece.bytes.size); u16(piece.unpacked)
                repeat(dataReserve) { u8(0x44) }
                piece.bytes.forEach { out.add(it) }
            }
        }
        setU32(8, out.size.toLong())
        return out.toByteArray()
    }

    /** The cabinet checksum: little-endian words XORed, a final partial word taken most significant byte first. */
    private fun checksum(data: ByteArray): Long {
        var sum = 0
        val words = data.size / 4
        for (w in 0 until words) {
            sum = sum xor ((data[4 * w].toInt() and 0xFF) or ((data[4 * w + 1].toInt() and 0xFF) shl 8) or
                ((data[4 * w + 2].toInt() and 0xFF) shl 16) or ((data[4 * w + 3].toInt() and 0xFF) shl 24))
        }
        var tail = 0
        var at = 4 * words
        val rest = data.size and 3
        if (rest == 3) tail = tail or ((data[at++].toInt() and 0xFF) shl 16)
        if (rest >= 2) tail = tail or ((data[at++].toInt() and 0xFF) shl 8)
        if (rest >= 1) tail = tail or (data[at].toInt() and 0xFF)
        return (sum xor tail).toLong() and 0xFFFFFFFFL
    }
}
