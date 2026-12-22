package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.cab.CabWriteOptions
import io.github.yuroyami.archivekodec.archive.wim.WimWriteOptions
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriteOptions
import io.github.yuroyami.archivekodec.archive.iso.IsoWriteOptions
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.archive.dmg.HfsReader
import io.github.yuroyami.archivekodec.archive.dmg.HfsWriter
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.archive.wim.WimWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Loops and out-of-range references in archive structures:
 * a small archive from our writer, patched so a directory reaches itself or a record names
 * something that is not there, is rejected with [ArchiveFormatException], and quickly.
 */
class StructureLoopTest {
    private fun rejects(expected: String, list: () -> Unit) {
        val start = TimeSource.Monotonic.markNow()
        val error = assertFailsWith<ArchiveFormatException> { list() }
        assertTrue(expected in (error.message ?: ""), "expected '$expected' in '${error.message}'")
        val took = start.elapsedNow()
        assertTrue(took < 5.seconds, "rejected after $took")
    }

    private fun u16be(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
    private fun u32be(b: ByteArray, at: Int) = (0 until 4).fold(0L) { v, i -> (v shl 8) or (b[at + i].toLong() and 0xFF) }
    private fun putBe(b: ByteArray, at: Int, value: Long, count: Int) {
        repeat(count) { b[at + it] = (value ushr (8 * (count - 1 - it))).toByte() }
    }
    private fun u16le(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    private fun u32le(b: ByteArray, at: Int) = (0 until 4).fold(0L) { v, i -> v or ((b[at + i].toLong() and 0xFF) shl (8 * i)) }
    private fun u64le(b: ByteArray, at: Int) = u32le(b, at) or (u32le(b, at + 4) shl 32)

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int = 0): Int =
        (from..haystack.size - needle.size).first { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    // ---- 7z ----

    /** A 7z archive of one packed byte whose header lists one folder of [folder]'s bytes, then [padding] zeros. */
    private fun sevenZip(folder: ByteArray, padding: Int = 0): ByteArray {
        // Header, main streams, pack info (position 0, one stream of 1 byte), unpack info, one folder.
        val header = bytes(0x01, 0x04, 0x06, 0x00, 0x01, 0x09, 0x01, 0x00, 0x07, 0x0B, 0x01, 0x00) + folder + ByteArray(padding)
        val start = ByteArray(32)
        bytes(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C, 0x00, 0x04).copyInto(start)
        putLe(start, 12, 1, 8)
        putLe(start, 20, header.size.toLong(), 8)
        putLe(start, 28, Crc32.of(header), 4)
        putLe(start, 8, Crc32().apply { update(start, 12, 20) }.value(), 4)
        return start + byteArrayOf(0x55) + header
    }

    private fun sevenZipRejects(expected: String, folder: ByteArray, padding: Int = 0) =
        rejects(expected) { SevenZipReader(ByteArrayRandomAccessSource(sevenZip(folder, padding))).use { it.entries() } }

    @Test
    fun sevenZipFolderCoderAndStreamCountsAreBounded() {
        // A copy coder: flags 0x01 (simple, a one-byte id), id 00.
        val copy = bytes(0x01, 0x00)
        sevenZipRejects("folder has 0 coders", bytes(0x00))
        sevenZipRejects("folder has 65 coders", bytes(65) + copy, padding = 80)
        // One complex coder (flags 0x11) with 65 inputs and 1 output, then with 1 input and 0 outputs.
        sevenZipRejects("coder has 65 inputs and 1 outputs", bytes(0x01, 0x11, 0x00, 65, 1), padding = 80)
        sevenZipRejects("coder has 1 inputs and 0 outputs", bytes(0x01, 0x11, 0x00, 1, 0))
    }

    @Test
    fun sevenZipBindPairsMayNotShareAnOutput() {
        // Three copy coders, so two bind pairs, both feeding coder 1's output: inputs 0 and 1 from output 1.
        val folder = bytes(0x03, 0x01, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x01, 0x01, 0x01)
        sevenZipRejects("duplicate bind pair output", folder)
        // The same folder with outputs 1 and 2 bound is well formed and gets past the folder.
        val error = assertFailsWith<ArchiveFormatException> {
            SevenZipReader(ByteArrayRandomAccessSource(sevenZip(bytes(0x03, 0x01, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x01, 0x01, 0x02)))).use { it.entries() }
        }
        assertTrue("bind pair" !in (error.message ?: ""), "${error.message}")
    }

    // ---- ISO 9660 ----

    private val plainIso = IsoWriteOptions { rockRidge = false; joliet = false }

    @Test
    fun isoDirectoryThatPointsAtTheRootIsRejected() {
        val image = IsoWriter.write(listOf(EntrySpec.directory("D/"), EntrySpec.file("D/F", byteArrayOf(1))), plainIso)
        val rootLba = u32le(image, 16 * 2048 + 156 + 2)
        val root = (rootLba * 2048).toInt()
        // Records after "." and "..": find the one named D and point its extent at the root.
        var p = root
        while (!(image[p + 32].toInt() == 1 && image[p + 33] == 'D'.code.toByte())) p += image[p].toInt() and 0xFF
        putLe(image, p + 2, rootLba, 4)
        putBe(image, p + 6, rootLba, 4)
        rejects("is reached twice") { IsoReader(ByteArrayRandomAccessSource(image)).use { it.entries() } }
    }

    @Test
    fun isoDirectoriesNestAtMost255Deep() {
        fun image(depth: Int) = IsoWriter.write(
            (1..depth).map { EntrySpec.directory("A/".repeat(it)) } + EntrySpec.file("A/".repeat(depth) + "F", byteArrayOf(1)),
            plainIso,
        )
        IsoReader(ByteArrayRandomAccessSource(image(255))).use { assertEquals(256, it.entries().size) }
        // The writer refuses a tree the reader would refuse, so no image of 256 is written.
        rejects("nests more than 255 directories deep") { image(256) }
    }

    // ---- UDF ----

    private fun udfTagValid(image: ByteArray, at: Int): Boolean =
        (0 until 16).filter { it != 4 }.sumOf { image[at + it].toInt() and 0xFF } and 0xFF == image[at + 4].toInt() and 0xFF

    /** Give the descriptor tag at [at] the CRC and checksum of its current bytes. */
    private fun udfRetag(image: ByteArray, at: Int) {
        var crc = 0
        for (i in at + 16 until at + 16 + u16le(image, at + 10)) {
            crc = crc xor ((image[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
        }
        putLe(image, at + 8, (crc and 0xFFFF).toLong(), 2)
        image[at + 4] = ((0 until 16).filter { it != 4 }.sumOf { image[at + it].toInt() and 0xFF } and 0xFF).toByte()
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun udfDirectoryThatPointsAtTheRootIsRejected() {
        val image = Codecs.XZ.decompress(Base64.decode(IsoUdfZisofsTest.UDF_102), ArchiveLimits.UNBOUNDED)
        val sector = 512 // mkudffs --blocksize=512
        // The file set descriptor (tag 256) names the root's file entry.
        val fsd = (0 until image.size / sector).map { it * sector }.first { u16le(image, it) == 256 && udfTagValid(image, it) }
        val rootBlock = u32le(image, fsd + 404)
        val rootPartition = u16le(image, fsd + 408)
        // The file identifier descriptor (tag 257) of "dir": CS0 compression id 8, then the name.
        val fid = (0 until image.size - 64 step 4).first { p ->
            u16le(image, p) == 257 && udfTagValid(image, p) && image[p + 19].toInt() == 4 &&
                (38 + u16le(image, p + 36)).let { n -> image[p + n].toInt() == 8 && image.decodeToString(p + n + 1, p + n + 4) == "dir" }
        }
        // A directory held in its file entry is covered by the entry's tag too.
        val enclosing = fid - fid % sector
        val retagEnclosing = enclosing != fid && udfTagValid(image, enclosing) && enclosing + 16 + u16le(image, enclosing + 10) > fid
        putLe(image, fid + 24, rootBlock, 4)
        putLe(image, fid + 28, rootPartition.toLong(), 2)
        udfRetag(image, fid)
        if (retagEnclosing) udfRetag(image, enclosing)
        rejects("is reached twice") { IsoReader(ByteArrayRandomAccessSource(image)).use { it.entries() } }
    }

    // ---- SquashFS ----

    @Test
    fun squashfsDirectoryThatPointsAtTheRootIsRejected() {
        val image = SquashfsWriter.write(
            listOf(EntrySpec.directory("d/"), EntrySpec.file("d/f", byteArrayOf(1))),
            SquashfsWriteOptions { compressMetadata = false },
        )
        val root = u64le(image, 32)
        val directoryTable = u64le(image, 72).toInt()
        // The root's listing: a 2-byte metadata header, a 12-byte directory header, then "d"'s entry
        // (offset, inode number delta, type 1, name size 0, 'd').
        val entry = indexOf(image, bytes(0x01, 0x00, 0x00, 0x00, 'd'.code), directoryTable) - 4
        val header = entry - 12
        assertEquals(1L, u32le(image, header) + 1, "one entry under the header")
        putLe(image, header + 4, root ushr 16, 4)
        putLe(image, entry, root and 0xFFFF, 2)
        rejects("a directory is reached twice") { SquashfsReader(ByteArrayRandomAccessSource(image)).use { it.entries() } }
    }

    @Test
    fun squashfsDirectoriesNestAtMost1024Deep() {
        // The walk keeps its own stack, so the limit fails as an ArchiveFormatException, never a stack overflow.
        fun image(depth: Int) = SquashfsWriter.write(
            (1..depth).map { EntrySpec.directory("a/".repeat(it)) } + EntrySpec.file("a/".repeat(depth) + "f", byteArrayOf(1)),
        )
        SquashfsReader(ByteArrayRandomAccessSource(image(1024))).use { assertEquals(1025, it.entries().size) }
        // The image is built outside the timed refusal, which bounds the reader alone.
        val deep = image(1025)
        rejects("nest more than 1024 deep") { SquashfsReader(ByteArrayRandomAccessSource(deep)).use { it.entries() } }
    }

    // ---- CAB ----

    @Test
    fun cabFileNamingAMissingFolderIsRejected() {
        val cab = CabWriter.write(listOf(EntrySpec.file("a.txt", "hello".encodeToByteArray())), CabWriteOptions { method = CodecId.STORE })
        val files = u32le(cab, 16).toInt()
        assertEquals(1, u16le(cab, 26), "one folder")
        assertEquals(0, u16le(cab, files + 8))
        putLe(cab, files + 8, 5, 2)
        rejects("file names folder 5 of 1") { CabReader(ByteArrayRandomAccessSource(cab)).use { it.entries() } }
    }

    @Test
    fun cabFoldersDeclaringMoreDataBlocksThanTheFileHoldsAreRejected() {
        val cab = CabWriter.write(listOf(EntrySpec.file("a.txt", "hello".encodeToByteArray())), CabWriteOptions { method = CodecId.STORE })
        assertEquals(1, u16le(cab, 26), "one folder")
        putLe(cab, 36 + 4, 0xFFFF, 2) // the folder's cCFData
        rejects("data blocks") { CabReader(ByteArrayRandomAccessSource(cab)).use { it.entries() } }
    }

    // ---- WIM ----

    /** Patch the stored metadata resource of [wim] with [patch], and give the resource table its new SHA-1. */
    private fun patchWimMetadata(wim: ByteArray, patch: (ByteArray, Int) -> Unit) {
        // The resource table's header is at 48: 7-byte stored size, flags, offset, size.
        val table = u64le(wim, 48 + 8).toInt()
        val tableSize = (u64le(wim, 48) and 0xFFFFFFFFFFFFFFL).toInt()
        var e = table
        while ((wim[e + 7].toInt() and 0x02) == 0) e += 50 // FLAG_METADATA
        assertTrue(e < table + tableSize)
        val offset = u64le(wim, e + 8).toInt()
        val size = u64le(wim, e + 16).toInt()
        val metadata = wim.copyOfRange(offset, offset + size)
        patch(metadata, metadata.size)
        metadata.copyInto(wim, offset)
        Sha1.of(metadata).copyInto(wim, e + 30)
    }

    @Test
    fun wimDirectoryThatPointsAtTheRootIsRejected() {
        val wim = WimWriter.write(listOf(EntrySpec.directory("d/"), EntrySpec.file("d/f", byteArrayOf(1))), WimWriteOptions { compression = CodecId.STORE })
        patchWimMetadata(wim) { metadata, _ ->
            val root = ((u32le(metadata, 0) + 7) and 7L.inv()).toInt()
            val children = u64le(metadata, root + 16)
            // The root's first child is "d": point its subdirectory back at the root's children.
            val d = children.toInt()
            assertEquals("d", CharArray(u16le(metadata, d + 100) / 2) { u16le(metadata, d + 102 + 2 * it).toChar() }.concatToString())
            putLe(metadata, d + 16, children, 8)
        }
        rejects("is reached twice") { WimReader(ByteArrayRandomAccessSource(wim)).use { it.entries() } }
    }

    @Test
    fun wimDirectoriesNestAtMost1024Deep() {
        fun image(depth: Int) = WimWriter.write(
            (1..depth).map { EntrySpec.directory("a/".repeat(it)) } + EntrySpec.file("a/".repeat(depth) + "f", byteArrayOf(1)),
            WimWriteOptions { compression = CodecId.STORE },
        )
        WimReader(ByteArrayRandomAccessSource(image(1024))).use { assertEquals(1025, it.entries().size) }
        // The image is built outside the timed refusal, which bounds the reader alone.
        val deep = image(1025)
        rejects("nest more than 1024 deep") { WimReader(ByteArrayRandomAccessSource(deep)).use { it.entries() } }
    }

    // ---- HFS+ ----

    /** The offset in [volume] of its catalog file, which the writer makes contiguous. */
    private fun catalog(volume: ByteArray): Int {
        val blockSize = u32be(volume, 1024 + 40)
        return (u32be(volume, 1024 + 0x110 + 16) * blockSize).toInt()
    }

    @Test
    fun hfsLeafChainThatLoopsIsRejected() {
        val volume = HfsWriter.write(listOf(EntrySpec.file("a.txt", "hello".encodeToByteArray())))
        val catalog = catalog(volume)
        val nodeSize = u16be(volume, catalog + 14 + 18)
        val firstLeaf = u32be(volume, catalog + 14 + 10)
        val leaf = catalog + (firstLeaf * nodeSize).toInt()
        assertEquals(-1, volume[leaf + 8].toInt(), "a leaf node")
        putBe(volume, leaf, firstLeaf, 4) // its forward link names itself
        rejects("leaf chain loops") { HfsReader(ByteArrayRandomAccessSource(volume)).use { it.entries() } }
    }

    @Test
    fun hfsFolderThatIsItsOwnAncestorIsRejected() {
        val volume = HfsWriter.write(listOf(EntrySpec.directory("d/"), EntrySpec.file("d/f", byteArrayOf(1))))
        // The folder record keyed (parent 2, "d"): key length 8, parent id, name length 1, 'd', then record type 1.
        val key = indexOf(volume, bytes(0x00, 0x08, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01, 0x00, 'd'.code, 0x00, 0x01), catalog(volume))
        putBe(volume, key + 10 + 8, 2, 4) // its folder id becomes the root's
        rejects("is its own ancestor") { HfsReader(ByteArrayRandomAccessSource(volume)).use { it.entries() } }
    }

    // ---- bzip2 ----

    private class Bits {
        private val out = ArrayList<Byte>()
        private var current = 0
        private var count = 0
        fun put(value: Long, n: Int) {
            for (i in n - 1 downTo 0) {
                current = (current shl 1) or ((value ushr i) and 1).toInt()
                if (++count == 8) { out.add(current.toByte()); current = 0; count = 0 }
            }
        }
        fun bytes(): ByteArray {
            if (count > 0) put(0, 8 - count)
            return out.toByteArray()
        }
    }

    /** bzip2's CRC-32, most significant bit first. */
    private fun bzip2Crc(data: ByteArray): Long {
        var crc = 0xFFFFFFFFL
        for (b in data) {
            crc = crc xor ((b.toLong() and 0xFF) shl 24)
            repeat(8) { crc = if (crc and 0x80000000L != 0L) ((crc shl 1) xor 0x04C11DB7L) and 0xFFFFFFFFL else (crc shl 1) and 0xFFFFFFFFL }
        }
        return crc xor 0xFFFFFFFFL
    }

    /** A bzip2 stream of one block holding "a", with [tables] Huffman tables and [selectors] selectors. */
    private fun bzip2(tables: Int, selectors: Int): ByteArray {
        val crc = bzip2Crc(byteArrayOf('a'.code.toByte()))
        val bits = Bits()
        for (c in "BZh9") bits.put(c.code.toLong(), 8)
        bits.put(0x314159265359L, 48)
        bits.put(crc, 32)
        bits.put(0, 1) // not randomised
        bits.put(0, 24) // original pointer
        bits.put(1L shl (15 - 6), 16) // symbols 0x60..0x6F in use: just 'a'
        bits.put(1L shl (15 - 1), 16)
        bits.put(tables.toLong(), 3)
        bits.put(selectors.toLong(), 15)
        repeat(selectors) { bits.put(0, 1) } // every selector names table 0
        // Three symbols (RUNA, RUNB, end of block) with code lengths 1, 2, 2: RUNA is 0, the end 11.
        repeat(tables) {
            bits.put(1, 5)
            bits.put(0, 1)
            bits.put(0b100, 3)
            bits.put(0, 1)
        }
        bits.put(0, 1) // RUNA: one 'a'
        bits.put(0b11, 2) // end of block
        bits.put(0x177245385090L, 48)
        bits.put(crc, 32)
        return bits.bytes()
    }

    @Test
    fun bzip2TableCountsOutside2To6AreRejected() {
        assertContentEquals(byteArrayOf('a'.code.toByte()), Codecs.BZIP2.decompress(bzip2(2, 1)))
        assertContentEquals(byteArrayOf('a'.code.toByte()), Codecs.BZIP2.decompress(bzip2(6, 1)))
        for (tables in listOf(0, 1, 7)) {
            rejects("invalid Huffman table count $tables") { Codecs.BZIP2.decompress(bzip2(tables, 1)) }
        }
    }

    @Test
    fun bzip2SelectorsPast18002AreReadAndDropped() {
        // As libbzip2 does since CVE-2019-12900: the count is not refused, the excess is not kept.
        val start = TimeSource.Monotonic.markNow()
        assertContentEquals(byteArrayOf('a'.code.toByte()), Codecs.BZIP2.decompress(bzip2(6, 32_767), ArchiveLimits.DEFAULT))
        assertTrue(start.elapsedNow() < 5.seconds)
    }
}
