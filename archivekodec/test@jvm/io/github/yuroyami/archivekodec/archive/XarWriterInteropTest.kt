package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.xar.XarWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.xar.XarWriter
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What [XarWriter] writes, read by bsdtar (libarchive) and 7-Zip, each skipped when it is not
 * installed (no `xar` tool is packaged for Linux). bsdtar lists the modes, owners, sizes, links
 * and devices and extracts files, links and their times; 7-Zip tests every checksum and extracts
 * the files of archives without links or devices, which it refuses whoever wrote them, and
 * without XML entities in names, which it does not decode. bsdtar reads no LZFSE data and no
 * SHA-256 table checksum, and 7-Zip no xz or LZFSE data, so LZFSE members are read back by
 * [io.github.yuroyami.archivekodec.archive.xar.XarReader] alone (XarWriterTest), whose LZFSE
 * encoder writes what `lzfse -encode` writes.
 */
class XarWriterInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private val files = listOf(
        "a.txt" to LzxCabinet.sample(90_000, 1),
        "sub/b.bin" to Random(2).nextBytes(25_000),
        "sub/deeper/c.txt" to LzxCabinet.sample(300_000, 3),
        "empty.txt" to ByteArray(0),
        "odd <&> name.txt" to "xml\n".encodeToByteArray(),
    )

    private fun entries(): List<EntrySpec> = files.mapIndexed { i, (name, data) ->
        EntrySpec(name) {
            data(data)
            lastModified = ArchiveTime(1_650_000_000L + 3600L * i)
            mode = if (i == 1) 0x1ED else 0x1A4
            uid = 1000
            gid = 100
            ownerName = "alice"
            groupName = "users"
        }
    } + listOf(
        EntrySpec("empty dir/") { type = EntryType.DIRECTORY; mode = 0x1C0; lastModified = ArchiveTime(1_640_000_000L) },
        EntrySpec("link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "sub/deeper/c.txt" },
        EntrySpec("sub/hard") { type = EntryType.HARD_LINK; linkTarget = "sub/b.bin" },
        EntrySpec("dev/null") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3; mode = 0x1B6 },
    )

    private val variants = mapOf(
        "zlib" to XarWriteOptions.DEFAULT,
        "store" to XarWriteOptions { compression = CodecId.STORE },
        "bzip2" to XarWriteOptions { compression = CodecId.BZIP2 },
        "xz-sha256" to XarWriteOptions { compression = CodecId.XZ; checksum = "sha256" },
        "md5" to XarWriteOptions { checksum = "md5" },
        "lzfse" to XarWriteOptions { compression = Lzfse.ID },
    )

    private fun run(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true)
            .apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        val log = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")}: $log")
        return log
    }

    private fun assertFiles(dir: File, label: String) {
        for ((name, data) in files) assertContentEquals(data, File(dir, name).readBytes(), "$label: $name")
    }

    @Feature("xar", "write")
    @Test
    fun bsdtarListsAndExtractsWhatTheWriterWrites() {
        if (!onPath("bsdtar")) return println("Skipped the XAR writer check: bsdtar is not installed")
        // libarchive reads no LZFSE, and no table checksum but SHA-1 and MD5 (header algorithms 1
        // and 2, not SHA-256's 3).
        val readable = variants - "lzfse" - "xz-sha256" + ("xz" to XarWriteOptions { compression = CodecId.XZ })
        for ((label, options) in readable) {
            val dir = Files.createTempDirectory("archivekodec-xar").toFile()
            try {
                File(dir, "out.xar").writeBytes(XarWriter.write(entries(), options))
                val listing = run(dir, "bsdtar", "-tvf", "out.xar")
                assertTrue(Regex("""-rwxr-xr-x\s+\d+\s+alice\s+users\s+25000 .* sub/b\.bin""").containsMatchIn(listing), "$label: $listing")
                assertTrue(Regex("""drwx------ .* empty dir/?""").containsMatchIn(listing), "$label: $listing")
                assertTrue("link -> sub/deeper/c.txt" in listing, "$label: $listing")
                assertTrue("sub/hard link to sub/b.bin" in listing, "$label: $listing")
                // libarchive reads no <device> numbers (it lists 0,0 for the archives its own writer makes).
                assertTrue(Regex("""crw-rw-rw- .* dev/null""").containsMatchIn(listing), "$label: $listing")
                val out = File(dir, "x").apply { mkdir() }
                run(out, "bsdtar", "-xf", "../out.xar", "--exclude", "dev")
                assertFiles(out, label)
                assertEquals("sub/deeper/c.txt", Files.readSymbolicLink(File(out, "link").toPath()).toString())
                val b = File(out, "sub/b.bin").toPath()
                assertEquals(Files.getAttribute(b, "unix:ino"), Files.getAttribute(File(out, "sub/hard").toPath(), "unix:ino"), "$label: one inode")
                assertTrue(PosixFilePermission.OTHERS_EXECUTE in Files.getPosixFilePermissions(b, LinkOption.NOFOLLOW_LINKS))
                assertEquals(1_650_000_000L * 1000, File(out, "a.txt").lastModified(), "$label: time")
                assertEquals(1_650_000_000L * 1000 + 4 * 3_600_000L, File(out, "odd <&> name.txt").lastModified())
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }

    @Feature("xar", "write")
    @Test
    fun sevenZipTestsAndExtractsWhatTheWriterWrites() {
        if (!onPath("7z")) return println("Skipped the XAR writer check: 7z is not installed")
        // 7-Zip decodes stored, gzip and bzip2 data alone (not xz or LZFSE), but every checksum.
        val readable = variants - "lzfse" - "xz-sha256" + ("sha256" to XarWriteOptions { checksum = "sha256" }) +
            ("sha512" to XarWriteOptions { checksum = "sha512" })
        for ((label, options) in readable) {
            val dir = Files.createTempDirectory("archivekodec-xar").toFile()
            try {
                // 7-Zip 23.01 opens no archive with an entry typed other than file or directory
                // (it refuses libarchive's and xar's links and devices alike).
                // Nor does it decode entities in names, so "odd <&> name.txt" is left out.
                val plain = entries().filter { (it.type == EntryType.FILE || it.type == EntryType.DIRECTORY) && '<' !in it.name }
                File(dir, "out.xar").writeBytes(XarWriter.write(plain, options))
                val test = run(dir, "7z", "t", "out.xar")
                assertTrue("Everything is Ok" in test, "$label: $test")
                val out = File(dir, "x").apply { mkdir() }
                run(out, "7z", "x", "-y", "../out.xar")
                for ((name, data) in files) if ('<' !in name) assertContentEquals(data, File(out, name).readBytes(), "$label: $name")
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }
}
