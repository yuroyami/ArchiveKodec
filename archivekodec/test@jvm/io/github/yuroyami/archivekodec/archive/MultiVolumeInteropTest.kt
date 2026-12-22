package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Multi-volume sets written by the real tools, read through a [VolumeResolver] over the files
 * and compared with the tools' own extraction: `7z a -v` sets (`.7z.001`, ...) and `7z a -tzip
 * -v` byte splits (`.zip.001`, ...) against `7z x`, and `zip -s` split archives (`.z01`, ...,
 * `.zip`, ZIP64 with `-fz` too) against `7z x` and, where `zip -s 0 --out` merges them
 * correctly, against `unzip` of the merged archive. Skipped where the tools are not installed.
 */
class MultiVolumeInteropTest {
    private val sevenZip = listOf("/usr/bin/7z", "/usr/bin/7zz", "/usr/bin/7za").map(::File).firstOrNull { it.canExecute() }
    private val zip = listOf("/usr/bin/zip", "/usr/local/bin/zip").map(::File).firstOrNull { it.canExecute() }
    private val unzip = listOf("/usr/bin/unzip", "/usr/local/bin/unzip").map(::File).firstOrNull { it.canExecute() }

    /** The files next to the first one, by the archivers' naming, as `SiblingVolumes` in archivekodec-io names them. */
    private class FileVolumes(private val first: File) : VolumeResolver {
        override fun volume(index: Int): RandomAccessSource? = file(index)?.takeIf { it.isFile }?.let(::FileSource)

        override fun name(index: Int): String = file(index)?.name ?: "volume $index"

        private fun file(index: Int): File? {
            if (index == 0) return first
            val name = first.name
            val extension = name.substringAfterLast('.')
            val stem = name.substringBeforeLast('.')
            return when {
                extension.all { it.isDigit() } -> File(first.parentFile, "$stem.${(extension.toInt() + index).toString().padStart(extension.length, '0')}")
                extension == "zip" -> File(first.parentFile, "$stem.z${index.toString().padStart(2, '0')}")
                else -> null
            }
        }
    }

    private class FileSource(file: File) : RandomAccessSource {
        private val handle = RandomAccessFile(file, "r")
        override val size: Long = handle.length()
        override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
            if (length == 0) return 0
            if (offset >= size) return -1
            handle.seek(offset)
            return handle.read(into, intoOffset, minOf(length.toLong(), size - offset).toInt())
        }
        override fun close() = handle.close()
    }

    private fun run(directory: File, vararg command: String) {
        val process = ProcessBuilder(*command).directory(directory).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")} failed: $output")
    }

    /** Files of every kind of size: random, text, zeros, empty, in a folder and below it. */
    private fun inputs(directory: File) {
        val rng = Random(154)
        File(directory, "in/sub").mkdirs()
        File(directory, "in/random.bin").writeBytes(rng.nextBytes(300_000))
        File(directory, "in/sub/text.txt").writeText((1..60_000).joinToString("\n") { "line $it ${it * 31 % 977}" })
        File(directory, "in/zeros.bin").writeBytes(ByteArray(150_000))
        File(directory, "in/empty").writeBytes(ByteArray(0))
        File(directory, "in/sub/small.txt").writeText("small\n")
    }

    /** Open [first] with its siblings and check that every file equals the one the tool extracted under [expected]. */
    private fun check(first: File, expected: File) {
        val reader = ArchiveKodec.open(FileSource(first), ArchiveOpenOptions { volumes = FileVolumes(first) })
        try {
            val files = reader.entries().filter { !it.isDirectory }
            val want = expected.walk().filter { it.isFile }.map { it.relativeTo(expected).invariantSeparatorsPath }.sorted().toList()
            assertEquals(want, files.map { it.name }.sorted(), first.name)
            for (entry in files) assertContentEquals(File(expected, entry.name).readBytes(), reader.read(entry), "${first.name}: ${entry.name}")
        } finally {
            reader.close()
        }
    }

    private fun extractWith7z(directory: File, first: File): File {
        val out = File(directory, "x-${first.name}")
        out.mkdirs()
        run(out, sevenZip!!.path, "x", "-y", first.path)
        return out
    }

    @Feature("7z", "multi-volume")
    @Test
    fun sevenZipVolumesMatch7z() {
        sevenZip ?: return
        val dir = Files.createTempDirectory("volumes7z").toFile()
        try {
            inputs(dir)
            for ((name, flags) in listOf("one-k" to listOf("-v1k"), "solid" to listOf("-v64k"), "stored" to listOf("-v64k", "-mx=0"), "files" to listOf("-v100k", "-ms=off", "-mhc=off"))) {
                run(dir, sevenZip.path, "a", *flags.toTypedArray(), "$name.7z", "in")
                val first = File(dir, "$name.7z.001")
                assertTrue(File(dir, "$name.7z.002").isFile, "$name has more than one volume")
                check(first, extractWith7z(dir, first))
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Feature("zip", "split")
    @Test
    fun splitZipMatches7zAndUnzip() {
        val zip = zip ?: return
        val dir = Files.createTempDirectory("volumeszip").toFile()
        try {
            inputs(dir)
            for ((name, flags) in listOf("deflated" to listOf<String>(), "stored" to listOf("-0"), "zip64" to listOf("-fz"))) {
                run(dir, zip.path, "-q", "-r", "-s", "64k", *flags.toTypedArray(), "$name.zip", "in")
                val last = File(dir, "$name.zip")
                assertTrue(File(dir, "$name.z01").isFile, "$name has more than one disk")
                if (sevenZip != null) check(last, extractWith7z(dir, last))
            }
            // zip -s 0 merges a two-disk set correctly (Zip 3.0 miscounts offsets in longer sets), and unzip reads that.
            File(dir, "in/random.bin").writeBytes(Random(1).nextBytes(80_000))
            File(dir, "in/sub/text.txt").delete()
            File(dir, "in/zeros.bin").delete()
            run(dir, zip.path, "-q", "-r", "-s", "64k", "two.zip", "in")
            assertTrue(File(dir, "two.z01").isFile && !File(dir, "two.z02").isFile)
            if (unzip != null) {
                run(dir, zip.path, "-q", "-s", "0", "two.zip", "--out", "merged.zip")
                val out = File(dir, "x-merged").also { it.mkdirs() }
                run(out, unzip.path, "-q", File(dir, "merged.zip").path)
                check(File(dir, "two.zip"), out)
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Feature("zip", "split")
    @Test
    fun byteSplitZipMatches7z() {
        val sevenZip = sevenZip ?: return
        val dir = Files.createTempDirectory("volumeszip001").toFile()
        try {
            inputs(dir)
            run(dir, sevenZip.path, "a", "-tzip", "-v64k", "bytes.zip", "in")
            val first = File(dir, "bytes.zip.001")
            assertTrue(File(dir, "bytes.zip.002").isFile)
            check(first, extractWith7z(dir, first))
        } finally {
            dir.deleteTreeNoFollow()
        }
    }
}
