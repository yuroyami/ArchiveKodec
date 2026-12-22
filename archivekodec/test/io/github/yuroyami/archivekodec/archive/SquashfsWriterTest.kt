package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriteOptions
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter.Compression
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import io.github.yuroyami.archivekodec.codec.lzma.BranchArchitecture
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import io.github.yuroyami.archivekodec.codec.lzma.XzFilter
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The SquashFS writer: every compressor and its options,
 * fragments, holes, duplicates, links, devices, FIFOs, sockets, owners and extended attributes,
 * read back by [SquashfsReader], with golden hashes for D4. `SquashfsWriterInteropTest` has
 * `unsquashfs` and `mksquashfs` check the same images.
 */
class SquashfsWriterTest {
    private val text = (0 until 1500).joinToString("") { "line ${it * 7919 % 1000} of the SquashFS writer test\n" }.encodeToByteArray()
    private val noise = Random(5).nextBytes(9000)
    private val sparse = ByteArray(20_000).also { it.fill(9, 12_000, 12_100) }
    private val time = ArchiveTime(1_700_000_000, 999_999_999)

    private fun sha256(bytes: ByteArray): String = Sha256().apply { update(bytes) }.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun entries(): List<EntrySpec> = listOf(
        EntrySpec.directory("./") { mode = 0x1ED; lastModified = time },
        EntrySpec.directory("dir") { mode = 0x1C0; uid = 1000; gid = 100; lastModified = time },
        EntrySpec.file("dir/hello.txt", "hello\n".encodeToByteArray()) { uid = 1000; gid = 100; lastModified = time },
        EntrySpec.file("text.txt", text) { mode = 0x1A4; lastModified = time },
        EntrySpec.file("copy.txt", text) { lastModified = time },
        EntrySpec.file("noise.bin", noise) { mode = 0x1ED },
        EntrySpec.file("sparse.bin", sparse),
        EntrySpec.file("empty", ByteArray(0)),
        EntrySpec.file("small0.txt", "small 0\n".encodeToByteArray()),
        EntrySpec.file("small1.txt", "small 1\n".encodeToByteArray()),
        EntrySpec("streamed.txt") { data(ByteSource.of(text.copyOf(5000)), 5000) },
        EntrySpec.symbolicLink("link", "dir/hello.txt"),
        EntrySpec.hardLink("hard.txt", "small0.txt"),
        EntrySpec("fifo") { type = EntryType.FIFO; mode = 0x180 },
        EntrySpec("sock") { type = EntryType.SOCKET },
        EntrySpec("chr") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3 },
        EntrySpec("blk") { type = EntryType.BLOCK_DEVICE; deviceMajor = 259; deviceMinor = 70_000 },
        EntrySpec.file("x.txt", "xattrs\n".encodeToByteArray()) {
            xattrs = linkedMapOf("user.comment" to "hi".encodeToByteArray(), "trusted.k" to byteArrayOf(0, 1, 2))
        },
        EntrySpec.directory("xdir") { xattrs = mapOf("user.d" to "dir".encodeToByteArray()) },
        EntrySpec.symbolicLink("xdir/xlink", "../x.txt") { xattrs = mapOf("trusted.comment" to "hi".encodeToByteArray()) },
        EntrySpec("xdir/xfifo") { type = EntryType.FIFO; xattrs = mapOf("security.label" to "s0".encodeToByteArray()) },
        EntrySpec.file("ünïcödé.txt", "utf8\n".encodeToByteArray()),
        EntrySpec.file("implicit/deep/file.txt", "deep\n".encodeToByteArray()),
    ) + (0 until 300).map { EntrySpec.file("many/a_file_named_${it.toString().padStart(3, '0')}", ByteArray(0)) { uid = it % 3L } }

    private fun settings(compression: Compression) = SquashfsWriteOptions { this.compression = compression; blockSize = 4096 }

    private fun read(image: ByteArray): Map<String, Pair<ArchiveEntry, ByteArray>> = SquashfsReader(ByteArrayRandomAccessSource(image)).use { reader ->
        reader.entries().associate { it.name to (it to reader.read(it)) }
    }

    private fun checkTree(image: ByteArray, label: String) {
        val listed = read(image)
        assertEquals(entries().size - 1 + 3, listed.size, label) // the root is not listed; implicit/, implicit/deep/ and many/ are
        fun data(name: String) = listed.getValue(name).second
        fun entry(name: String) = listed.getValue(name).first
        assertContentEquals(text, data("text.txt"), label)
        assertContentEquals(text, data("copy.txt"), label)
        assertContentEquals(noise, data("noise.bin"), label)
        assertContentEquals(sparse, data("sparse.bin"), label)
        assertContentEquals(text.copyOf(5000), data("streamed.txt"), label)
        assertContentEquals("small 0\n".encodeToByteArray(), data("hard.txt"), label)
        assertContentEquals("deep\n".encodeToByteArray(), data("implicit/deep/file.txt"), label)
        assertEquals(0, data("empty").size)
        // A duplicate shares its blocks.
        assertEquals(entry("text.txt").dataOffset, entry("copy.txt").dataOffset, label)
        val dir = entry("dir/")
        assertEquals(EntryType.DIRECTORY, dir.type)
        assertEquals(0x41C0, dir.unixMode)
        assertEquals(1000L, dir.uid); assertEquals(100L, dir.gid)
        assertEquals(1_700_000_000L, dir.lastModified?.epochSeconds)
        assertEquals(0x81ED, entry("noise.bin").unixMode)
        assertEquals(0L, entry("noise.bin").lastModified?.epochSeconds)
        assertEquals(0x41ED, entry("implicit/").unixMode)
        assertEquals(EntryType.SYMBOLIC_LINK, entry("link").type)
        assertEquals("dir/hello.txt", entry("link").linkTarget)
        assertEquals(0xA1FF, entry("link").unixMode)
        assertEquals(0x1180, entry("fifo").unixMode)
        assertEquals(EntryType.SOCKET, entry("sock").type)
        assertEquals(1L to 3L, entry("chr").deviceMajor to entry("chr").deviceMinor)
        assertEquals(EntryType.BLOCK_DEVICE, entry("blk").type)
        assertEquals(259L to 70_000L, entry("blk").deviceMajor to entry("blk").deviceMinor)
        assertEquals(listOf("trusted.k", "user.comment"), entry("x.txt").xattrs.keys.toList(), label)
        assertContentEquals(byteArrayOf(0, 1, 2), entry("x.txt").xattrs.getValue("trusted.k"))
        assertContentEquals("dir".encodeToByteArray(), entry("xdir/").xattrs.getValue("user.d"))
        assertContentEquals("hi".encodeToByteArray(), entry("xdir/xlink").xattrs.getValue("trusted.comment"))
        assertContentEquals("s0".encodeToByteArray(), entry("xdir/xfifo").xattrs.getValue("security.label"))
        assertEquals(2L, entry("many/a_file_named_002").uid)
        // Directories are sorted by name bytes, so the listing walks them in that order.
        val many = listed.keys.filter { it.startsWith("many/") && it != "many/" }
        assertEquals(many.sorted(), many)
        assertEquals(300, many.size)
    }

    @Test
    @Feature("squashfs", "write-compressors")
    @Feature("squashfs", "write-fragments")
    @Feature("squashfs", "write-special-files")
    @Feature("squashfs", "write-xattrs")
    @Feature("squashfs", "xattrs")
    fun everyCompressorRoundTripsThroughTheReader() {
        for (compression in Compression.entries) checkTree(SquashfsWriter.write(entries(), settings(compression)), compression.name)
        checkTree(SquashfsWriter.write(entries(), SquashfsWriteOptions { blockSize = 4096; alwaysFragments = true }), "always fragments")
        checkTree(SquashfsWriter.write(entries(), SquashfsWriteOptions {
            compressMetadata = false; compressData = false; compressFragments = false; fragments = false; sparse = false
            exportTable = false; padding = false
        }), "uncompressed")
        checkTree(SquashfsWriter.write(entries(), SquashfsWriteOptions { blockSize = 1 shl 20 }), "1 MiB blocks")
    }

    @Test
    @Feature("squashfs", "write-reproducible")
    fun theSameEntriesGiveTheSameBytes() {
        // Golden hashes: the same bytes on every platform and every run.
        val golden = mapOf(
            Compression.GZIP to "407f9053f23f262d241e4877f06a614d43b0176ad37f8aaf377d084f94975164",
            Compression.LZMA to "ffacbe84fcd638beca0f59b5c492214f6ce22c268aeb3ffeb35718e48a9e79e2",
            Compression.LZO to "381534493c8d93b16247863c4b3783501fe97627394ee5c7947ac07eb9ac13e8",
            Compression.XZ to "36ff662b07f3f0d613eec5b0a87216e1a43d645869239dd625b10316cb018bb0",
            Compression.LZ4 to "48fddaaa1f6fc1802e78be343bea4d8baed1d3b6a5b8685d0fa14005d43a9551",
            Compression.ZSTD to "8f55220d0f9365a3287faf8ddfb97d8bbfdeed229824d05a24710314a068a884",
        )
        val actual = Compression.entries.associateWith { sha256(SquashfsWriter.write(entries(), settings(it))) }
        assertEquals(golden, actual)
        assertEquals(actual.getValue(Compression.GZIP), sha256(SquashfsWriter.write(entries(), settings(Compression.GZIP))))
    }

    private fun u16(image: ByteArray, at: Int) = (image[at].toInt() and 0xFF) or ((image[at + 1].toInt() and 0xFF) shl 8)
    private fun u32(image: ByteArray, at: Int) = (0 until 4).fold(0L) { v, i -> v or ((image[at + i].toLong() and 0xFF) shl (8 * i)) }
    private fun u64(image: ByteArray, at: Int) = u32(image, at) or (u32(image, at + 4) shl 32)

    /** The compressor options block after the superblock, or null when the flags say there is none. */
    private fun compressorOptions(image: ByteArray): ByteArray? {
        if (u16(image, 24) and 0x400 == 0) return null
        val header = u16(image, 96)
        assertTrue(header and 0x8000 != 0, "the options are stored uncompressed")
        return image.copyOfRange(98, 98 + (header and 0x7FFF))
    }

    private fun hex(bytes: ByteArray?) = bytes?.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    @Test
    @Feature("squashfs", "write-compressors")
    fun compressorOptionsAreWrittenAsMksquashfsWritesThem() {
        val small = listOf(EntrySpec.file("a", text))
        fun options(compression: Compression, options: io.github.yuroyami.archivekodec.codec.CodecOptions? = null, blockSize: Int = 131_072) =
            SquashfsWriter.write(small, SquashfsWriteOptions { this.compression = compression; compressorOptions = options; this.blockSize = blockSize })
                .let { assertEquals(compression.id, u16(it, 20)); hex(compressorOptions(it)) }
        assertEquals(null, options(Compression.GZIP))
        assertEquals("060000000c000200", options(Compression.GZIP, DeflateOptions {
            level = 6; windowBits = 12; strategy = io.github.yuroyami.archivekodec.codec.deflate.DeflateStrategy.FILTERED
        }))
        assertEquals(null, options(Compression.GZIP, LevelOptions(9)))
        assertEquals(null, options(Compression.LZMA))
        assertEquals("0000000000000000", options(Compression.LZO))
        assertEquals(null, options(Compression.XZ))
        assertEquals("0000020009000000", options(Compression.XZ, LzmaOptions {
            filters = listOf(XzFilter.Branch(BranchArchitecture.X86), XzFilter.Branch(BranchArchitecture.ARM))
        }))
        assertEquals("0000040000000000", options(Compression.XZ, LzmaOptions { level = 0 }, 1 shl 20))
        assertEquals("0100000000000000", options(Compression.LZ4))
        assertEquals("0100000001000000", options(Compression.LZ4, Lz4Options { level = 9 }))
        assertEquals(null, options(Compression.ZSTD))
        assertEquals("03000000", options(Compression.ZSTD, ZstdOptions { level = 3 }))
        for ((compression, bad) in listOf(
            Compression.ZSTD to LevelOptions(0), Compression.GZIP to LevelOptions(0), Compression.LZO to LevelOptions(1),
            Compression.XZ to LzmaOptions { filters = listOf(XzFilter.Delta(4)) }, Compression.LZMA to LzmaOptions { filters = listOf(XzFilter.Branch(BranchArchitecture.X86)) },
            Compression.LZ4 to ZstdOptions { level = 3 },
        )) {
            assertFailsWith<IllegalArgumentException>("$compression $bad") {
                SquashfsWriter.write(small, SquashfsWriteOptions { this.compression = compression; compressorOptions = bad })
            }
        }
    }

    @Test
    fun keptLinkTargetsAndAttributesCountAgainstTheDecoderMemory() {
        val links = (0 until 100).map { EntrySpec.symbolicLink("l$it", "t".repeat(4000)) { xattrs = mapOf("user.v" to ByteArray(2000)) } }
        val image = SquashfsWriter.write(links)
        assertEquals(100, read(image).size)
        assertFailsWith<DecompressionBombException> {
            SquashfsReader(ByteArrayRandomAccessSource(image), ArchiveLimits { maxDecoderMemory = 500_000 }).use { it.entries() }
        }
    }

    /** A link's target takes the name decoder, as names do, and keeps its bytes (#300). */
    @Test
    fun linkTargetsUseTheNameDecoder() {
        val image = SquashfsWriter.write(listOf(EntrySpec.symbolicLink("link", "caf#")), SquashfsWriteOptions { compressMetadata = false })
        val target = "caf#".encodeToByteArray()
        val at = (0..image.size - target.size).single { i -> target.indices.all { image[i + it] == target[it] } }
        image[at + 3] = 0x82.toByte() // e with an acute accent in CP437
        for ((decoder, expected) in listOf(null to "caf\uFFFD", ArchiveNameDecoder.CP437 to "caf\u00E9")) {
            SquashfsReader(ByteArrayRandomAccessSource(image), ArchiveOpenOptions { nameDecoder = decoder }).use { reader ->
                val link = reader.entries().single()
                assertEquals(expected, link.linkTarget)
                assertContentEquals(image.copyOfRange(at, at + 4), reader.read(link))
            }
        }
    }

    @Test
    fun theSuperblockRecordsTheSettings() {
        val small = listOf(EntrySpec.file("a", text), EntrySpec.file("b", "tail".encodeToByteArray()))
        val image = SquashfsWriter.write(small, SquashfsWriteOptions { blockSize = 8192; modificationTime = 1_234_567_890 })
        assertEquals(0x73717368L, u32(image, 0))
        assertEquals(3L, u32(image, 4)) // two files and the root
        assertEquals(1_234_567_890L, u32(image, 8))
        assertEquals(8192L, u32(image, 12))
        assertEquals(13, u16(image, 22))
        assertEquals(0x00C0, u16(image, 24)) // duplicates removed, exportable
        assertEquals(4 to 0, u16(image, 28) to u16(image, 30))
        assertEquals(-1L, u64(image, 56)) // no xattrs
        assertEquals(0, image.size % 4096)
        assertTrue(u64(image, 40) <= image.size)
        val plain = SquashfsWriter.write(small, SquashfsWriteOptions {
            compressMetadata = false; compressData = false; compressFragments = false; fragments = false
            deduplicate = false; exportTable = false; padding = false; alwaysFragments = true
        })
        assertEquals(0x093B, u16(plain, 24)) // uncompressed everything, no fragments, always fragments
        assertEquals(-1L, u64(plain, 88)) // no export table
        assertEquals(0L, u32(plain, 16)) // no fragments
        assertEquals(u64(plain, 40), plain.size.toLong())
        assertFailsWith<IllegalArgumentException> { SquashfsWriteOptions { blockSize = 2048 } }
        assertFailsWith<IllegalArgumentException> { SquashfsWriteOptions { blockSize = 3 shl 12 } }
        assertFailsWith<IllegalArgumentException> { SquashfsWriteOptions { blockSize = 2 shl 20 } }
        assertFailsWith<IllegalArgumentException> { SquashfsWriteOptions { modificationTime = 1L shl 32 } }
    }

    @Test
    @Feature("squashfs", "write-directory-index")
    fun aDirectoryAcrossMetadataBlocksGetsAnIndex() {
        val names = (0 until 800).map { "a_rather_long_file_name_${it.toString().padStart(4, '0')}" }
        val image = SquashfsWriter.write(names.map { EntrySpec.file(it, ByteArray(0)) }, SquashfsWriteOptions { compressMetadata = false })
        // Uncompressed metadata: the root inode is in the inode table at its reference's block and offset.
        val root = u64(image, 32)
        val inodes = u64(image, 64)
        val block = (inodes + (root ushr 16)).toInt()
        val offset = (root and 0xFFFF).toInt()
        val inode = ByteArray(64) { i ->
            val at = offset + i // the inode may cross into the next 8 KiB block, after its 2-byte header
            if (at < 8192) image[block + 2 + at] else image[block + 2 + 8192 + 2 + (at - 8192)]
        }
        assertEquals(8, u16(inode, 0), "an extended directory")
        val indexes = u16(inode, 32)
        assertTrue(indexes >= 2, "$indexes index entries")
        assertEquals(801L, u32(image, 4)) // 800 files and the root
        assertEquals(names.map { it }, read(image).keys.toList())
    }

    @Test
    fun duplicatesShareTheirDataAndARewoundTailLeavesZeros() {
        val first = Random(9).nextBytes(50_000)
        val entries = listOf(
            EntrySpec.file("first", first),
            EntrySpec("again") { data(ByteSource.of(first), first.size.toLong()) },
        )
        val image = SquashfsWriter.write(entries, SquashfsWriteOptions { blockSize = 4096; padding = false })
        val end = u64(image, 40).toInt()
        // The second copy was written, found to repeat the first, and written over by the tables;
        // what lay past the tables is zeros.
        assertTrue(image.size > end)
        assertTrue(image.copyOfRange(end, image.size).all { it.toInt() == 0 })
        val listed = read(image.copyOf(end))
        assertContentEquals(first, listed.getValue("again").second)
        assertEquals(listed.getValue("first").first.dataOffset, listed.getValue("again").first.dataOffset)
        val unshared = SquashfsWriter.write(entries.take(1) + EntrySpec.file("again", first), SquashfsWriteOptions { blockSize = 4096; deduplicate = false })
        assertTrue(u64(unshared, 40) > end + 40_000)
    }

    @Test
    fun badEntriesAreRefused() {
        fun refused(vararg entries: EntrySpec, strict: Boolean = false) = assertFailsWith<ArchiveFormatException>(entries.last().toString()) {
            SquashfsWriter.write(entries.toList(), options = SquashfsWriteOptions { this.strict = strict })
        }
        refused(EntrySpec.file("a", ByteArray(1)), EntrySpec.file("a", ByteArray(1)))
        refused(EntrySpec.file("a/../b", ByteArray(1)))
        refused(EntrySpec.file("/a", ByteArray(1)))
        refused(EntrySpec.file("a//b", ByteArray(1)))
        refused(EntrySpec.file("a/", ByteArray(1)))
        refused(EntrySpec.file("a", ByteArray(1)), EntrySpec.file("a/b", ByteArray(1)))
        refused(EntrySpec.file("." , ByteArray(1)))
        refused(EntrySpec.hardLink("h", "missing"))
        refused(EntrySpec.directory("d"), EntrySpec.hardLink("h", "d"))
        refused(EntrySpec.file("n".repeat(257), ByteArray(1)))
        refused(EntrySpec("c") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 4096; deviceMinor = 0 })
        refused(EntrySpec.file("u", ByteArray(1)) { uid = 1L shl 32 })
        refused(EntrySpec("short") { data(ByteSource.of(ByteArray(10)), 11) })
        refused(EntrySpec("long") { data(ByteSource.of(ByteArray(10)), 9) })
        // Strict writing refuses what SquashFS drops; without it, the entry is written.
        val dropped = listOf(
            EntrySpec.file("t", ByteArray(1)) { lastAccessed = ArchiveTime(1) },
            EntrySpec.file("t", ByteArray(1)) { ownerName = "root" },
            EntrySpec.file("t", ByteArray(1)) { windowsAttributes = 1 },
            EntrySpec.file("t", ByteArray(1)) { xattrs = mapOf("system.posix_acl_access" to ByteArray(4)) },
            EntrySpec.file("t", ByteArray(1)) { lastModified = ArchiveTime(-1) },
        )
        for (entry in dropped) {
            refused(entry, strict = true)
            assertEquals(2, read(SquashfsWriter.write(listOf(entry, EntrySpec.file("u", ByteArray(0))))).size)
        }
        refused(EntrySpec.file("t", ByteArray(1)), EntrySpec.hardLink("h", "t") { mode = 0x1C0 }, strict = true)
        // A registry without the compressor names the module to add.
        val missing = assertFailsWith<ArchiveUnsupportedException> {
            SquashfsWriter.write(listOf(EntrySpec.file("a", ByteArray(1))), SquashfsWriteOptions { compression = Compression.XZ; codecs = CodecRegistry.EMPTY })
        }
        assertTrue("archivekodec-lzma" in missing.message!!, missing.message)
        assertTrue("archivekodec-fast" in assertFailsWith<ArchiveUnsupportedException> {
            SquashfsWriter.write(listOf(EntrySpec.file("a", ByteArray(1))), SquashfsWriteOptions { compression = Compression.LZO; codecs = CodecRegistry.EMPTY })
        }.message!!)
    }

    @Test
    fun theModulesBindTheWritersEncoders() {
        for (compression in Compression.entries) {
            val method = compression.id.toString()
            assertSame(SquashfsWriter.METHODS.methodEncoder("squashfs", method), Codecs.REGISTRY.methodEncoder("squashfs", method), compression.name)
        }
        val image = SquashfsWriter.write(entries(), settings(Compression.ZSTD).copy { codecs = Codecs.REGISTRY })
        assertContentEquals(SquashfsWriter.write(entries(), settings(Compression.ZSTD)), image)
    }
}
