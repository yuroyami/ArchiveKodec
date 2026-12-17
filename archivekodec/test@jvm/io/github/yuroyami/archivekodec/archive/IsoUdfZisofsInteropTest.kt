package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * zisofs and UDF images that installed tools write, read back by [IsoReader]: xorriso's zisofs
 * versions 1 and 2 against the files and against `xorriso -osirrox on -extract`, and
 * genisoimage's UDF bridge images against the files and against `7z x`. Each check is skipped
 * when its tool is not installed.
 */
class IsoUdfZisofsInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private fun run(dir: File, vararg command: String) {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")}: $log")
    }

    /** A small tree of compressible, incompressible, empty and exact-block files. */
    private fun tree(root: File): Map<String, ByteArray> {
        val random = Random(31)
        val files = mapOf(
            "text.txt" to (0 until 3000).joinToString("") { "line $it of some compressible text\n" }.encodeToByteArray(),
            "zeros.bin" to ByteArray(200_000),
            "d/rand.bin" to random.nextBytes(3000),
            "d/e/small.txt" to "hi\n".encodeToByteArray(),
            "exact.bin" to ByteArray(65_536) { (it * 7 % 251).toByte() },
            "big.bin" to ByteArray(1_500_000) { if (it % 4096 < 64) random.nextInt(256).toByte() else (it / 4096).toByte() },
            "empty.txt" to ByteArray(0),
        )
        for ((name, data) in files) File(root, name).apply { parentFile.mkdirs(); writeBytes(data) }
        return files
    }

    /** Every file of [image] read whole and streamed, by name. */
    private fun files(image: ByteArray, udf: Boolean = true): Map<String, ByteArray> =
        IsoReader(ByteArrayRandomAccessSource(image), ArchiveNameDecoder.UTF8, ArchiveLimits.DEFAULT, udf).use { reader ->
            reader.entries().filter { !it.isDirectory && !it.isSymbolicLink }.associate { entry ->
                val whole = reader.read(entry)
                val out = ByteArrayOutputStream()
                assertEquals(entry.size, reader.read(entry, ByteSink { b, o, n -> out.write(b, o, n) }, ArchiveLimits.DEFAULT))
                assertContentEquals(whole, out.toByteArray(), entry.name)
                entry.name to whole
            }
        }

    private fun extracted(root: File): Map<String, ByteArray> =
        root.walk().filter { it.isFile }.associate { it.relativeTo(root).invariantSeparatorsPath to it.readBytes() }

    private fun assertSameFiles(expected: Map<String, ByteArray>, actual: Map<String, ByteArray>, what: String) {
        assertEquals(expected.keys.sorted(), actual.keys.sorted(), what)
        for ((name, data) in expected) assertContentEquals(data, actual.getValue(name), "$what: $name")
    }

    @Feature("iso9660", "zisofs")
    @Feature("iso9660", "zisofs2")
    @Test
    fun xorrisoZisofsMatchesItsOwnExtraction() {
        if (!onPath("xorriso")) return println("Skipped the zisofs check: xorriso is not installed")
        val dir = Files.createTempDirectory("archivekodec-zisofs").toFile()
        try {
            val files = tree(File(dir, "src"))
            for (filter in listOf("block_size=32k", "block_size=64k", "version_2=on:block_size_v2=128k", "version_2=on:susp_z2=on:block_size_v2=1024k")) {
                File(dir, "a.iso").delete()
                File(dir, "out").deleteTreeNoFollow()
                run(dir, "xorriso", "-zisofs", filter, "-outdev", "a.iso", "-blank", "as_needed", "-map", "src", "/", "-set_filter_r", "--zisofs", "/", "--", "-commit")
                val image = File(dir, "a.iso").readBytes()
                IsoReader(ByteArrayRandomAccessSource(image)).use { reader ->
                    assertTrue(reader.entries().any { it.codec == CodecId.ZLIB }, "$filter wrote no zisofs file")
                }
                val ours = files(image)
                assertSameFiles(files, ours, filter)
                run(dir, "xorriso", "-osirrox", "on", "-indev", "a.iso", "-extract", "/", "out")
                assertSameFiles(extracted(File(dir, "out")), ours, "xorriso -extract, $filter")
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Feature("udf", "file-entries")
    @Feature("udf", "bridge")
    @Test
    fun genisoimageUdfBridgeImagesMatch7z() {
        if (!onPath("genisoimage")) return println("Skipped the UDF bridge check: genisoimage is not installed")
        val dir = Files.createTempDirectory("archivekodec-udf").toFile()
        try {
            val files = tree(File(dir, "src"))
            Files.createSymbolicLink(File(dir, "src/link").toPath(), File("d/rand.bin").toPath())
            // Without Rock Ridge the UDF tree is listed: it has modes, which Joliet lacks.
            run(dir, "genisoimage", "-quiet", "-udf", "-J", "-o", "udf.iso", "src")
            val udf = File(dir, "udf.iso").readBytes()
            assertSameFiles(files, files(udf), "UDF tree")
            assertSameFiles(files, files(udf, udf = false), "Joliet tree")
            IsoReader(ByteArrayRandomAccessSource(udf)).use { reader -> assertTrue(reader.entries().all { it.unixMode != null }) }
            if (onPath("7z")) {
                run(dir, "7z", "x", "-y", "-oout", "udf.iso")
                assertSameFiles(extracted(File(dir, "out")), files(udf), "7z x")
            } else println("Skipped the 7z comparison: 7z is not installed")
            // With Rock Ridge its tree is listed, which keeps the symbolic link genisoimage leaves out of UDF.
            run(dir, "genisoimage", "-quiet", "-udf", "-R", "-J", "-o", "rr.iso", "src")
            IsoReader(ByteArrayRandomAccessSource(File(dir, "rr.iso").readBytes())).use { reader ->
                assertEquals("d/rand.bin", reader.entries().single { it.name == "link" }.linkTarget)
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }
}
