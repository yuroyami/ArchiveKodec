package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** ZIP methods beyond STORE and DEFLATE on write, bound through the codec registry. */
class ZipWriterMethodsTest {
    private val data: ByteArray = ByteArray(40_000) { (it * 7 % 13 + it / 900).toByte() } + "the quick brown fox ".repeat(500).encodeToByteArray()
    private val methods = ZipMethod.entries.filter { it.code > 8 }

    private fun readAll(zip: ByteArray, codecs: CodecRegistry = Codecs.REGISTRY): Map<String, ByteArray> =
        ZipReader(ByteArrayRandomAccessSource(zip), codecs).use { reader -> reader.entries().associate { it.name to reader.read(it) } }

    private fun sha256(bytes: ByteArray): String = Sha256().apply { update(bytes) }.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun u16(bytes: ByteArray, at: Int) = (bytes[at].toInt() and 0xFF) or (bytes[at + 1].toInt() and 0xFF shl 8)

    @Test
    @Feature("zip", "write-methods")
    fun everyMethodRoundTripsInBothWriters() {
        val files = methods.flatMap { listOf(zipFile("${it.name}.bin", data, it), zipFile("${it.name}.empty", ByteArray(0), it)) }
        val buffered = ZipWriter.write(files, Codecs.REGISTRY)
        val out = ByteArrayBuilder(1 shl 16)
        ZipStreamWriter(ByteSink { b, o, l -> out.append(b, o, l) }, ZipWriteOptions { codecs = Codecs.REGISTRY }).apply {
            for (method in methods) {
                putFile("${method.name}.bin", ByteSource.of(data), method)
                putFile("${method.name}.empty", ByteSource.of(ByteArray(0)), method)
            }
            finish()
        }
        for (zip in listOf(buffered, out.takeByteArray())) {
            val read = readAll(zip)
            for (method in methods) {
                assertContentEquals(data, read.getValue("${method.name}.bin"), method.name)
                assertContentEquals(ByteArray(0), read.getValue("${method.name}.empty"), method.name)
            }
            ZipReader(ByteArrayRandomAccessSource(zip), Codecs.REGISTRY).use { reader ->
                val listed = reader.entries().associateBy { it.name }
                for (method in methods) {
                    assertEquals(method.code, listed.getValue("${method.name}.bin").zipMethod, method.name)
                    // Empty files are stored, as 7-Zip and Info-ZIP write them.
                    assertEquals(0, listed.getValue("${method.name}.empty").zipMethod, method.name)
                }
            }
        }
    }

    @Test
    @Feature("zip", "write-methods")
    fun lzmaHasZipsHeaderAndTheEndMarkerFlag() {
        val zip = ZipWriter.write(listOf(zipFile("a", data, ZipMethod.LZMA)), Codecs.REGISTRY)
        assertEquals(63, u16(zip, 4), "version needed 6.3")
        assertEquals(0x0802, u16(zip, 6), "UTF-8 name and bit 1, end marker written")
        assertEquals(14, u16(zip, 8))
        val dataAt = 30 + u16(zip, 26) + u16(zip, 28)
        // LZMA SDK version 9.20, properties size 5, lc=3 lp=0 pb=2 (93 = 0x5D).
        assertContentEquals(byteArrayOf(9, 20, 5, 0, 0x5D), zip.copyOfRange(dataAt, dataAt + 5))
    }

    @Test
    @Feature("zip", "write-methods")
    fun optionsReachTheEncoder() {
        val default = ZipWriter.write(listOf(zipFile("a", data, ZipMethod.XZ)), Codecs.REGISTRY)
        val fast = ZipWriter.write(listOf(zipFile("a", data, ZipMethod.XZ) { options = LevelOptions(0) }), Codecs.REGISTRY)
        assertTrue(!default.contentEquals(fast))
        assertContentEquals(data, readAll(fast).getValue("a"))
        val entry = EntrySpec.file("b", data) { method = CodecId.LZMA; options = LzmaOptions { level = 9 } }
        assertContentEquals(data, readAll(ZipWriter.write(listOf(entry), ZipWriteOptions { codecs = Codecs.REGISTRY })).getValue("b"))
        assertFailsWith<IllegalArgumentException> {
            ZipWriter.write(listOf(zipFile("a", data, ZipMethod.DEFLATE64) { options = LevelOptions(9) }), Codecs.REGISTRY)
        }
        assertFailsWith<IllegalArgumentException> { ZipWriter.write(listOf(zipFile("a", data, ZipMethod.STORED) { options = LevelOptions(9) }), Codecs.REGISTRY) }
    }

    @Test
    @Feature("zip", "write-methods")
    fun aMissingModuleIsNamed() {
        // ZipWriter.METHODS has Deflate64 only; LZMA needs archivekodec-lzma.
        assertContentEquals(data, readAll(ZipWriter.write(listOf(zipFile("a", data, ZipMethod.DEFLATE64)))).getValue("a"))
        val error = assertFailsWith<ArchiveUnsupportedException> { ZipWriter.write(listOf(zipFile("a", data, ZipMethod.LZMA))) }
        assertTrue("archivekodec-lzma" in error.message!! && "LzmaCodecs" in error.message!!, error.message)
        assertFailsWith<ArchiveUnsupportedException> {
            ZipStreamWriter(ByteSink { _, _, _ -> }).putFile("a", ByteSource.of(data), ZipMethod.PPMD)
        }
        // A registry with the module registered writes it.
        val lzma = ZipWriter.write(listOf(zipFile("a", data, ZipMethod.LZMA)), LzmaCodecs.register(ZipWriter.METHODS))
        assertContentEquals(data, readAll(lzma).getValue("a"))
    }

    @Test
    @Feature("zip", "zstd-method-20")
    fun theDeprecatedZstdNumberReads() {
        val zip = ZipWriter.write(listOf(zipFile("a", data, ZipMethod.ZSTD)), Codecs.REGISTRY)
        val cen = (zip.size - 22 downTo 0).first { zip[it] == 0x50.toByte() && u16(zip, it + 2) == 0x0201 }
        zip[8] = 20; zip[cen + 10] = 20
        assertContentEquals(data, readAll(zip).getValue("a"))
        val error = assertFailsWith<ArchiveUnsupportedException> { readAll(zip, ZipReader.METHODS) }
        assertTrue("archivekodec-zstd" in error.message!!, error.message)
    }

    @Test
    @Feature("zip", "write-methods")
    fun outputIsPinned() {
        // D4: the same entries give the same bytes on every platform.
        val files = methods.map { zipFile("${it.name}.bin", data, it) { modificationTime = 1_700_000_000 } }
        assertEquals(GOLDEN, sha256(ZipWriter.write(files, Codecs.REGISTRY)))
    }

    @Test
    @Feature("zip", "write-entries")
    fun entrySpecsKeepWhatZipHolds() {
        val entries = listOf(
            EntrySpec.directory("dir") { mode = 0x1ED; lastModified = ArchiveTime(1_600_000_000) },
            EntrySpec.file("dir/a.txt", data) { mode = 0x1A4; comment = "note" },
            EntrySpec.symbolicLink("dir/link", "a.txt"),
            EntrySpec("dir/b.txt") { data(ByteSource.of(data), data.size.toLong()); method = CodecId.STORE },
        )
        val zip = ZipWriter.write(entries)
        ZipReader(ByteArrayRandomAccessSource(zip)).use { reader ->
            val listed = reader.entries()
            assertEquals(listOf("dir/", "dir/a.txt", "dir/link", "dir/b.txt"), listed.map { it.name })
            assertEquals(0x41ED, listed[0].unixMode)
            assertEquals(1_600_000_000, listed[0].lastModifiedEpochSeconds)
            assertEquals(EntryType.SYMBOLIC_LINK, listed[2].type)
            assertEquals("a.txt", reader.read(listed[2]).decodeToString())
            assertEquals("note", listed[1].comment)
            assertContentEquals(data, reader.read(listed[3]))
        }
        assertFailsWith<io.github.yuroyami.archivekodec.base.ArchiveFormatException> { ZipWriter.write(listOf(EntrySpec.hardLink("h", "a"))) }
        val owned = EntrySpec.file("a", data) { uid = 1000; ownerName = "me" }
        ZipWriter.write(listOf(owned))
        assertFailsWith<io.github.yuroyami.archivekodec.base.ArchiveFormatException> { ZipWriter.write(listOf(owned), ZipWriteOptions { strict = true }) }
    }

    private companion object {
        const val GOLDEN = "baf43b2428c4cf0e7e939986a64a0b507fa0a6ad1503996927750e5ae700a465"
    }
}
