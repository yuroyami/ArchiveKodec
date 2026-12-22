package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.iso.IsoWriteOptions
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The ISO 9660 writer, read back by [IsoReader]: Rock
 * Ridge, Joliet and plain trees, the three levels' names, zisofs, El Torito and strict writing.
 * xorriso, bsdtar, 7-Zip and isoinfo read the same images in IsoWriterInteropTest and the
 * differential lane.
 */
class IsoWriterTest {
    private val text = "The quick brown fox jumps over the lazy dog.\n".repeat(3000).encodeToByteArray()
    private val random = ByteArray(40_000).also { var s = 42; for (i in it.indices) { s = s xor (s shl 13); s = s xor (s ushr 17); s = s xor (s shl 5); it[i] = s.toByte() } }
    private val boot = ByteArray(4096) { (it % 251).toByte() }
    private val time = ArchiveTime(1_700_000_000)
    private val longName = "n".repeat(240) + "é.txt"

    private fun sha256(bytes: ByteArray): String = Sha256().apply { update(bytes) }.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun entries(): List<EntrySpec> = listOf(
        EntrySpec.file("a.txt", text) { lastModified = time; mode = 0x1A4; uid = 1000; gid = 100 },
        EntrySpec.file("dir/b.bin", random) {
            lastModified = ArchiveTime(1_700_000_000, 999_999_999); lastAccessed = ArchiveTime(1_700_000_100)
            statusChanged = ArchiveTime(1_700_000_200); created = ArchiveTime(1_600_000_000)
        },
        EntrySpec.file("dir/sub/c.txt", ByteArray(70_000) { 65 }),
        EntrySpec.file("empty.txt", ByteArray(0)),
        EntrySpec.directory("emptydir") { mode = 0x1C0; lastModified = ArchiveTime(1_000_000_000) },
        EntrySpec.file("Mixed Case Name with a very long name that passes sixty four characters.txt", text.copyOf(100)),
        EntrySpec.file("ünïcödé/日本語.txt", "hello".encodeToByteArray()),
        EntrySpec.file("long/$longName", "long name".encodeToByteArray()),
        EntrySpec.symbolicLink("link", "dir/b.bin"),
        EntrySpec.symbolicLink("abslink", "/usr/../lib/./x"),
        EntrySpec.symbolicLink("longlink", "x".repeat(300) + "/" + "y".repeat(200)),
        EntrySpec.hardLink("hard", "a.txt"),
        EntrySpec("chr") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3 },
        EntrySpec("blk") { type = EntryType.BLOCK_DEVICE; deviceMajor = 259; deviceMinor = 70_000 },
        EntrySpec("fifo") { type = EntryType.FIFO; mode = 0x180 },
        EntrySpec("sock") { type = EntryType.SOCKET },
        EntrySpec.file("z/zipped.txt", text) { method = CodecId.ZLIB },
        EntrySpec.file("z/zeros.bin", ByteArray(100_000)) { method = CodecId.ZLIB },
        EntrySpec("z/streamed.bin") { data(ByteSource.of(random), random.size.toLong()) },
        EntrySpec.file("isolinux/isolinux.bin", boot),
        EntrySpec.file("a/b/c/d/e/f/g/h/i/deep.txt", "deep".encodeToByteArray()),
        EntrySpec.file("dup/ABCDEFGHIJ1.txt", "1".encodeToByteArray()),
        EntrySpec.file("dup/abcdefghij1.txt", "2".encodeToByteArray()),
    )

    private val options = IsoWriteOptions {
        volumeId = "ARCHIVEKODEC"
        time = this@IsoWriterTest.time
        boots = listOf(IsoWriter.Boot("isolinux/isolinux.bin", bootInfoTable = true))
        bootCatalogPath = "isolinux/boot.cat"
    }

    private fun read(image: ByteArray): Map<String, Pair<ArchiveEntry, ByteArray>> =
        IsoReader(ByteArrayRandomAccessSource(image)).use { reader ->
            reader.entries().associate { it.name to (it to reader.read(it)) }
        }

    @Test
    @Feature("iso9660", "write-rock-ridge")
    @Feature("iso9660", "write-zisofs")
    fun rockRidgeRoundTripsThroughTheReader() {
        val image = IsoWriter.write(entries(), options)
        assertEquals(0, image.size % 2048)
        val listed = read(image)
        for (spec in entries()) {
            val name = if (spec.type == EntryType.DIRECTORY) spec.name + "/" else spec.name
            val (entry, data) = listed[name] ?: error("missing $name in ${listed.keys}")
            when (spec.type) {
                EntryType.FILE -> when (spec.name) {
                    "z/streamed.bin" -> assertContentEquals(random, data)
                    // The boot information table is patched into bytes 8 to 63.
                    "isolinux/isolinux.bin" -> assertContentEquals(boot.copyOfRange(64, boot.size), data.copyOfRange(64, data.size))
                    else -> assertContentEquals(spec.data, data, name)
                }
                EntryType.HARD_LINK -> assertContentEquals(text, data)
                EntryType.SYMBOLIC_LINK -> assertEquals(spec.linkTarget, entry.linkTarget)
                else -> {}
            }
            val expectedType = if (spec.type == EntryType.HARD_LINK) EntryType.FILE else spec.type
            assertEquals(expectedType, entry.type, name)
        }
        val a = listed.getValue("a.txt").first
        assertEquals(0x81A4, a.unixMode)
        assertEquals(1000L, a.uid); assertEquals(100L, a.gid)
        assertEquals(time, a.lastModified)
        // The hard link shares the extent and the attributes of its target.
        val hard = listed.getValue("hard").first
        assertEquals(a.dataOffset, hard.dataOffset)
        assertEquals(1000L, hard.uid)
        val b = listed.getValue("dir/b.bin").first
        assertEquals(ArchiveTime(1_700_000_000), b.lastModified) // seconds
        assertEquals(ArchiveTime(1_700_000_100), b.lastAccessed)
        assertEquals(ArchiveTime(1_700_000_200), b.statusChanged)
        assertEquals(ArchiveTime(1_600_000_000), b.created)
        assertEquals(0x81A4, b.unixMode)
        assertEquals(time, listed.getValue("dir/").first.lastModified) // an added directory takes the volume time
        assertEquals(0x41C0, listed.getValue("emptydir/").first.unixMode)
        assertEquals(ArchiveTime(1_000_000_000), listed.getValue("emptydir/").first.lastModified)
        listed.getValue("chr").first.let { assertEquals(1L, it.deviceMajor); assertEquals(3L, it.deviceMinor); assertEquals(0x21A4, it.unixMode) }
        listed.getValue("blk").first.let { assertEquals(259L, it.deviceMajor); assertEquals(70_000L, it.deviceMinor) }
        assertEquals(0x1180, listed.getValue("fifo").first.unixMode)
        assertEquals(0xA1FF, listed.getValue("link").first.unixMode)
        // zisofs: listed with the size it decompresses to, stored smaller, a zero block left empty.
        val zipped = listed.getValue("z/zipped.txt").first
        assertEquals(CodecId.ZLIB, zipped.codec)
        assertEquals(text.size.toLong(), zipped.size)
        assertTrue(zipped.compressedSize < text.size / 10)
        assertEquals(16L + 4 * 5, listed.getValue("z/zeros.bin").first.compressedSize)
        assertEquals(CodecId.STORE, listed.getValue("a.txt").first.codec)
        // The boot catalog is listed where it was asked to be.
        assertEquals(2048L, listed.getValue("isolinux/boot.cat").first.size)
        assertEquals(0x8124, listed.getValue("isolinux/boot.cat").first.unixMode)
    }

    @Test
    @Feature("iso9660", "write")
    fun theSameEntriesGiveTheSameImage() {
        val image = IsoWriter.write(entries(), options)
        assertContentEquals(image, IsoWriter.write(entries(), options))
        assertEquals(GOLDEN_FULL, sha256(image))
        val plain = IsoWriter.write(entries().filter { it.type == EntryType.FILE && it.method == null }, IsoWriteOptions { level = 1; rockRidge = false; joliet = false })
        assertEquals(GOLDEN_PLAIN, sha256(plain))
        // No option, no time: the volume dates say "not specified".
        val bare = IsoWriter.write(listOf(EntrySpec.file("a.txt", text)))
        assertContentEquals("0000000000000000".encodeToByteArray(), bare.copyOfRange(16 * 2048 + 813, 16 * 2048 + 829))
        assertEquals(GOLDEN_BARE, sha256(bare))
    }

    @Test
    @Feature("iso9660", "write-joliet")
    fun jolietKeepsUnicodeNamesWithoutRockRidge() {
        val image = IsoWriter.write(entries().filter { it.type == EntryType.FILE && it.method == null }, IsoWriteOptions { rockRidge = false })
        val listed = read(image)
        assertContentEquals("hello".encodeToByteArray(), listed.getValue("ünïcödé/日本語.txt").second)
        assertContentEquals(text, listed.getValue("a.txt").second)
        // Joliet names hold 64 UTF-16 units.
        assertTrue("Mixed Case Name with a very long name that passes sixty four cha" in listed, listed.keys.toString())
        assertNull(listed.getValue("a.txt").first.unixMode)
        // Names that clash once cut are made unique.
        val clash = IsoWriter.write(listOf(EntrySpec.file("x".repeat(70) + "1", byteArrayOf(1)), EntrySpec.file("x".repeat(70) + "2", byteArrayOf(2))),
            IsoWriteOptions { rockRidge = false })
        assertEquals(listOf("x".repeat(61) + "000", "x".repeat(64)), read(clash).keys.toList())
    }

    @Test
    @Feature("iso9660", "write")
    fun plainNamesFollowEachLevel() {
        val specs = listOf(
            EntrySpec.file("readme", byteArrayOf(1)), EntrySpec.file("Long File Name.text", byteArrayOf(2)),
            EntrySpec.file("a.b.c.tar.gz", byteArrayOf(3)), EntrySpec.file("longfilename1.txt", byteArrayOf(4)),
            EntrySpec.file("longfilename2.txt", byteArrayOf(5)), EntrySpec.file("some directory name/x", byteArrayOf(6)),
        )
        fun names(level: Int) = read(IsoWriter.write(specs, IsoWriteOptions { this.level = level; rockRidge = false; joliet = false })).keys.toList()
        // Listed in ECMA-119 order, in which "_" sorts after the letters; a clash takes a number.
        assertEquals(listOf("A_B_C_TA.GZ", "LONGF000.TXT", "LONGFILE.TXT", "LONG_FIL.TEX", "README", "SOME_DIR/", "SOME_DIR/X"), names(1))
        val level2 = listOf("A_B_C_TAR.GZ", "LONGFILENAME1.TXT", "LONGFILENAME2.TXT", "LONG_FILE_NAME.TEXT", "README", "SOME_DIRECTORY_NAME/", "SOME_DIRECTORY_NAME/X")
        assertEquals(level2, names(2))
        assertEquals(level2, names(3))
    }

    @Test
    @Feature("iso9660", "write-el-torito")
    fun elToritoBootsTheImageNamed() {
        val image = IsoWriter.write(entries(), options)
        // The boot record (sector 17) points at the catalog.
        val record = image.copyOfRange(17 * 2048, 18 * 2048)
        assertEquals(0, record[0].toInt())
        assertEquals("EL TORITO SPECIFICATION", record.copyOfRange(7, 30).decodeToString())
        val catalogLba = readU32Le(record, 0x47).toInt()
        val catalog = image.copyOfRange(catalogLba * 2048, catalogLba * 2048 + 64)
        var sum = 0
        for (i in 0 until 32 step 2) sum += readU16Le(catalog, i)
        assertEquals(0, sum and 0xFFFF)
        assertEquals(0x55, catalog[30].toInt() and 0xFF); assertEquals(0xAA, catalog[31].toInt() and 0xFF)
        assertEquals(0x88, catalog[32].toInt() and 0xFF) // bootable, no emulation
        assertEquals(8, readU16Le(catalog, 38)) // 4096 bytes in 512-byte sectors
        val bootLba = readU32Le(catalog, 40)
        val listed = read(image)
        assertEquals(bootLba * 2048, listed.getValue("isolinux/isolinux.bin").first.dataOffset)
        // The boot information table: the primary descriptor, the image, its size and checksum.
        val patched = listed.getValue("isolinux/isolinux.bin").second
        assertEquals(16L, readU32Le(patched, 8))
        assertEquals(bootLba, readU32Le(patched, 12))
        assertEquals(4096L, readU32Le(patched, 16))
        var checksum = 0L
        for (i in 64 until boot.size step 4) checksum = (checksum + readU32Le(boot, i)) and 0xFFFFFFFFL
        assertEquals(checksum, readU32Le(patched, 20))
        assertContentEquals(boot.copyOfRange(64, boot.size), patched.copyOfRange(64, boot.size))
        assertContentEquals(catalog, listed.getValue("isolinux/boot.cat").second.copyOf(64))
        // EFI, and no catalog in the tree.
        val efi = IsoWriter.write(entries(), IsoWriteOptions { boots = listOf(IsoWriter.Boot("isolinux/isolinux.bin", IsoWriter.PLATFORM_EFI, loadSectors = 1)); bootCatalogPath = null })
        val efiCatalog = readU32Le(efi, 17 * 2048 + 0x47).toInt() * 2048
        assertEquals(0xEF, efi[efiCatalog + 1].toInt() and 0xFF)
        assertEquals(1, readU16Le(efi, efiCatalog + 38))
        assertTrue("isolinux/boot.cat" !in read(efi))
        assertContentEquals(boot, read(efi).getValue("isolinux/isolinux.bin").second)
    }

    @Test
    @Feature("iso9660", "write-el-torito")
    fun aCatalogListsEachBootEntryWithItsPlatform() {
        val uefi = ByteArray(3000) { 7 }
        val image = IsoWriter.write(entries() + EntrySpec.file("efi.img", uefi), IsoWriteOptions {
            boots = listOf(
                IsoWriter.Boot("isolinux/isolinux.bin", loadSectors = 4, bootInfoTable = true),
                IsoWriter.Boot("efi.img", IsoWriter.PLATFORM_EFI),
                IsoWriter.Boot("isolinux/isolinux.bin", platform = 1),
            )
        })
        val listed = read(image)
        val catalog = listed.getValue("boot.cat").second
        fun lba(name: String) = listed.getValue(name).first.dataOffset / 2048
        // The validation and default entries, then a header and an entry for each further platform.
        assertEquals(listOf(1, 0, 0x88, 0x90, 0xEF, 0x88, 0x91, 1, 0x88, 0), listOf(0, 1, 32, 64, 65, 96, 128, 129, 160, 192).map { catalog[it].toInt() and 0xFF })
        assertEquals(listOf(4, 6, 8), listOf(32, 96, 160).map { readU16Le(catalog, it + 6) })
        assertEquals(listOf(lba("isolinux/isolinux.bin"), lba("efi.img"), lba("isolinux/isolinux.bin")), listOf(32, 96, 160).map { readU32Le(catalog, it + 8) })
        assertEquals(listOf(1, 1), listOf(66, 130).map { readU16Le(catalog, it) })
        assertContentEquals(uefi, listed.getValue("efi.img").second)
        assertFailsWith<IllegalArgumentException> { IsoWriteOptions { boots = List(33) { IsoWriter.Boot("a") } } }
    }

    @Test
    @Feature("iso9660", "write-zisofs")
    fun zisofsForEveryFileButTheBootImage() {
        val image = IsoWriter.write(entries(), IsoWriteOptions { zisofs = true; boots = listOf(IsoWriter.Boot("isolinux/isolinux.bin")) })
        val listed = read(image)
        assertEquals(CodecId.ZLIB, listed.getValue("dir/sub/c.txt").first.codec)
        assertEquals(CodecId.STORE, listed.getValue("isolinux/isolinux.bin").first.codec)
        assertEquals(CodecId.STORE, listed.getValue("empty.txt").first.codec)
        for (spec in entries()) if (spec.type == EntryType.FILE && spec.name != "z/streamed.bin") assertContentEquals(spec.data, listed.getValue(spec.name).second, spec.name)
    }

    @Test
    @Feature("iso9660", "write")
    fun strictWritingRefusesWhatTheImageDrops() {
        val cases = listOf(
            EntrySpec.file("a", byteArrayOf(1)) { ownerName = "root" } to IsoWriteOptions.DEFAULT,
            EntrySpec.file("a", byteArrayOf(1)) { xattrs = mapOf("user.x" to byteArrayOf(1)) } to IsoWriteOptions.DEFAULT,
            EntrySpec.file("a", byteArrayOf(1)) { windowsAttributes = 0x01 } to IsoWriteOptions.DEFAULT,
            EntrySpec.file("a", byteArrayOf(1)) { mode = 0x1ED } to IsoWriteOptions { rockRidge = false },
            EntrySpec.file("a", byteArrayOf(1)) { lastAccessed = time } to IsoWriteOptions { rockRidge = false },
            EntrySpec.symbolicLink("a", "b") to IsoWriteOptions { rockRidge = false },
            EntrySpec.file("a.txt", byteArrayOf(1)) to IsoWriteOptions { rockRidge = false; joliet = false },
            EntrySpec.file("x".repeat(70), byteArrayOf(1)) to IsoWriteOptions { rockRidge = false },
        )
        for ((spec, iso) in cases) {
            assertFailsWith<ArchiveFormatException>(spec.toString()) { IsoWriter.write(listOf(spec), iso.copy { strict = true }) }
            IsoWriter.write(listOf(spec), iso) // dropped when not strict
        }
        // What every tree keeps passes, and a hidden file keeps its flag.
        IsoWriter.write(listOf(EntrySpec.file("A.TXT", byteArrayOf(1)) { windowsAttributes = 0x02 }), IsoWriteOptions { rockRidge = false; joliet = false; strict = true })
        // Without Rock Ridge a symbolic link is left out.
        assertEquals(listOf("b"), read(IsoWriter.write(listOf(EntrySpec.symbolicLink("a", "b"), EntrySpec.file("b", byteArrayOf(1))), IsoWriteOptions { rockRidge = false })).keys.toList())
    }

    @Test
    @Feature("iso9660", "write")
    fun invalidEntriesAreRefused() {
        val refused = listOf(
            listOf(EntrySpec.file("a", byteArrayOf(1)), EntrySpec.file("a", byteArrayOf(2))),
            listOf(EntrySpec.file("a", byteArrayOf(1)), EntrySpec.file("a/b", byteArrayOf(2))),
            listOf(EntrySpec.file("a/../b", byteArrayOf(1))),
            listOf(EntrySpec.file("/b", byteArrayOf(1))),
            listOf(EntrySpec.file("a//b", byteArrayOf(1))),
            listOf(EntrySpec.hardLink("h", "nothing")),
            listOf(EntrySpec.directory("d"), EntrySpec.hardLink("h", "d")),
            listOf(EntrySpec.hardLink("h", "g"), EntrySpec.hardLink("g", "h")),
            listOf(EntrySpec("s") { data(ByteSource.of(byteArrayOf(1, 2)), 5) }),
            listOf(EntrySpec("s") { data(ByteSource.of(byteArrayOf(1, 2, 3)), 2) }),
            listOf(EntrySpec.file("s", byteArrayOf(1)) { method = CodecId.BZIP2 }),
            listOf(EntrySpec.directory("d"), EntrySpec.directory("d/")),
        )
        for (list in refused) assertFailsWith<ArchiveFormatException>(list.toString()) { IsoWriter.write(list) }
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(listOf(EntrySpec.file("s", byteArrayOf(1)) { method = CodecId.ZLIB }), IsoWriteOptions { rockRidge = false }) }
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(listOf(EntrySpec.file("b", byteArrayOf(1))), IsoWriteOptions { boots = listOf(IsoWriter.Boot("a")) }) }
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(listOf(EntrySpec.file("b", byteArrayOf(1))), IsoWriteOptions { boots = listOf(IsoWriter.Boot("b", bootInfoTable = true)) }) }
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(listOf(EntrySpec.file("b", byteArrayOf(1)), EntrySpec.file("boot.cat", byteArrayOf(1))), IsoWriteOptions { boots = listOf(IsoWriter.Boot("b")) }) }
        // A file of 4 GiB needs level 3; the size is checked before any byte is read.
        val huge = EntrySpec("huge") { data(object : ByteSource { override fun read(into: ByteArray, offset: Int, length: Int): Int = error("not read") }, 1L shl 32) }
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(listOf(huge), RecordingSink(), IsoWriteOptions { level = 2 }) }
        assertFailsWith<IllegalArgumentException> { IsoWriteOptions { level = 4 } }
        assertFailsWith<IllegalArgumentException> { IsoWriteOptions { volumeId = "x".repeat(33) } }
        // A directory listed after its contents takes the attributes given.
        val late = read(IsoWriter.write(listOf(EntrySpec.file("d/x", byteArrayOf(1)), EntrySpec.directory("d") { mode = 0x1C0 })))
        assertEquals(0x41C0, late.getValue("d/").first.unixMode)
    }

    @Test
    fun longHardLinkChainsAndDeepTreesStayWithinWhatIsRead() {
        // Links listed in reverse, each naming the next: resolved without recursion.
        val chain = (0 until 5000).map { EntrySpec.hardLink("l$it", if (it == 4999) "f" else "l${it + 1}") } + EntrySpec.file("f", byteArrayOf(7))
        val listed = read(IsoWriter.write(chain))
        assertContentEquals(byteArrayOf(7), listed.getValue("l0").second)
        val deepest = (1..255).joinToString("/") { "d" } + "/f"
        assertContentEquals(byteArrayOf(1), read(IsoWriter.write(listOf(EntrySpec.file(deepest, byteArrayOf(1))))).getValue(deepest).second)
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(listOf(EntrySpec.file("d/$deepest", byteArrayOf(1)))) }
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(listOf(EntrySpec.file("n".repeat(4097), byteArrayOf(1)))) }
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(listOf(EntrySpec.symbolicLink("s", "t".repeat(4097)))) }
        val cycle = listOf(EntrySpec.hardLink("a", "b"), EntrySpec.hardLink("b", "a"))
        assertFailsWith<ArchiveFormatException> { IsoWriter.write(cycle) }
    }

    /** Keeps nothing; for refusals that must come before any write. */
    private class RecordingSink : RandomAccessSink {
        override var size = 0L
        override fun write(offset: Long, bytes: ByteArray, from: Int, length: Int) {
            size = maxOf(size, offset + length)
        }
    }

    private companion object {
        const val GOLDEN_FULL = "939d6cda313cbaf9b26ed0cd520171ebd835e087ea1945f9dacd4bdc366fd987"
        const val GOLDEN_PLAIN = "ac1a9095fa4f5265fcd6c2fa02633b80124eb521014a62840bb0938185b2dd5d"
        const val GOLDEN_BARE = "6f4caf0e8ffdd469b234e5e63aaa684c39ef19b40a820ec1c4b6e37a5f86efec"
    }
}
