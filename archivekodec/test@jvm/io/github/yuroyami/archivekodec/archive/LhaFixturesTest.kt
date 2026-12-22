package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.lha.LhaReader
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * lhasa's test archives (testResources@jvm/lha, see its README): every member reads, whole and
 * streamed, as lhasa's `lha x` extracts it, as recorded in expected.tsv. When lhasa's `lha` is
 * installed, each archive is also extracted with it and compared byte for byte.
 */
class LhaFixturesTest {
    private val dir = javaClass.classLoader.getResource("lha/README.md")!!.let { File(it.toURI()).parentFile }
    private val archives = dir.listFiles()!!.filter { it.extension in setOf("lzh", "lzs", "pma") }.sortedBy { it.name }

    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    /** Each member that is not a directory: its lowercased name to "size crc" or "-> target". */
    private fun extract(file: File): Map<String, String> {
        val result = sortedMapOf<String, String>()
        LhaReader(ByteArrayRandomAccessSource(file.readBytes())).use { lha ->
            for (entry in lha.entries()) {
                if (entry.isDirectory) continue
                val whole = lha.read(entry)
                val out = ByteArrayOutputStream()
                assertEquals(whole.size.toLong(), lha.read(entry, ByteSink { b, o, n -> out.write(b, o, n) }, lha.limits))
                assertContentEquals(whole, out.toByteArray(), "${file.name}: ${entry.name} streamed")
                result[entry.name.lowercase()] = if (entry.isSymbolicLink) "-> ${entry.linkTarget}" else "${whole.size} ${"%08x".format(Crc32.of(whole))}"
            }
        }
        return result
    }

    @Feature("lha", "lh4-lh7")
    @Feature("lha", "lh1")
    @Feature("lha", "larc")
    @Feature("lha", "lhx-lk7")
    @Feature("lha", "headers")
    @Feature("lha", "links")
    @Feature("lha", "pm")
    @Test
    fun everyArchiveReadsAsLhasaExtractsIt() {
        val expected = sortedMapOf<String, MutableMap<String, String>>()
        for (line in File(dir, "expected.tsv").readLines()) {
            if (line.startsWith("#") || line.isBlank()) continue
            val f = line.split('\t')
            expected.getOrPut(f[0]) { sortedMapOf() }[f[1].lowercase()] = if (f[2] == "link") "-> ${f[3]}" else "${f[3]} ${f[4]}"
        }
        assertEquals(expected.keys, archives.map { it.name }.toSortedSet())
        for (file in archives) assertEquals(expected.getValue(file.name), extract(file), file.name)
    }

    @Test
    fun everyArchiveSniffsAsLha() {
        for (file in archives) ArchiveKodec.open(ByteArrayRandomAccessSource(file.readBytes())).use { assertEquals(ArchiveFormat.LHA, it.format, file.name) }
    }

    @Test
    fun everyFileMatchesLhasa() {
        if (!onPath("lha")) return println("Skipped the lhasa check: lha is not installed")
        for (file in archives) {
            val work = Files.createTempDirectory("archivekodec-lha").toFile()
            try {
                val process = ProcessBuilder("lha", "xq", file.absolutePath).directory(work).redirectErrorStream(true).start()
                val log = process.inputStream.bufferedReader().readText()
                assertEquals(0, process.waitFor(), "${file.name}: $log")
                val theirs = work.walk().filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                    .associate { it.relativeTo(work).invariantSeparatorsPath.lowercase() to it.readBytes() }
                LhaReader(ByteArrayRandomAccessSource(file.readBytes())).use { lha ->
                    val ours = lha.entries().filter { !it.isDirectory && !it.isSymbolicLink }
                    assertEquals(theirs.keys, ours.map { it.name.lowercase() }.toSet(), file.name)
                    for (entry in ours) assertContentEquals(theirs.getValue(entry.name.lowercase()), lha.read(entry), "${file.name}: ${entry.name}")
                }
                assertTrue(theirs.isNotEmpty() || file.name.contains("symlink"), file.name)
            } finally {
                work.deleteTreeNoFollow()
            }
        }
    }
}
