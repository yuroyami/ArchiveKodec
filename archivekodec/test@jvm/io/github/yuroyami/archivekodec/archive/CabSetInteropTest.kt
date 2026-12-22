package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.cab.CabReader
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

/**
 * Cabinet sets from [CabinetSet] against cabextract, which follows a set from its first
 * cabinet: cabextract must extract the same bytes this reader reads from every cabinet of the
 * set, the cabinets looked up as files by the names they give. One set holds a stored folder
 * above 8 MiB, so its files stream across cabinets. Skipped when cabextract is not installed.
 */
class CabSetInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    /** The cabinets in [folder], by the names a set gives, as `SiblingVolumes` in archivekodec-io finds them. */
    private class FolderVolumes(private val folder: File) : VolumeResolver {
        override fun volume(index: Int): RandomAccessSource? = null
        override fun volumeNamed(name: String): RandomAccessSource? =
            File(folder, name).takeIf { '/' !in name && it.isFile }?.let(::FileSource)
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

    private fun compare(set: List<Pair<String, ByteArray>>, files: List<Pair<String, ByteArray>>, label: String) {
        val dir = Files.createTempDirectory("archivekodec-cabset").toFile()
        try {
            for ((name, bytes) in set) File(dir, name).writeBytes(bytes)
            val process = ProcessBuilder("cabextract", "-q", "-d", "out", set[0].first).directory(dir).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), "$label: $log")
            for ((name, data) in files) assertContentEquals(data, File(dir, "out/$name").readBytes(), "$label: cabextract $name")
            for ((name, _) in set) {
                val options = ArchiveOpenOptions { volumes = FolderVolumes(dir) }
                (ArchiveKodec.open(FileSource(File(dir, name)), options) as CabReader).use { cab ->
                    val entries = cab.entries()
                    assertEquals(files.map { it.first }, entries.map { it.name }, "$label from $name")
                    for (entry in entries) {
                        val out = ByteArrayOutputStream()
                        cab.read(entry, ByteSink { b, o, n -> out.write(b, o, n) }, ArchiveLimits.DEFAULT)
                        assertContentEquals(File(dir, "out/${entry.name}").readBytes(), out.toByteArray(), "$label: ${entry.name} from $name")
                    }
                }
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Feature("cab", "spanning")
    @Test
    fun setsMatchCabextract() {
        if (!onPath("cabextract")) return println("Skipped the cabextract check: not installed")
        val files = listOf(
            "a.txt" to LzxCabinet.sample(40_000, 1), "b.bin" to Random(2).nextBytes(20_000),
            "c.txt" to LzxCabinet.sample(90_000, 3), "d.bin" to Random(4).nextBytes(777),
        )
        for (method in listOf(CabinetSet.STORED, CabinetSet.MSZIP)) {
            for (capacity in listOf(7_000, 30_000)) {
                for (reserve in listOf(false, true)) {
                    val folders = listOf(CabinetSet.Folder(method, files.subList(0, 2)), CabinetSet.Folder(method, files.subList(2, 4)))
                    val set = CabinetSet.build(folders, capacity, name = { "Disk$it.cab" }, reserve = reserve)
                    compare(set, files, "method $method, $capacity bytes, reserve $reserve")
                }
            }
        }
    }

    @Feature("cab", "spanning")
    @Test
    fun aLargeFolderStreamsAcrossCabinets() {
        if (!onPath("cabextract")) return println("Skipped the cabextract check: not installed")
        val files = listOf("big.txt" to LzxCabinet.sample(9_000_000, 5), "after.bin" to Random(6).nextBytes(100_000))
        val set = CabinetSet.build(listOf(CabinetSet.Folder(CabinetSet.MSZIP, files)), 1_000_000)
        compare(set, files, "a 9 MB MSZIP folder")
    }
}
