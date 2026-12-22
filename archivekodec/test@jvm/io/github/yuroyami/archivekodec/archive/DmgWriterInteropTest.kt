package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.dmg.HfsWriteOptions
import io.github.yuroyami.archivekodec.archive.dmg.DmgWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.dmg.DmgWriter
import io.github.yuroyami.archivekodec.archive.dmg.HfsWriter
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What [DmgWriter] writes, read by the tools that read DMG on Linux, each check skipped when its
 * tools are not installed: `dmg2img` converts each compression (but LZFSE, which the packaged
 * `dmg2img` 1.6.7 skips) to the raw disk, whose GUID
 * partition table 7-Zip lists and whose volume `fsck.hfsplus -n -f` accepts; `7z x` extracts the
 * files from the image itself.
 */
class DmgWriterInteropTest {
    private val path = System.getenv("PATH").orEmpty().split(File.pathSeparator) + listOf("/sbin", "/usr/sbin")

    private fun tools(vararg names: String) = names.all { tool -> path.any { File(it, tool).canExecute() } }

    private fun tool(name: String): String = path.map { File(it, name) }.first { it.canExecute() }.path

    /** Run [command] in [dir] (7-Zip takes paths from \$PWD, so give it absolute ones). */
    private fun run(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true)
            .apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        val log = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(300, TimeUnit.SECONDS), "${command.joinToString(" ")} timed out")
        assertEquals(0, process.exitValue(), "${command.joinToString(" ")}: $log")
        return log
    }

    private val files = listOf(
        "a.txt" to LzxCabinet.sample(90_000, 1),
        "sub/noise.bin" to Random(2).nextBytes(1_300_000),
        "sub/zeros" to ByteArray(2_500_000),
        "sub/c.txt" to LzxCabinet.sample(600_000, 3),
    )

    private fun entries() = files.map { (name, data) -> EntrySpec.file(name, data) } +
        EntrySpec("link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "a.txt" }

    private val variants = mapOf(
        "zlib" to DmgWriteOptions.DEFAULT,
        "bzip2" to DmgWriteOptions { compression = CodecId.BZIP2 },
        "lzfse" to DmgWriteOptions { compression = Lzfse.ID },
        "raw" to DmgWriteOptions { compression = CodecId.STORE },
        "bare" to DmgWriteOptions { layout = DmgWriter.Layout.NONE; chunkSize = 128 * 1024 },
    )

    private fun <T> inTemp(block: (File) -> T): T {
        val work = Files.createTempDirectory("dmg-writer").toFile()
        try {
            return block(work)
        } finally {
            work.deleteTreeNoFollow()
        }
    }

    @Feature("dmg", "write")
    @Test
    fun dmg2imgConvertsAndTheDiskChecks() {
        if (!tools("dmg2img", "7z", "fsck.hfsplus")) return
        // dmg2img 1.6.7 as Debian builds it skips LZFSE chunks without a word; 7-Zip reads them.
        for ((label, options) in variants.filterKeys { it != "lzfse" }) inTemp { dir ->
            val hfs = HfsWriteOptions { volumeName = "Writer Test" }
            File(dir, "image.dmg").writeBytes(DmgWriter.writeVolume(entries(), hfs, options))
            run(dir, "dmg2img", "-i", "image.dmg", "-o", "disk.img")
            val disk = File(dir, "disk.img").readBytes()
            val volume = HfsWriter.write(entries(), hfs)
            if (options.layout == DmgWriter.Layout.GPT) {
                val listing = run(dir, "7z", "l", "-slt", "-tGPT", File(dir, "disk.img").path)
                assertTrue("Path = 0.disk image." in listing, "$label: $listing")
                assertContentEquals(volume, disk.copyOfRange(40 * 512, 40 * 512 + volume.size), label)
                assertEquals(40 * 512 + volume.size + 33 * 512, disk.size, label)
                File(dir, "volume.img").writeBytes(disk.copyOfRange(40 * 512, 40 * 512 + volume.size))
            } else {
                assertContentEquals(volume, disk, label)
                File(dir, "volume.img").writeBytes(disk)
            }
            val log = run(dir, tool("fsck.hfsplus"), "-n", "-f", "volume.img")
            assertTrue("appears to be OK" in log, "$label: $log")
        }
    }

    @Feature("dmg", "write")
    @Test
    fun sevenZipExtractsTheFiles() {
        if (!tools("7z")) return
        for ((label, options) in variants) inTemp { dir ->
            File(dir, "image.dmg").writeBytes(DmgWriter.writeVolume(entries(), options = options))
            run(dir, "7z", "x", "-y", "-o${File(dir, "out").path}", File(dir, "image.dmg").path)
            val root = File(dir, "out").walkTopDown().first { File(it, "a.txt").isFile }
            for ((name, data) in files) assertContentEquals(data, File(root, name).readBytes(), "$label: $name")
        }
    }
}
