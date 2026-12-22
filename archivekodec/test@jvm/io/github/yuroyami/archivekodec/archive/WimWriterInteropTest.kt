package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.wim.WimWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.wim.WimWriter
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What [WimWriter] writes, checked by wimlib-imagex (skipped when it is not installed): `verify`
 * passes, `apply` extracts every image file for file with its times, `dir --detailed` lists the
 * alternate data streams, and hard links come out as one inode. Every compression and chunk size
 * the writer offers, several images, deduplicated data and streamed entries.
 */
class WimWriterInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private val files = listOf(
        "a.txt" to LzxCabinet.sample(90_000, 1),
        "sub/b.bin" to Random(2).nextBytes(25_000),
        "sub/deeper/c.txt" to LzxCabinet.sample(300_000, 3),
        "sub/deeper/copy of c.txt" to LzxCabinet.sample(300_000, 3),
        "code.bin" to x86(120_000),
        "empty.txt" to ByteArray(0),
        "ünïcödé €.txt" to "unicode\n".encodeToByteArray(),
    )

    private fun entries(streamed: Boolean = false) = listOf(EntrySpec.directory("empty dir/")) + files.mapIndexed { i, (name, data) ->
        EntrySpec(name) {
            if (streamed) data(ByteSource.of(data), data.size.toLong()) else data(data)
            lastModified = ArchiveTime(1_650_000_000L + 3600L * i, 123_456_700)
            created = ArchiveTime(1_600_000_000L + i)
        }
    }

    private fun run(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true)
            .apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        val log = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")}: $log")
        // No integrity table is written, as wimlib-imagex capture writes none without --check, and
        // Linux has no named streams to apply them to.
        val allowed = listOf("does not contain integrity information", "Ignoring named data streams of 2 files")
        val warnings = log.lines().filter { line -> ("WARNING" in line || "ERROR" in line) && allowed.none { it in line } }
        assertTrue(warnings.isEmpty(), "${command.joinToString(" ")}: $log")
        return log
    }

    /** Whether this JVM can name files outside ASCII; without a UTF-8 locale it cannot. */
    private val unicodePaths = System.getProperty("sun.jnu.encoding").orEmpty().uppercase().replace("-", "") == "UTF8"

    private fun extracted(dir: File, label: String, expected: List<Pair<String, ByteArray>> = files) {
        for ((i, pair) in expected.withIndex()) {
            val (name, data) = pair
            if (!unicodePaths && name.any { it.code >= 0x80 }) continue
            val file = File(dir, name)
            assertContentEquals(data, file.readBytes(), "$label: $name")
            if (expected === files) {
                assertEquals(1_650_000_000_000L + 3_600_000L * i + 123, file.lastModified(), "$label: time of $name")
            }
        }
        assertTrue(File(dir, "empty dir").isDirectory, "$label: empty dir")
    }

    private val variants = mapOf(
        "stored" to WimWriteOptions { compression = CodecId.STORE },
        "lzx" to WimWriteOptions.DEFAULT,
        "lzx 2^15 level 1" to WimWriteOptions { level = 1 },
        "lzx 2^17 level 100" to WimWriteOptions { chunkSize = 1 shl 17; level = 100 },
        "lzx 2^21" to WimWriteOptions { chunkSize = 1 shl 21 },
        "xpress" to WimWriteOptions { compression = CodecId.XPRESS_HUFFMAN },
        "xpress 2^12 level 10" to WimWriteOptions { compression = CodecId.XPRESS_HUFFMAN; chunkSize = 1 shl 12; level = 10 },
        "xpress 2^16 level 80" to WimWriteOptions { compression = CodecId.XPRESS_HUFFMAN; chunkSize = 1 shl 16; level = 80 },
    )

    private inline fun inTemp(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("archivekodec-wimwrite").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Feature("wim", "write")
    @Test
    fun wimlibVerifiesAndAppliesEachCompression() {
        if (!onPath("wimlib-imagex")) return println("Skipped the WIM writer check: wimlib-imagex is not installed")
        for ((label, options) in variants) for (streamed in listOf(false, true)) inTemp { dir ->
            val name = "$label${if (streamed) " streamed" else ""}"
            File(dir, "in.wim").writeBytes(WimWriter.write(entries(streamed), options))
            run(dir, "wimlib-imagex", "verify", "in.wim")
            run(dir, "wimlib-imagex", "apply", "in.wim", "1", "out")
            extracted(File(dir, "out"), name)
            val listing = String(ProcessBuilder("wimlib-imagex", "dir", "in.wim", "1").directory(dir)
                .apply { environment()["LC_ALL"] = "C.UTF-8" }.start().inputStream.readBytes(), Charsets.UTF_8)
            assertTrue("/ünïcödé €.txt" in listing, "$name: the Unicode name in\n$listing")
            // The duplicate is stored once.
            val info = run(dir, "wimlib-imagex", "info", "in.wim", "--blobs")
            assertEquals(files.count { it.second.isNotEmpty() } - 1, Regex("Hash\\s*=").findAll(info).count() - 1, "$name: blobs (one metadata)\n$info")
        }
    }

    @Feature("wim", "write-images")
    @Test
    fun wimlibAppliesEachImage() {
        if (!onPath("wimlib-imagex")) return println("Skipped the WIM image check: wimlib-imagex is not installed")
        val second = listOf("readme.md" to "second image\n".encodeToByteArray(), "sub/b.bin" to files[1].second)
        val images = listOf(
            WimWriter.Image(entries(), "First", "the first image", ArchiveTime(1_700_000_000L)),
            WimWriter.Image(second.map { (n, d) -> EntrySpec.file(n, d) } + EntrySpec.directory("empty dir/"), "Second & <last>"),
        )
        for (options in listOf(WimWriteOptions.DEFAULT, WimWriteOptions { compression = CodecId.XPRESS_HUFFMAN })) inTemp { dir ->
            File(dir, "in.wim").writeBytes(WimWriter.writeImages(images, options))
            run(dir, "wimlib-imagex", "verify", "in.wim")
            val info = run(dir, "wimlib-imagex", "info", "in.wim")
            assertTrue(Regex("Image Count:\\s+2\\n").containsMatchIn(info), info)
            assertTrue("First" in info && "Second & <last>" in info && "the first image" in info, info)
            run(dir, "wimlib-imagex", "apply", "in.wim", "1", "one")
            extracted(File(dir, "one"), "image 1")
            run(dir, "wimlib-imagex", "apply", "in.wim", "Second & <last>", "two")
            extracted(File(dir, "two"), "image 2", second)
        }
    }

    @Feature("wim", "write-streams-links")
    @Test
    fun wimlibListsStreamsAndLinks() {
        if (!onPath("wimlib-imagex")) return println("Skipped the WIM stream check: wimlib-imagex is not installed")
        val entries = entries() + listOf(
            EntrySpec.file("a.txt:Zone.Identifier", "[ZoneTransfer]\r\nZoneId=3\r\n".encodeToByteArray()),
            EntrySpec.file("sub:folder stream", files[1].second),
            EntrySpec.hardLink("sub/link to a.txt", "a.txt"),
        )
        inTemp { dir ->
            File(dir, "in.wim").writeBytes(WimWriter.write(entries))
            run(dir, "wimlib-imagex", "verify", "in.wim")
            val listing = run(dir, "wimlib-imagex", "dir", "in.wim", "1", "--detailed")
            assertTrue("Zone.Identifier" in listing && "folder stream" in listing, listing)
            run(dir, "wimlib-imagex", "apply", "in.wim", "1", "out")
            extracted(File(dir, "out"), "streams and links")
            val a = File(dir, "out/a.txt").toPath()
            val link = File(dir, "out/sub/link to a.txt").toPath()
            assertEquals(Files.getAttribute(a, "unix:ino"), Files.getAttribute(link, "unix:ino"), "the hard link is one inode")
            assertEquals(2, Files.getAttribute(a, "unix:nlink"))
        }
    }

    /** wimlib's own capture of the same tree, which the writer's output should be close to in size. */
    @Test
    fun sizeIsCloseToWimlibs() {
        if (!onPath("wimlib-imagex")) return println("Skipped the WIM size check: wimlib-imagex is not installed")
        inTemp { dir ->
            val tree = File(dir, "tree")
            for ((name, data) in files) File(tree, name).apply { parentFile.mkdirs() }.writeBytes(data)
            for (label in listOf("LZX", "XPRESS")) {
                val options = if (label == "LZX") WimWriteOptions.DEFAULT else WimWriteOptions { compression = CodecId.XPRESS_HUFFMAN }
                run(dir, "wimlib-imagex", "capture", "tree", "ref.wim", "--compress=$label", "--no-acls")
                val ours = WimWriter.write(files.map { (n, d) -> EntrySpec.file(n, d) }, options).size
                val theirs = File(dir, "ref.wim").length()
                println("WIM $label: ours $ours bytes, wimlib's $theirs bytes, both at level 50")
                assertTrue(ours < theirs * 1.10, "$label: ours $ours against wimlib's $theirs")
                File(dir, "ref.wim").delete()
            }
        }
    }

    private fun x86(size: Int): ByteArray {
        val random = Random(9)
        val out = ByteArray(size)
        var i = 0
        while (i < size) {
            if (random.nextInt(4) == 0 && i + 5 <= size) {
                val relative = 4096 * random.nextInt(8) - (i + 5)
                out[i] = 0xE8.toByte()
                for (k in 0 until 4) out[i + 1 + k] = (relative ushr (8 * k)).toByte()
                i += 5
            } else {
                out[i++] = byteArrayOf(0x55, 0x48, 0x89.toByte(), 0xE5.toByte(), 0x5D, 0xC3.toByte())[random.nextInt(6)]
            }
        }
        return out
    }
}
