package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.rar.RarReader
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The RAR 2.0 multimedia archives of [Rar20AudioTest], extracted with unar and 7-Zip where they
 * are installed: both must give back the bytes the writer packed, which is what this project's
 * reader returns. That is the check that the writer, and so the decoder, follow RAR 2.0.
 */
class Rar20AudioInteropTest {
    private fun tool(vararg names: String) = names.map(::File).firstOrNull { it.canExecute() }
    private val unar = tool("/usr/bin/unar", "/usr/local/bin/unar")
    // Debian's 7zip package lists the RAR format but leaves out its decoders (they are in 7zip-rar).
    private val sevenZip = tool("/usr/bin/7z", "/usr/bin/7zz", "/usr/bin/7za")?.takeIf { tool ->
        val process = ProcessBuilder(tool.path, "i").redirectErrorStream(true).start()
        val codecs = process.inputStream.readBytes().decodeToString()
        process.waitFor() == 0 && Regex("\\bRar2\\b").containsMatchIn(codecs)
    }

    private fun extract(archive: ByteArray, command: (File, File) -> List<String>): Map<String, ByteArray> {
        val dir = Files.createTempDirectory("rar20").toFile()
        try {
            val file = File(dir, "in.rar").apply { writeBytes(archive) }
            val out = File(dir, "out").apply { mkdirs() }
            val process = ProcessBuilder(command(file, out)).directory(dir).redirectErrorStream(true).start()
            val output = process.inputStream.readBytes().decodeToString()
            assertEquals(0, process.waitFor(), output)
            return out.walk().filter { it.isFile }.associate { it.relativeTo(out).invariantSeparatorsPath to it.readBytes() }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    private fun check(archive: ByteArray, command: (File, File) -> List<String>) {
        val limits = ArchiveLimits { rejectUnsafeNames = false }
        val ours = RarReader(ByteArrayRandomAccessSource(archive), limits).use { r -> r.entries().associate { it.name to r.read(it, limits) } }
        val theirs = extract(archive, command)
        assertEquals(ours.keys, theirs.keys)
        for ((name, bytes) in ours) assertContentEquals(theirs.getValue(name), bytes, name)
    }

    @Feature("rar", "old-methods")
    @Test
    fun unarAndSevenZipExtractTheWritersAudioBlocks() {
        val test = Rar20AudioTest()
        for (archive in listOf(test.single(), test.solid())) {
            unar?.let { tool -> check(archive) { file, out -> listOf(tool.path, "-q", "-f", "-D", "-o", out.path, file.path) } }
            sevenZip?.let { tool -> check(archive) { file, out -> listOf(tool.path, "x", "-y", "-o${out.path}", file.path) } }
        }
    }
}
