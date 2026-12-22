package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.dmg.DmgReader
import io.github.yuroyami.archivekodec.archive.dmg.HfsReader
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * DMG and HFS+ against the tools that read them on Linux. [HfsSample]'s volume (HFS+, HFSX and
 * 512-byte blocks) passes `fsck.hfsplus -n -f` and reads here as `7z x` extracts it, but for
 * what 7-Zip does not do: it leaves hard links empty, and 7-Zip 23.01 does not read LZFSE
 * `decmpfs` files (at most the four LZFSE and LZVN files may fail in 7-Zip). Images of it with zlib, bzip2, ADC, raw and mixed chunks convert with `dmg2img` to the
 * partitions read here, and extract with `7z x` to the same files; with LZFSE chunks that
 * `lzfse -encode` wrote, they read as the volume does. Empty volumes that `mkfs.hfsplus` makes,
 * plain, journaled and case-sensitive, list no files.
 *
 * Each check runs when its tools are on the PATH. With ARCHIVEKODEC_DIFFERENTIAL=1, as in CI's
 * differential job, a missing tool fails it.
 */
class DmgInteropTest {
    private val path = System.getenv("PATH").split(File.pathSeparator) + listOf("/sbin", "/usr/sbin")

    private fun tools(vararg names: String): Boolean {
        val missing = names.filter { tool -> path.none { File(it, tool).canExecute() } }
        if (missing.isNotEmpty() && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("$missing not installed")
        if (missing.isNotEmpty()) println("Skipped a DMG check: $missing not installed")
        return missing.isEmpty()
    }

    private fun tool(name: String): String = path.map { File(it, name) }.first { it.canExecute() }.path

    /** Run [command] in [dir]; its output. It must exit with 0 unless [anyExit]. */
    private fun run(dir: File, vararg command: String, anyExit: Boolean = false): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(300, TimeUnit.SECONDS), "${command.joinToString(" ")} timed out")
        if (!anyExit) assertEquals(0, process.exitValue(), "${command.joinToString(" ")}: $log")
        return log
    }

    /** `7z x` [file] to [out]; the paths it reported an error for, such as an unsupported method. */
    private fun sevenZip(work: File, file: File, out: File): Set<String> =
        run(work, "7z", "x", "-y", "-o${out.path}", file.path, anyExit = true).lines()
            .filter { it.startsWith("ERROR:") && it.contains(" : ") }
            .map { it.substringAfterLast(" : ").trim().substringAfter('/') }.toSet()

    private fun <T> inTemp(block: (File) -> T): T {
        val work = Files.createTempDirectory("archivekodec-dmg").toFile()
        try {
            return block(work)
        } finally {
            work.deleteTreeNoFollow()
        }
    }

    private fun image(volume: ByteArray, encode: (Int, ByteArray) -> Pair<Long, ByteArray>?): ByteArray {
        val writer = UdifWriter(encode = encode)
        writer.partition("Protective Master Boot Record (MBR : 0)", mbr)
        writer.partition("disk image (Apple_HFS : 1)", volume)
        writer.partition("(Apple_Free : 2)", ByteArray(512 * 10))
        return writer.build()
    }

    private val mbr = ByteArray(512).also { it[510] = 0x55; it[511] = 0xAA.toByte(); it[0x1C2] = 0xAF.toByte() }

    /**
     * Compare what [reader] lists with what `7z x` extracted to [out], but for what 7-Zip does
     * not do: hard links, and the files it reported [errors] for (LZFSE in 7-Zip 23.01).
     */
    private fun assertSameAs7z(reader: ArchiveReader, out: File, errors: Set<String>, what: String) {
        val root = out.listFiles()!!.singleOrNull { it.isDirectory } ?: out
        val entries = reader.entries().filter { !it.isDirectory }
        val skipped = setOf("hard-a", "dir/hard-b") + errors + errors.map { "$it:rsrc" }
        assertTrue(errors.size <= 4, "$what: 7z failed on $errors")
        for (entry in entries) {
            if (entry.name in skipped) continue
            val file = File(root, entry.name)
            val data = reader.read(entry)
            if (entry.isSymbolicLink && Files.isSymbolicLink(file.toPath())) {
                assertEquals(Files.readSymbolicLink(file.toPath()).toString(), entry.linkTarget, "$what ${entry.name}")
            } else {
                assertContentEquals(file.readBytes(), data, "$what ${entry.name}")
            }
        }
        val names = entries.map { it.name }.toSet()
        for (file in root.walk().filter { !it.isDirectory }) {
            val name = file.relativeTo(root).invariantSeparatorsPath
            if (name.startsWith("[HFS+ Private Data]") || name.contains(":com.apple.") || name.contains(":user.") || name in skipped) continue
            assertTrue(name in names, "$what: 7z extracted $name")
        }
    }

    @Feature("hfs", "catalog")
    @Feature("hfs", "extents")
    @Feature("hfs", "resource-forks")
    @Feature("hfs", "decmpfs")
    @Feature("hfs", "hfsx-wrapper")
    @Test
    fun volumesPassFsckAndReadAs7zExtracts() {
        if (!tools("7z", "fsck.hfsplus")) return
        inTemp { work ->
            for ((what, volume) in listOf("hfs+" to HfsSample.volume(), "hfsx" to HfsSample.volume(hfsx = true), "512" to HfsSample.volume(blockSize = 512))) {
                val file = File(work, "$what.img").apply { writeBytes(volume) }
                run(work, tool("fsck.hfsplus"), "-n", "-f", file.path)
                val out = File(work, "x-$what").apply { mkdirs() }
                val errors = sevenZip(work, file, out)
                ArchiveKodec.open(ByteArrayRandomAccessSource(volume)).use { assertEquals(ArchiveFormat.HFS, it.format) }
                HfsReader(ByteArrayRandomAccessSource(volume)).use { assertSameAs7z(it, out, errors, what) }
            }
        }
    }

    @Feature("hfs", "catalog")
    @Test
    fun mkfsVolumesListNoFiles() {
        if (!tools("mkfs.hfsplus")) return
        inTemp { work ->
            for (options in listOf(emptyList(), listOf("-J"), listOf("-s"), listOf("-J", "-s"))) {
                val file = File(work, "mkfs.img")
                file.delete()
                java.io.RandomAccessFile(file, "rw").use { it.setLength(8L shl 20) }
                run(work, tool("mkfs.hfsplus"), *options.toTypedArray(), "-v", "Kodec", file.path)
                val bytes = file.readBytes()
                assertEquals(ArchiveFormat.HFS, io.github.yuroyami.archivekodec.Magic.sniff(bytes), "$options")
                HfsReader(ByteArrayRandomAccessSource(bytes)).use { assertEquals(emptyList(), it.entries(), "$options") }
            }
        }
    }

    @Feature("dmg", "chunks")
    @Feature("dmg", "partitions")
    @Feature("dmg", "hfs")
    @Test
    fun imagesConvertAsDmg2imgAndExtractAs7z() {
        if (!tools("7z", "dmg2img")) return
        val volume = HfsSample.volume()
        val chunks: List<Pair<String, (Int, ByteArray) -> Pair<Long, ByteArray>?>> = listOf(
            "zlib" to { _, data -> 0x80000005L to Codecs.ZLIB.compress(data) },
            "bzip2" to { _, data -> 0x80000006L to Codecs.BZIP2.compress(data) },
            "adc" to { _, data -> 0x80000004L to AppleTestCodecs.adc(data) },
            "raw" to { _, _ -> null },
            "mixed" to { i, data ->
                when (i % 4) {
                    0 -> 0x80000005L to Codecs.ZLIB.compress(data)
                    1 -> 0x80000004L to AppleTestCodecs.adc(data)
                    2 -> null
                    else -> 0x80000006L to Codecs.BZIP2.compress(data)
                }
            },
        )
        inTemp { work ->
            for ((what, encode) in chunks) {
                val bytes = image(volume, encode)
                val file = File(work, "$what.dmg").apply { writeBytes(bytes) }
                val raw = File(work, "$what.raw")
                run(work, "dmg2img", "-i", file.path, "-o", raw.path)
                assertContentEquals(mbr + volume + ByteArray(512 * 10), raw.readBytes(), what)
                val out = File(work, "x-$what").apply { mkdirs() }
                val errors = sevenZip(work, file, out)
                ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)).use { assertEquals(ArchiveFormat.DMG, it.format) }
                DmgReader(ByteArrayRandomAccessSource(bytes)).use { assertSameAs7z(it, out, errors, what) }
            }
        }
    }

    @Feature("dmg", "chunks")
    @Test
    fun lzfseChunksReadAsTheVolume() {
        if (!tools("lzfse")) return
        val volume = HfsSample.volume()
        inTemp { work ->
            val bytes = image(volume) { i, data ->
                val input = File(work, "$i.in").apply { writeBytes(data) }
                val output = File(work, "$i.lzfse")
                run(work, "lzfse", "-encode", "-i", input.path, "-o", output.path)
                0x80000007L to output.readBytes()
            }
            HfsReader(ByteArrayRandomAccessSource(volume)).use { hfs ->
                DmgReader(ByteArrayRandomAccessSource(bytes)).use { dmg ->
                    val expected = hfs.entries().filter { !it.isDirectory }
                    assertEquals(expected.map { it.name }, dmg.entries().filter { !it.isDirectory }.map { it.name })
                    for (entry in expected) assertContentEquals(hfs.read(entry), dmg.read(dmg.entries().first { it.name == entry.name }), entry.name)
                }
            }
        }
    }
}
