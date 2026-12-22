package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.dmg.HfsWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.dmg.HfsWriter
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What [HfsWriter] writes, checked by `fsck.hfsplus` (hfsprogs, Apple's `fsck_hfs`) and extracted
 * by 7-Zip (but for hard links, which it leaves empty), each skipped when it is not installed. `fsck.hfsplus` also checks the catalog's order,
 * which is how HfsNames' case folding was found: a folder holding a name for every character
 * that HFS+ stores as itself must be in Apple's order.
 */
class HfsWriterInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() } ||
        File("/usr/sbin/$tool").canExecute() || File("/sbin/$tool").canExecute()

    private fun tool(name: String) = listOf("/usr/sbin/$name", "/sbin/$name").firstOrNull { File(it).canExecute() } ?: name

    private val files = listOf(
        "a.txt" to LzxCabinet.sample(90_000, 1),
        "sub/b.bin" to Random(2).nextBytes(25_000),
        "sub/deeper/c.txt" to LzxCabinet.sample(300_000, 3),
        "empty.txt" to ByteArray(0),
        "Zeros" to ByteArray(200_000),
        "odd & name.txt" to "text\n".repeat(500).encodeToByteArray(),
    )

    private fun entries(): List<EntrySpec> = listOf(
        EntrySpec("sub/") { type = EntryType.DIRECTORY; mode = 0x1ED; lastModified = ArchiveTime(1_640_000_000L) },
    ) + files.mapIndexed { i, (name, data) ->
        EntrySpec(name) {
            data(data)
            lastModified = ArchiveTime(1_650_000_000L + 3600L * i)
            mode = if (i == 1) 0x1ED else 0x1A4
            uid = 1000
            gid = 100
            xattrs = if (i == 0) mapOf("user.note" to "hello".encodeToByteArray()) else emptyMap()
        }
    } + listOf(
        EntrySpec("a.txt:rsrc") { data(ByteArray(3000) { it.toByte() }) },
        EntrySpec("empty dir/") { type = EntryType.DIRECTORY; mode = 0x1C0 },
        EntrySpec("link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "sub/deeper/c.txt" },
        EntrySpec("sub/hard") { type = EntryType.HARD_LINK; linkTarget = "sub/b.bin" },
        EntrySpec("hard too") { type = EntryType.HARD_LINK; linkTarget = "sub/b.bin" },
        EntrySpec("dev/null") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 3; deviceMinor = 2 },
        EntrySpec("dev/fifo") { type = EntryType.FIFO },
    )

    private val variants = mapOf(
        "hfs+" to HfsWriteOptions.DEFAULT,
        "hfsx" to HfsWriteOptions { caseSensitive = true },
        "512" to HfsWriteOptions { blockSize = 512; volumeName = "Small Blocks" },
        "64k" to HfsWriteOptions { blockSize = 65536 },
        "sized" to HfsWriteOptions { size = 20L shl 20 },
    )

    private fun run(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true)
            .apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        val log = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")}: $log")
        return log
    }

    private fun fsck(dir: File, volume: ByteArray, label: String) {
        val image = File(dir, "volume.img")
        image.writeBytes(volume)
        val log = run(dir, tool("fsck.hfsplus"), "-n", "-f", image.path)
        assertTrue("appears to be OK" in log, "$label: $log")
    }

    @Feature("hfs", "write")
    @Test
    fun fsckAcceptsTheVolumes() {
        if (!onPath("fsck.hfsplus")) return
        val dir = Files.createTempDirectory("hfs-fsck").toFile()
        try {
            for ((label, options) in variants) fsck(dir, HfsWriter.write(entries(), options), label)
            fsck(dir, HfsWriter.write(emptyList()), "empty")
            // Catalogs of several levels.
            val many = (0 until 20_000).map { EntrySpec.file("d${it % 4}/File ${it.toString().padStart(5, '0')}", ByteArray(it % 5) { 1 }) }
            fsck(dir, HfsWriter.write(many), "many")
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Feature("hfs", "write")
    @Test
    fun namesAreInApplesOrder() {
        if (!onPath("fsck.hfsplus")) return
        val dir = Files.createTempDirectory("hfs-order").toFile()
        try {
            // Every character that is its own decomposition, each in a name of its own; the hex
            // suffix keeps names whose characters fold together apart, and orders them by fold.
            val names = (1..0xFFFD).map { it.toChar() }.filter { c ->
                // HFS+ keeps U+2000 to U+2FFF as they are, so the OHM, KELVIN and ANGSTROM signs,
                // which Java's NFD decomposes, are names of their own too.
                !c.isSurrogate() && c != '/' && c != ':' &&
                    (java.text.Normalizer.normalize("$c", java.text.Normalizer.Form.NFD) == "$c" || c in "\u2126\u212A\u212B")
            }.map { c -> "x$c%04X".format(c.code) } + listOf("x\uD83D\uDE00", "x\uD800\uDC00", "x\uDBFF\uDFFF", "x\uD83D\uDE01b")
            val specs = names.map { EntrySpec.file("all/$it", ByteArray(0)) }
            fsck(dir, HfsWriter.write(specs), "hfs+")
            fsck(dir, HfsWriter.write(specs, HfsWriteOptions { caseSensitive = true }), "hfsx")
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Feature("hfs", "write")
    @Test
    fun sevenZipExtractsTheFiles() {
        if (!onPath("7z")) return
        for ((label, options) in variants) {
            val dir = Files.createTempDirectory("hfs-7z").toFile()
            try {
                val image = File(dir, "volume.hfs")
                image.writeBytes(HfsWriter.write(entries(), options))
                run(dir, "7z", "x", "-y", "-oout", image.path)
                val root = File(dir, "out").listFiles()!!.singleOrNull { it.isDirectory && File(it, "a.txt").exists() } ?: File(dir, "out")
                // 7-Zip leaves hard links empty, and every name of a linked file is a link.
                for ((name, data) in files) if (name != "sub/b.bin") assertContentEquals(data, File(root, name).readBytes(), "$label: $name")
                for (name in listOf("sub/b.bin", "sub/hard", "hard too")) assertTrue(File(root, name).isFile, "$label: $name")
                assertEquals("sub/deeper/c.txt", Files.readSymbolicLink(File(root, "link").toPath()).toString(), label)
                assertTrue(File(root, "empty dir").isDirectory, label)
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }
}
