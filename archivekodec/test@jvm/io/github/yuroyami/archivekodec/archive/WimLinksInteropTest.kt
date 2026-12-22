package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Symbolic links captured by `wimlib-imagex capture` (uncompressed, LZX and solid) are listed
 * as symbolic links whose targets are what `wimlib-imagex apply` makes: relative, upward,
 * absolute, dangling and to a directory. Skipped when wimlib-imagex is not installed.
 *
 * Every link points inside the scratch directory or to a path that does not exist, and the
 * scratch directory is deleted without following links.
 */
class WimLinksInteropTest {
    private val wimlib = listOf("/usr/bin/wimlib-imagex", "/usr/local/bin/wimlib-imagex").map(::File).firstOrNull { it.canExecute() }

    private fun run(directory: File, vararg command: String) {
        val process = ProcessBuilder(*command).directory(directory).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        val code = process.waitFor()
        if (code != 0) throw AssertionError("${command.joinToString(" ")} failed: $output")
    }

    @Feature("wim", "links")
    @Test
    fun linksMatchWimlibApply() {
        val tool = wimlib?.path ?: return println("Skipped the WIM links check: wimlib-imagex not installed")
        val dir = Files.createTempDirectory("archivekodec-wimlinks").toFile()
        try {
            val tree = File(dir, "tree").apply { mkdirs() }
            File(tree, "d/sub").mkdirs()
            File(tree, "d/f.txt").writeText("hello\n")
            fun link(name: String, target: String) = Files.createSymbolicLink(File(tree, name).toPath(), File(target).toPath())
            link("d/rel", "f.txt")
            link("d/sub/up", "../f.txt")
            link("abs", "/nonexistent/akabs")
            link("dangling", "nowhere")
            link("dirlink", "d")
            val links = listOf("d/rel", "d/sub/up", "abs", "dangling", "dirlink")
            for ((name, options) in listOf("none" to listOf("--compress=none"), "lzx" to listOf("--compress=LZX"), "solid" to listOf("--solid"))) {
                val work = File(dir, name).apply { mkdirs() }
                run(work, tool, "capture", tree.path, "x.wim", "x", *options.toTypedArray())
                run(work, tool, "apply", "x.wim", "1", "out")
                val bytes = File(work, "x.wim").readBytes()
                (ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)) as WimReader).use { wim ->
                    val byName = wim.entries().associateBy { it.name }
                    for (link in links) {
                        val entry = byName[link] ?: throw AssertionError("$name: '$link' not listed in ${byName.keys}")
                        val applied = File(work, "out/$link").toPath()
                        assertTrue(Files.isSymbolicLink(applied), "$name: wimlib applied '$link' as a link")
                        assertEquals(Files.readSymbolicLink(applied).toString(), entry.linkTarget, "$name: '$link'")
                        assertEquals(EntryType.SYMBOLIC_LINK, entry.type, "$name: '$link'")
                        assertTrue(entry.isSymbolicLink, "$name: '$link'")
                        assertFalse(entry.isDirectory, "$name: '$link'")
                        assertEquals(0L, entry.size, "$name: '$link'")
                        assertEquals(0, wim.read(entry).size, "$name: '$link'")
                    }
                    assertFalse("dirlink/" in byName, "$name: dirlink listed as a directory")
                    assertTrue(byName.keys.none { it.startsWith("dirlink/") }, "$name: dirlink walked into")
                    assertEquals("hello\n", wim.read(byName.getValue("d/f.txt")).decodeToString(), name)
                }
                assertFalse(Files.isDirectory(File(work, "out/dirlink").toPath(), LinkOption.NOFOLLOW_LINKS))
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }
}
