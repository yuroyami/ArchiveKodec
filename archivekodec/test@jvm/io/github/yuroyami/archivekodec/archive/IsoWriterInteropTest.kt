package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.iso.IsoWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [IsoWriter] images against the reference tools: xorriso 1.5 (`-osirrox` extraction and
 * `-report_el_torito`), bsdtar (libarchive), 7-Zip and isoinfo/isovfy (genisoimage). Each tool
 * missing is skipped. A file of 4.5 GiB, mostly zeros, goes through a sparse sink: in memory for
 * [IsoReader], and as a sparse file for the tools, which stream it to a digest, so no 4 GiB is
 * ever written to disk.
 */
class IsoWriterInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private val text = "The quick brown fox jumps over the lazy dog.\n".repeat(3000).encodeToByteArray()
    private val boot = ByteArray(4096) { (it % 251).toByte() }
    private val time = ArchiveTime(1_700_000_000)

    private fun entries(): List<EntrySpec> = listOf(
        EntrySpec.file("a.txt", text) { lastModified = time; mode = 0x1A4; uid = 1000; gid = 100 },
        EntrySpec.file("dir/b.bin", ByteArray(40_000) { (it * 7).toByte() }) { lastModified = ArchiveTime(1_600_000_000) },
        EntrySpec.file("dir/sub/c.txt", ByteArray(70_000) { 65 }),
        EntrySpec.file("empty.txt", ByteArray(0)),
        EntrySpec.directory("emptydir") { mode = 0x1C0 },
        EntrySpec.file("Mixed Case Name with a very long name that passes sixty four characters.txt", text.copyOf(100)),
        EntrySpec.file("long/" + "n".repeat(200) + ".txt", "long name".encodeToByteArray()),
        EntrySpec.symbolicLink("link", "dir/b.bin"),
        EntrySpec.symbolicLink("longlink", "x".repeat(300) + "/" + "y".repeat(200)),
        EntrySpec.hardLink("hard", "a.txt"),
        EntrySpec("fifo") { type = EntryType.FIFO },
        EntrySpec("chr") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3 },
        EntrySpec.file("z/zipped.txt", text) { method = CodecId.ZLIB },
        EntrySpec.file("z/zeros.bin", ByteArray(100_000)) { method = CodecId.ZLIB },
        EntrySpec.file("isolinux/isolinux.bin", boot),
        EntrySpec.file("isolinux/efi.img", ByteArray(5000) { 3 }),
        EntrySpec.file("a/b/c/d/e/f/g/h/i/deep.txt", "deep".encodeToByteArray()),
    )

    private val options = IsoWriteOptions {
        volumeId = "ARCHIVEKODEC"
        time = this@IsoWriterInteropTest.time
        boots = listOf(IsoWriter.Boot("isolinux/isolinux.bin", bootInfoTable = true), IsoWriter.Boot("isolinux/efi.img", IsoWriter.PLATFORM_EFI))
        bootCatalogPath = "isolinux/boot.cat"
    }

    private fun run(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")}: $log")
        return log
    }

    /** Run [command] and digest its standard output, as SHA-256 hex. */
    private fun digestOf(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        process.inputStream.use { input -> while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
        assertEquals(0, process.waitFor(), command.joinToString(" "))
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /** The files and links under [dir]: a digest of each file, the target of each link. */
    private fun tree(dir: File): Map<String, String> = dir.walkTopDown().filter { it != dir }.mapNotNull { file ->
        val path = file.toPath()
        val name = file.relativeTo(dir).invariantSeparatorsPath
        when {
            Files.isSymbolicLink(path) -> name to "-> " + Files.readSymbolicLink(path)
            file.isFile -> name to hex(MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
            else -> null
        }
    }.toMap()

    private fun assertSameTree(expected: Map<String, String>, actual: Map<String, String>, tool: String) {
        val differing = (expected.keys + actual.keys).filter { expected[it] != actual[it] }.sorted()
        assertTrue(differing.isEmpty(), "$tool differs at " + differing.joinToString { "$it: ${expected[it]?.take(16)} / ${actual[it]?.take(16)}" })
    }

    /** What [IsoReader] reads: the same map as [tree]. */
    private fun ours(image: ByteArray): Map<String, String> = IsoReader(ByteArrayRandomAccessSource(image)).use { reader ->
        reader.entries().filter { !it.isDirectory && (it.type == EntryType.FILE || it.type == EntryType.SYMBOLIC_LINK) }.associate {
            it.name to if (it.type == EntryType.SYMBOLIC_LINK) "-> " + it.linkTarget else hex(MessageDigest.getInstance("SHA-256").digest(reader.read(it)))
        }
    }

    @Test
    @Feature("iso9660", "write-rock-ridge")
    @Feature("iso9660", "write-joliet")
    @Feature("iso9660", "write-el-torito")
    @Feature("iso9660", "write-zisofs")
    fun xorrisoBsdtarAndSevenZipExtractWhatTheReaderReads() {
        val image = IsoWriter.write(entries(), options)
        val expected = ours(image)
        val scratch = Files.createTempDirectory("archivekodec-iso-writer").toFile()
        try {
            File(scratch, "x.iso").writeBytes(image)
            if (onPath("xorriso")) {
                run(scratch, "xorriso", "-osirrox", "on", "-indev", "x.iso", "-extract", "/", "xorriso")
                assertSameTree(expected, tree(File(scratch, "xorriso")), "xorriso")
                val modes = File(scratch, "xorriso").toPath()
                assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(modes.resolve("emptydir"))))
                assertEquals(1_600_000_000_000L, Files.getLastModifiedTime(modes.resolve("dir/b.bin")).toMillis())
                val report = run(scratch, "xorriso", "-indev", "x.iso", "-report_el_torito", "plain")
                assertTrue("El Torito cat path : /isolinux/boot.cat" in report, report)
                assertTrue("El Torito img path :   1  /isolinux/isolinux.bin" in report, report)
                assertTrue("El Torito img path :   2  /isolinux/efi.img" in report, report)
                assertTrue(report.lines().any { it.startsWith("El Torito boot img :   2  UEFI") }, report)
                // xorriso recognizes the table only when it checks out.
                assertTrue("El Torito img opts :   1  boot-info-table" in report, report)
                val listing = run(scratch, "xorriso", "-indev", "x.iso", "-find", "/", "-exec", "lsdl")
                assertTrue(Regex("""prw-r--r-- +1 0 +0 .*'/fifo'""").containsMatchIn(listing), listing)
                assertTrue(Regex("""crw-r--r-- +1 0 +0 +1,3 .*'/chr'""").containsMatchIn(listing), listing)
                assertTrue(Regex("""-rw-r--r-- +1 1000 +100 +135000 .*'/a.txt'""").containsMatchIn(listing), listing)
            } else println("Skipped the xorriso check: not installed")
            if (onPath("bsdtar")) {
                File(scratch, "bsdtar").mkdirs()
                // Devices need privileges to extract; everything else must come out.
                ProcessBuilder("bsdtar", "-x", "-f", "x.iso", "-C", "bsdtar", "--exclude", "chr").directory(scratch).start().waitFor()
                assertSameTree(expected, tree(File(scratch, "bsdtar")), "bsdtar")
                val listing = run(scratch, "bsdtar", "-tvf", "x.iso")
                assertTrue(Regex("""hard link to a.txt""").containsMatchIn(listing), listing)
            } else println("Skipped the bsdtar check: not installed")
            if (onPath("7z")) {
                // 7-Zip reads the Joliet tree: no Rock Ridge links or zisofs, and names cut at 64.
                run(scratch, "7z", "x", "-bd", "-y", "-o7z", "x.iso")
                val sevenZip = tree(File(scratch, "7z"))
                assertEquals(expected.getValue("a.txt"), sevenZip.getValue("a.txt"))
                assertEquals(expected.getValue("dir/sub/c.txt"), sevenZip.getValue("dir/sub/c.txt"))
                assertEquals(expected.getValue("isolinux/isolinux.bin"), sevenZip.getValue("[BOOT]/1-Boot-NoEmul.img"))
                assertEquals(expected.getValue("Mixed Case Name with a very long name that passes sixty four characters.txt"),
                    sevenZip.getValue("Mixed Case Name with a very long name that passes sixty four cha"))
            } else println("Skipped the 7z check: not installed")
            if (onPath("isoinfo")) {
                val info = run(scratch, "isoinfo", "-d", "-i", "x.iso")
                for (line in listOf("Volume id: ARCHIVEKODEC", "El Torito VD version 1 found", "Joliet with UCS level 3 found",
                    "Rock Ridge signatures version 1 found", "Boot media 0 (No Emulation Boot)")) assertTrue(line in info, info)
                val rock = run(scratch, "isoinfo", "-R", "-l", "-i", "x.iso")
                assertTrue(Regex("""lrwxrwxrwx +1 +0 +0 +0 .* link -> dir/b.bin""").containsMatchIn(rock), rock)
                if (onPath("isovfy")) assertTrue("No errors found" in run(scratch, "isovfy", "x.iso"))
            } else println("Skipped the isoinfo check: not installed")
        } finally {
            scratch.deleteTreeNoFollow()
        }
    }

    /** 4.5 GiB of zeros with 16 marker bytes at the start of each GiB and at the end. */
    private class Pattern(val size: Long) : ByteSource {
        private var position = 0L
        private fun at(p: Long): Byte = if (p % GIB < 16 || p >= size - 16) ((p shr 30) + 1 + (p and 15)).toByte() else 0
        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= size) return -1
            val n = minOf(length.toLong(), size - position).toInt()
            into.fill(0, offset, offset + n)
            var gib = position - position % GIB
            while (gib < position + n) {
                for (p in maxOf(position, gib) until minOf(position + n, gib + 16)) into[offset + (p - position).toInt()] = at(p)
                gib += GIB
            }
            for (p in maxOf(position, size - 16) until position + n) into[offset + (p - position).toInt()] = at(p)
            position += n
            return n
        }
    }

    /** Keeps the non-zero 2 KiB sectors only, and reads the rest as zeros. */
    private class SparseImage : RandomAccessSink, RandomAccessSource {
        val sectors = HashMap<Long, ByteArray>()
        override var size = 0L
        override fun close() {}
        override fun write(offset: Long, bytes: ByteArray, from: Int, length: Int) {
            var i = 0
            while (i < length) {
                val at = offset + i
                val sector = at / 2048
                val n = minOf(length - i, (2048 - at % 2048).toInt())
                var zero = true
                for (k in from + i until from + i + n) if (bytes[k].toInt() != 0) { zero = false; break }
                if (!zero || sector in sectors) {
                    bytes.copyInto(sectors.getOrPut(sector) { ByteArray(2048) }, (at % 2048).toInt(), from + i, from + i + n)
                }
                i += n
            }
            size = maxOf(size, offset + length)
        }
        override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
            if (length == 0) return 0
            if (offset >= size) return -1
            val n = minOf(length.toLong(), size - offset).toInt()
            var i = 0
            while (i < n) {
                val at = offset + i
                val m = minOf(n - i, (2048 - at % 2048).toInt())
                val sector = sectors[at / 2048]
                if (sector == null) into.fill(0, intoOffset + i, intoOffset + i + m) else sector.copyInto(into, intoOffset + i, (at % 2048).toInt(), (at % 2048).toInt() + m)
                i += m
            }
            return n
        }
        fun writeTo(file: File) = RandomAccessFile(file, "rw").use { out ->
            out.setLength(0)
            for ((sector, bytes) in sectors) { out.seek(sector * 2048); out.write(bytes) }
            out.setLength(size)
        }
    }

    private fun digest(source: ByteSource): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        while (true) { val n = source.read(buffer, 0, buffer.size); if (n < 0) break; digest.update(buffer, 0, n) }
        return hex(digest.digest())
    }

    @Test
    @Feature("iso9660", "write-multi-extent")
    fun aFileOfFourAndAHalfGibibytesTakesTwoExtents() {
        val size = 4L * GIB + GIB / 2
        val expected = digest(Pattern(size))
        val image = SparseImage()
        val entries = listOf(
            EntrySpec.file("small.txt", "before".encodeToByteArray()),
            EntrySpec("big/big.bin") { data(Pattern(size), size) },
            EntrySpec.hardLink("big/again.bin", "big/big.bin"),
            EntrySpec.file("z.txt", "after".encodeToByteArray()),
        )
        val total = IsoWriter.write(entries, image, IsoWriteOptions { time = ArchiveTime(1_700_000_000) })
        assertEquals(image.size, total)
        val limits = ArchiveLimits { maxUncompressedBytes = Long.MAX_VALUE; maxCompressionRatio = Int.MAX_VALUE }
        IsoReader(image, limits).use { reader ->
            val listed = reader.entries().associateBy { it.name }
            assertEquals(listOf("big/", "big/again.bin", "big/big.bin", "small.txt", "z.txt"), reader.entries().map { it.name })
            for (name in listOf("big/big.bin", "big/again.bin")) {
                val digest = MessageDigest.getInstance("SHA-256")
                assertEquals(size, reader.read(listed.getValue(name), ByteSink { b, o, l -> digest.update(b, o, l) }, limits))
                assertEquals(expected, hex(digest.digest()), name)
            }
            assertContentEquals("after".encodeToByteArray(), reader.read(listed.getValue("z.txt")))
        }
        val tools = listOf("isoinfo", "bsdtar", "7z", "xorriso").filter(::onPath)
        if (tools.isEmpty()) return println("Skipped the tool checks of the 4.5 GiB image: none installed")
        val scratch = Files.createTempDirectory("archivekodec-iso-big").toFile()
        try {
            image.writeTo(File(scratch, "big.iso")) // sparse: a few hundred KiB on disk
            if ("isoinfo" in tools) {
                val listing = run(scratch, "isoinfo", "-l", "-i", "big.iso")
                // Two records for each name: 4 GiB - 2048 bytes with the multi-extent flag, then the rest.
                assertEquals(4, Regex("""BIG\.BIN;1|AGAIN\.BIN;1""").findAll(listing).count(), listing)
                assertTrue("4294965248" in listing && (size - 4294965248L).toString() in listing, listing)
            }
            if ("bsdtar" in tools) assertEquals(expected, digestOf(scratch, "bsdtar", "-x", "-O", "-f", "big.iso", "big/again.bin"), "bsdtar")
            if ("7z" in tools) assertEquals(expected, digestOf(scratch, "7z", "x", "-so", "big.iso", "big/big.bin"), "7z")
            if ("xorriso" in tools) {
                val listing = run(scratch, "xorriso", "-indev", "big.iso", "-find", "/big", "-exec", "lsdl")
                assertEquals(2, Regex(""" $size .*'/big/(big|again)\.bin'""").findAll(listing).count(), listing)
            }
        } finally {
            scratch.deleteTreeNoFollow()
        }
    }

    private companion object {
        const val GIB = 1L shl 30
    }
}
