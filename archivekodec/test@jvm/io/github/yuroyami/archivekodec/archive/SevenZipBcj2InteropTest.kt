package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * 7-Zip's BCJ2 folders (`-mf=BCJ2`: BCJ2 with LZMA2 on the main stream and LZMA on the call
 * and jump streams, the range-coder stream stored), one file and solid, read back equal to the
 * files 7-Zip was given. Skipped where `7z` is not installed.
 */
class SevenZipBcj2InteropTest {
    @Feature("7z", "bcj2")
    @Test
    fun readsWhat7ZipWritesWithBcj2() {
        val sevenZip = listOf("/usr/bin/7z", "/usr/bin/7zz", "/usr/bin/7za").map(::File).firstOrNull { it.canExecute() } ?: return
        val inputs = listOf("/usr/bin/gzip", "/usr/bin/grep", "/bin/ls").map(::File).filter { it.canRead() }
        if (inputs.isEmpty()) return
        val dir = Files.createTempDirectory("bcj2").toFile()
        try {
            for ((name, extra) in listOf("one.7z" to listOf("-ms=off"), "solid.7z" to listOf("-ms=on"), "fast.7z" to listOf("-mx=1"))) {
                val archive = File(dir, name)
                val command = listOf(sevenZip.path, "a", "-mf=BCJ2") + extra + archive.path + inputs.map { it.path }
                val process = ProcessBuilder(command).redirectErrorStream(true).start()
                process.inputStream.readBytes()
                assertEquals(0, process.waitFor(), "7z failed for $name")
                val reader = ArchiveKodec.open(ByteArrayRandomAccessSource(archive.readBytes()))
                val files = reader.entries().filter { !it.isDirectory }
                assertEquals(inputs.map { it.name }.sorted(), files.map { it.name }.sorted(), name)
                for (entry in files) assertContentEquals(inputs.first { it.name == entry.name }.readBytes(), reader.read(entry), "$name: ${entry.name}")
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }
}
