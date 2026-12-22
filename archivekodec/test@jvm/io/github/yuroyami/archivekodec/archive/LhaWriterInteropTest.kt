package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.lha.LhaWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.lha.LhaWriter
import io.github.yuroyami.archivekodec.codec.CodecId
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
 * What [LhaWriter] writes, read by Lhasa's `lha` and by bsdtar (libarchive), each skipped when it
 * is not installed: `lha t` checks every member's CRC-16, and `lha x` and `bsdtar -x` extract the
 * files, directories and symbolic links with their modes and times, for each method at each
 * header level. A UTF-8 name is checked in bsdtar's listing, since the JVM may not open it.
 */
class LhaWriterInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private val files = listOf(
        "a.txt" to LzxCabinet.sample(90_000, 1),
        "sub/b.bin" to Random(2).nextBytes(25_000),
        "sub/deeper/c.txt" to LzxCabinet.sample(300_000, 3),
        "empty.txt" to ByteArray(0),
        "zeros" to ByteArray(200_000),
        "odd & name.txt" to "text\n".repeat(500).encodeToByteArray(),
    )

    private fun entries(): List<EntrySpec> = listOf(
        EntrySpec("sub/") { type = EntryType.DIRECTORY; mode = 0x1ED; lastModified = ArchiveTime(1_640_000_000L) },
        EntrySpec("sub/deeper/") { type = EntryType.DIRECTORY; mode = 0x1ED; lastModified = ArchiveTime(1_640_000_000L) },
    ) + files.mapIndexed { i, (name, data) ->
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
        EntrySpec("sub/up") { type = EntryType.SYMBOLIC_LINK; linkTarget = "../a.txt" },
        // Checked in listings only: the JVM's file names may not be UTF-8.
        EntrySpec("ünïcödé.txt") { data("utf-8\n".encodeToByteArray()) },
    )

    private val variants = mapOf(
        "lh5" to LhaWriteOptions.DEFAULT,
        "lh6" to LhaWriteOptions { method = LhaWriter.LH6 },
        "lh7" to LhaWriteOptions { method = LhaWriter.LH7 },
        "lh0" to LhaWriteOptions { method = CodecId.STORE },
        "lh5 level 1" to LhaWriteOptions { headerLevel = 1 },
        "lh7 level 1" to LhaWriteOptions { method = LhaWriter.LH7; headerLevel = 1 },
        "lh6 level 0" to LhaWriteOptions { method = LhaWriter.LH6; headerLevel = 0 },
    )

    private fun run(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true)
            .apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        val log = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")}: $log")
        return log
    }

    private fun check(dir: File, label: String) {
        files.forEachIndexed { i, (name, data) ->
            val file = File(dir, name)
            assertContentEquals(data, file.readBytes(), "$label: $name")
            assertEquals(1_650_000_000L + 3600L * i, file.lastModified() / 1000, "$label: $name time")
            val permissions = Files.getPosixFilePermissions(file.toPath())
            assertEquals(i == 1, PosixFilePermission.OWNER_EXECUTE in permissions, "$label: $name mode")
        }
        assertTrue(File(dir, "empty dir").isDirectory, "$label: empty dir")
        assertEquals("sub/deeper/c.txt", Files.readSymbolicLink(File(dir, "link").toPath()).toString(), label)
        assertEquals("../a.txt", Files.readSymbolicLink(File(dir, "sub/up").toPath()).toString(), label)
        assertTrue(Files.isRegularFile(File(dir, "sub/up").toPath()), "$label: the link resolves")
        assertTrue(Files.isSymbolicLink(File(dir, "link").toPath()) && !Files.isDirectory(File(dir, "link").toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Feature("lha", "write")
    @Test
    fun lhasaTestsAndExtractsWhatTheWriterWrites() {
        if (!onPath("lha")) return println("Skipped the LHA writer check: lha is not installed")
        for ((label, options) in variants) {
            val dir = Files.createTempDirectory("lha-writer").toFile()
            try {
                val archive = File(dir, "out.lzh")
                archive.writeBytes(LhaWriter.write(entries(), options))
                // lha t prints each name with its bytes past ASCII as '?'.
                val test = run(dir, "lha", "t", archive.path)
                assertEquals(files.size + 1, Regex("- Tested").findAll(test).count(), "$label: $test")
                val into = File(dir, "x").also { it.mkdir() }
                run(into, "lha", "xq", archive.path)
                check(into, "$label (lha)")
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }

    @Feature("lha", "write")
    @Test
    fun bsdtarListsAndExtractsWhatTheWriterWrites() {
        if (!onPath("bsdtar")) return println("Skipped the LHA writer check: bsdtar is not installed")
        for ((label, options) in variants) {
            val dir = Files.createTempDirectory("lha-writer").toFile()
            try {
                val archive = File(dir, "out.lzh")
                archive.writeBytes(LhaWriter.write(entries(), options))
                val listing = run(dir, "bsdtar", "-tvf", archive.path)
                assertTrue("lrwxrwxrwx" in listing && "link -> sub/deeper/c.txt" in listing, "$label: $listing")
                assertTrue("ünïcödé.txt" in listing, "$label: $listing")
                if (options.headerLevel > 0) assertTrue("alice" in listing && "users" in listing, "$label: $listing")
                val into = File(dir, "x").also { it.mkdir() }
                run(into, "bsdtar", "-xpf", archive.path)
                check(into, "$label (bsdtar)")
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }
}
