package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.xar.XarReader
import io.github.yuroyami.archivekodec.codec.ByteSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * XAR against libarchive's bsdtar, which writes and reads it: a tree of text, noise, an empty
 * file, a directory, a symbolic link and a hard link, archived with every compression bsdtar
 * offers (none, gzip, bzip2, lzma, xz) and every checksum (sha1, md5, none), reads here as
 * `bsdtar -x` extracts it, whole and streamed.
 *
 * It runs when bsdtar is on the PATH. With ARCHIVEKODEC_DIFFERENTIAL=1, as in CI's differential
 * job, a missing bsdtar fails it.
 */
class XarInteropTest {
    private val bsdtar: Boolean by lazy {
        val found = System.getenv("PATH").split(File.pathSeparator).any { File(it, "bsdtar").canExecute() }
        if (!found && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("bsdtar is not installed")
        found
    }

    private val canterbury = javaClass.classLoader.getResource("canterbury/README.md")!!.let { File(it.toURI()).parentFile }

    private fun run(dir: File, vararg command: String) {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(120, TimeUnit.SECONDS), "${command.joinToString(" ")} timed out")
        assertEquals(0, process.exitValue(), "${command.joinToString(" ")}: $log")
    }

    @Feature("xar", "encodings")
    @Feature("xar", "checksums")
    @Feature("xar", "links")
    @Test
    fun everyCompressionAndChecksumReadsAsBsdtarExtracts() {
        if (!bsdtar) return println("Skipped the bsdtar check: not installed")
        val work = Files.createTempDirectory("archivekodec-xar").toFile()
        try {
            val tree = File(work, "tree").apply { mkdirs() }
            File(tree, "text").mkdirs()
            File(tree, "text/alice29.txt").writeBytes(File(canterbury, "alice29.txt").readBytes())
            File(tree, "text/xargs.1").writeBytes(File(canterbury, "xargs.1").readBytes())
            File(tree, "noise.bin").writeBytes(Random(8).nextBytes(200_000))
            File(tree, "empty").writeBytes(ByteArray(0))
            File(tree, "empty-dir").mkdirs()
            Files.createSymbolicLink(File(tree, "link").toPath(), File("text/xargs.1").toPath())
            Files.createLink(File(tree, "text/hard").toPath(), File(tree, "text/xargs.1").toPath())
            val names = listOf("text", "noise.bin", "empty", "empty-dir", "link")
            val options = listOf("none", "gzip", "bzip2", "lzma", "xz").map { "xar:compression=$it,xar:checksum=sha1" } +
                listOf("xar:compression=gzip,xar:checksum=md5", "xar:compression=xz,xar:checksum=none")
            for ((k, option) in options.withIndex()) {
                val archive = File(work, "$k.xar")
                run(tree, "bsdtar", "--format", "xar", "--options", option, "-cf", archive.path, *names.toTypedArray())
                val out = File(work, "out$k").apply { mkdirs() }
                run(out, "bsdtar", "-xf", archive.path)
                val bytes = archive.readBytes()
                ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)).use { assertEquals(ArchiveFormat.XAR, it.format) }
                XarReader(ByteArrayRandomAccessSource(bytes)).use { xar ->
                    val entries = xar.entries()
                    val files = out.walk().filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }.map { it.relativeTo(out).invariantSeparatorsPath }.toSet()
                    assertEquals(files, entries.filter { !it.isDirectory && !it.isSymbolicLink }.map { it.name }.toSet(), option)
                    for (entry in entries) {
                        val whole = xar.read(entry)
                        val streamed = ByteArrayOutputStream()
                        assertEquals(whole.size.toLong(), xar.read(entry, ByteSink { b, o, n -> streamed.write(b, o, n) }, xar.limits))
                        assertContentEquals(whole, streamed.toByteArray(), "$option ${entry.name} streamed")
                        when {
                            entry.isDirectory -> assertTrue(File(out, entry.name).isDirectory, "$option ${entry.name}")
                            entry.isSymbolicLink -> assertEquals(Files.readSymbolicLink(File(out, entry.name).toPath()).toString(), entry.linkTarget)
                            else -> assertContentEquals(File(out, entry.name).readBytes(), whole, "$option ${entry.name}")
                        }
                    }
                    assertEquals(1, entries.count { it.isHardLink }, option)
                }
            }
        } finally {
            work.deleteTreeNoFollow()
        }
    }
}
