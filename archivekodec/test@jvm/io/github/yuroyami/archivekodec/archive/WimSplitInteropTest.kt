package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Split WIMs from `wimlib-imagex split` (uncompressed, XPRESS, LZX and LZMS, two images, parts
 * of 64 KiB) read from their first part through a resolver over `name2.swm`, `name3.swm`, ...,
 * as `SiblingVolumes` in archivekodec-io names them, and compared with what `wimlib-imagex
 * apply --ref` extracts from every image. wimlib does not split solid WIMs. Skipped when
 * wimlib-imagex is not installed.
 */
class WimSplitInteropTest {
    private val wimlib = listOf("/usr/bin/wimlib-imagex", "/usr/local/bin/wimlib-imagex").map(::File).firstOrNull { it.canExecute() }

    /** The parts after [first], `name2.swm`, `name3.swm`, ... */
    private class SwmParts(private val first: File) : VolumeResolver {
        override fun volume(index: Int): RandomAccessSource? = file(index).takeIf { it.isFile }?.let(::FileSource)
        override fun name(index: Int): String = file(index).name
        private fun file(index: Int): File =
            if (index == 0) first else File(first.parentFile, first.name.removeSuffix(".swm") + (index + 1) + ".swm")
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
        val code = process.waitFor()
        if (code != 0) throw AssertionError("${command.joinToString(" ")} failed: $output")
    }

    @Feature("wim", "split")
    @Test
    fun splitWimsMatchWimlib() {
        val tool = wimlib?.path ?: return println("Skipped the split WIM check: wimlib-imagex not installed")
        val dir = Files.createTempDirectory("archivekodec-swm").toFile()
        try {
            val random = Random(17)
            val one = File(dir, "one").apply { mkdirs() }
            File(one, "sub").mkdirs()
            for (i in 0 until 12) File(one, "sub/noise$i.bin").writeBytes(random.nextBytes(random.nextInt(40_000)))
            for (i in 0 until 6) File(one, "text$i.txt").writeBytes(LzxCabinet.sample(50_000 + random.nextInt(150_000), i))
            File(one, "copy.bin").writeBytes(File(one, "sub/noise3.bin").readBytes())
            File(one, "empty").writeBytes(ByteArray(0))
            val two = File(dir, "two").apply { mkdirs() }
            File(two, "only.txt").writeBytes(LzxCabinet.sample(70_000, 99))
            for (compression in listOf("none", "XPRESS", "LZX", "LZMS")) {
                val work = File(dir, compression).apply { mkdirs() }
                run(work, tool, "capture", one.path, "x.wim", "one", "--compress=$compression")
                run(work, tool, "append", two.path, "x.wim", "two")
                run(work, tool, "split", "x.wim", "s.swm", "0.0625")
                val partCount = work.list()!!.count { it.endsWith(".swm") }
                assertTrue(partCount > 3, "$compression: $partCount parts")
                File(work, "out").mkdirs()
                for (image in 1..2) run(work, tool, "apply", "s.swm", "$image", "out/$image", "--ref=s*.swm")
                val first = File(work, "s.swm")
                (ArchiveKodec.open(FileSource(first), ArchiveOpenOptions { volumes = SwmParts(first) }) as WimReader).use { wim ->
                    var files = 0
                    for (entry in wim.entries()) {
                        if (entry.isDirectory) continue
                        val out = ByteArrayOutputStream()
                        wim.read(entry, ByteSink { b, o, n -> out.write(b, o, n) }, ArchiveLimits.DEFAULT)
                        assertContentEquals(File(work, "out/${entry.name}").readBytes(), out.toByteArray(), "$compression: ${entry.name}")
                        files++
                    }
                    assertEquals(21, files, compression)
                }
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }
}
