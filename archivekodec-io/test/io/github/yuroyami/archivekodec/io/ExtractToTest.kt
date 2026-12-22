package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.security.ArchivePathException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Files a test can make and inspect, without following links; null where the platform has no
 * file system these tests reach. See CONTRIBUTING.md, "Symbolic links in tests": [deleteTree]
 * never follows a link, and no test links outside its own temporary folder.
 */
internal interface TestFiles {
    fun newFolder(): String
    fun write(path: String, bytes: ByteArray)
    fun mkdir(path: String)
    fun link(path: String, target: String)
    /** The file's bytes; null for a link, a folder or nothing. */
    fun read(path: String): ByteArray?
    /** The link's stored target; null when [path] is not a link. */
    fun linkTarget(path: String): String?
    fun isFolder(path: String): Boolean
    fun exists(path: String): Boolean
    fun deleteTree(path: String)
    /** False where extractTo refuses to make symbolic links (Windows); the tests can still make them. */
    val extractsLinks: Boolean get() = true
}

internal expect fun testFiles(): TestFiles?

/** extractTo, on real file systems. */
class ExtractToTest {
    private fun tar(vararg entries: EntrySpec): ByteArray = TarWriter.write(entries.toList())

    private fun text(s: String) = s.encodeToByteArray()

    /** Run [block] in a fresh test folder holding `out`, the destination, and removes it after. */
    private fun withTree(block: suspend (files: TestFiles, top: String, out: String) -> Unit) = runTest {
        val files = testFiles() ?: return@runTest
        val top = files.newFolder()
        try {
            val out = "$top/out"
            files.mkdir(out)
            block(files, top, out)
        } finally {
            files.deleteTree(top)
        }
    }

    private fun <T> reading(path: String, block: (FileRandomAccessSource) -> T): T {
        val source = FileRandomAccessSource(path)
        return try { block(source) } finally { source.close() }
    }

    /** The platform's own error for this does not leave the library (#290). */
    @Test
    fun aFolderIsNotAFile() = withTree { _, _, out ->
        assertFailsWith<ArchiveIOException> { reading(out) { it.read(0, ByteArray(1), 0, 1) } }
        assertFailsWith<ArchiveIOException> { FileRandomAccessSink(out).close() }
    }

    /** Past the 260 characters that Windows allows without the extended form (#299). */
    @Test
    fun aLongPathIsReadAndWritten() = withTree { _, _, out ->
        val folder = List(4) { "f".repeat(80) }.joinToString("/")
        ArchiveKodec.open(tar(EntrySpec.file("$folder/a", text("alpha")))).use { it.extractTo(out) }
        reading("$out/$folder/a") { assertEquals(5, it.size) }
        val sink = FileRandomAccessSink("$out/$folder/b")
        try { sink.write(0, text("beta"), 0, 4) } finally { sink.close() }
        reading("$out/$folder/b") { source ->
            val bytes = ByteArray(4)
            assertEquals(4, source.read(0, bytes, 0, 4))
            assertContentEquals(text("beta"), bytes)
        }
    }

    @Test
    fun writesFilesAndFolders() = withTree { files, _, out ->
        val archive = tar(
            EntrySpec.directory("docs/"),
            EntrySpec.file("docs/a.txt", text("alpha")),
            EntrySpec.file("b/c/d.bin", text("delta")),
            EntrySpec.directory("empty/"),
        )
        val result = ArchiveKodec.open(archive).use { it.extractTo(out) }
        assertContentEquals(text("alpha"), files.read("$out/docs/a.txt"))
        assertContentEquals(text("delta"), files.read("$out/b/c/d.bin"))
        assertTrue(files.isFolder("$out/empty"))
        // Folders are made as they are listed, files as they are read.
        assertEquals(listOf("docs", "empty", "docs/a.txt", "b/c/d.bin"), result.written.map { it.path })
        assertTrue(result.skipped.isEmpty())
    }

    @Test
    fun aLinkInTheDestinationIsNotFollowed() = withTree { files, top, out ->
        // out/sub -> ../elsewhere, a folder beside the destination inside the test folder.
        files.mkdir("$top/elsewhere")
        files.link("$out/sub", "../elsewhere")
        val archive = tar(EntrySpec.file("sub/x.txt", text("x")))
        assertFailsWith<ArchivePathException> { ArchiveKodec.open(archive).use { it.extractTo(out) } }
        assertTrue(!files.exists("$top/elsewhere/x.txt"))
    }

    @Test
    fun aLinkInPlaceOfAFileIsNotWrittenThrough() = withTree { files, top, out ->
        files.write("$top/victim.txt", text("keep"))
        files.link("$out/a.txt", "../victim.txt")
        val archive = tar(EntrySpec.file("a.txt", text("overwrite")))
        assertFailsWith<ArchivePathException> { ArchiveKodec.open(archive).use { it.extractTo(out) } }
        val skipped = ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { collisions = NameCollision.SKIP }) }
        assertEquals(1, skipped.skipped.size)
        assertContentEquals(text("keep"), files.read("$top/victim.txt"))
        assertEquals("../victim.txt", files.linkTarget("$out/a.txt"))
    }

    @Test
    fun collisionsFailSkipOrRename() = withTree { files, _, out ->
        files.write("$out/a.txt", text("old"))
        val archive = tar(EntrySpec.file("a.txt", text("new")), EntrySpec.file("a.txt", text("newer")))
        assertFailsWith<ArchivePathException> { ArchiveKodec.open(archive).use { it.extractTo(out) } }
        assertContentEquals(text("old"), files.read("$out/a.txt"))
        ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { collisions = NameCollision.SKIP }) }
        assertContentEquals(text("old"), files.read("$out/a.txt"))
        val renamed = ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { collisions = NameCollision.RENAME }) }
        assertEquals(listOf("a (1).txt", "a (2).txt"), renamed.written.map { it.path })
        assertContentEquals(text("new"), files.read("$out/a (1).txt"))
        assertContentEquals(text("newer"), files.read("$out/a (2).txt"))
    }

    @Test
    fun aRenamedNameStaysWithinTheComponentLimit() = withTree { files, _, out ->
        val long = "a".repeat(252)
        val archive = tar(EntrySpec.file(long, text("first")), EntrySpec.file(long, text("second")))
        val result = ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { collisions = NameCollision.RENAME }) }
        val second = result.written.map { it.path }.last()
        assertEquals("a".repeat(251) + " (1)", second)
        assertContentEquals(text("second"), files.read("$out/$second"))
    }

    @Test
    fun linksAreSkippedUnlessAskedFor() = withTree { files, _, out ->
        val archive = tar(EntrySpec.file("a/c.txt", text("c")), EntrySpec.symbolicLink("a/b/l", "../../a/./c.txt"))
        val plain = ArchiveKodec.open(archive).use { it.extractTo(out) }
        assertEquals(listOf("a/b/l"), plain.skipped.map { it.name })
        assertTrue(!files.exists("$out/a/b/l"))
        if (!files.extractsLinks) return@withTree
        files.deleteTree(out)
        files.mkdir(out)
        val linked = ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { symbolicLinks = true }) }
        assertEquals(listOf("a/c.txt", "a/b/l"), linked.written.map { it.path })
        // The stored target is replaced by the path it resolves to.
        assertEquals("../c.txt", files.linkTarget("$out/a/b/l"))
    }

    @Test
    fun linksThatLeaveTheDestinationAreRefused() = withTree { files, _, out ->
        for (target in listOf("../outside", "/nonexistent/akroot", "a/../../x")) {
            val archive = tar(EntrySpec.symbolicLink("l", target))
            assertFailsWith<ArchivePathException>(target) {
                ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { symbolicLinks = true }) }
            }
            assertNull(files.linkTarget("$out/l"))
        }
    }

    @Test
    fun aLinkCannotRedirectALaterFile() = withTree { files, _, out ->
        if (!files.extractsLinks) return@withTree
        // d -> sub, then d/f: links come last, so d/f makes a real folder d and the link loses.
        val archive = tar(EntrySpec.directory("sub/"), EntrySpec.symbolicLink("d", "sub"), EntrySpec.file("d/f", text("f")))
        assertFailsWith<ArchivePathException> {
            ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { symbolicLinks = true }) }
        }
        assertContentEquals(text("f"), files.read("$out/d/f"))
        assertTrue(!files.exists("$out/sub/f"))
    }

    @Test
    fun namesWindowsCannotCreateAreRefusedOrEscaped() = withTree { files, _, out ->
        val archive = tar(EntrySpec.file("con.txt", text("c")), EntrySpec.file("why?", text("ab")))
        assertFailsWith<ArchivePathException> {
            ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { portableNames = true }) }
        }
        val escaped = ArchiveKodec.open(archive).use { it.extractTo(out, ExtractOptions { portableNames = true; escapeNames = true }) }
        assertEquals(listOf("_con.txt", "why_"), escaped.written.map { it.path })
        assertContentEquals(text("ab"), files.read("$out/why_"))
    }

    @Test
    fun longComponentsAreRefused() = withTree { _, _, out ->
        val archive = tar(EntrySpec.file("x".repeat(256), text("long")))
        assertFailsWith<ArchivePathException> { ArchiveKodec.open(archive).use { it.extractTo(out) } }
    }

    @Test
    fun hardLinksAreCopies() = withTree { files, _, out ->
        val archive = tar(EntrySpec.file("a", text("data")), EntrySpec.hardLink("b", "a"))
        ArchiveKodec.open(archive).use { it.extractTo(out) }
        assertContentEquals(text("data"), files.read("$out/b"))
        assertNull(files.linkTarget("$out/b"))
    }

    @Test
    fun replaceLeavesOneWholeFile() = withTree { files, top, out ->
        files.write("$out/a.txt", text("old"))
        files.write("$top/victim.txt", text("keep"))
        files.link("$out/b.txt", "../victim.txt")
        val archive = tar(EntrySpec.file("a.txt", text("new")), EntrySpec.file("b.txt", text("b")))
        val replace = ExtractOptions { collisions = NameCollision.REPLACE }
        repeat(2) {
            val result = ArchiveKodec.open(archive).use { it.extractTo(out, replace) }
            assertEquals(listOf("a.txt", "b.txt"), result.written.map { it.path })
        }
        assertContentEquals(text("new"), files.read("$out/a.txt"))
        // The link itself is replaced; the file it named is not touched.
        assertContentEquals(text("b"), files.read("$out/b.txt"))
        assertContentEquals(text("keep"), files.read("$top/victim.txt"))
        files.mkdir("$out/c")
        assertFailsWith<ArchivePathException> { ArchiveKodec.open(tar(EntrySpec.file("c", text("c")))).use { it.extractTo(out, replace) } }
        assertTrue(files.isFolder("$out/c"))
    }

    @Test
    fun aNameRefusedAtTheEndLeavesTheFolderEmpty() = withTree { files, _, out ->
        val archive = tar(EntrySpec.directory("docs/"), EntrySpec.file("docs/a.txt", text("a")), EntrySpec.file("x".repeat(256), text("x")))
        assertFailsWith<ArchivePathException> { ArchiveKodec.open(archive).use { it.extractTo(out) } }
        assertTrue(!files.exists("$out/docs"))
    }

    @Test
    fun aCallerHearsWhatWasWrittenBeforeAFailure() = withTree { files, _, out ->
        files.write("$out/b.txt", text("taken"))
        val archive = tar(EntrySpec.file("a.txt", text("a")), EntrySpec.file("b.txt", text("b")))
        val heard = ArrayList<String>()
        assertFailsWith<ArchivePathException> { ArchiveKodec.open(archive).use { it.extractTo(out, onWritten = { file -> heard += file.path }) } }
        assertEquals(listOf("a.txt"), heard)
    }

    @Test
    @OptIn(io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi::class)
    fun halfOfASurrogatePairIsRefused() = withTree { _, _, out ->
        val reader = object : ArchiveReader {
            override val format = ArchiveFormat.TAR
            override fun entries() = listOf(ArchiveEntry("a\uD800b", 0, false))
            override fun read(entry: ArchiveEntry, limits: ArchiveLimits) = ByteArray(0)
        }
        assertFailsWith<ArchivePathException> { reader.extractTo(out) }
    }

    @Test
    fun theTotalBudgetHoldsWithoutBeingAskedFor() {
        assertEquals(16L shl 30, ExtractOptions.DEFAULT.maxTotalBytes)
    }

    @Test
    fun aPromptedPasswordOpensAnEncryptedLink() = withTree { files, _, out ->
        if (!files.extractsLinks) return@withTree
        val archive = SevenZipWriter.write(
            listOf(EntrySpec.file("a.txt", text("alpha")), EntrySpec.symbolicLink("link", "a.txt")),
            SevenZipWriteOptions { password = "secret".toCharArray(); keyDerivationPower = 4 },
        )
        val asked = ArrayList<String>()
        val prompt = PromptedPasswords { name -> asked += name; "secret".toCharArray() }
        ArchiveKodec.open(ByteArrayRandomAccessSource(archive), ArchiveOpenOptions { password = prompt }).use {
            it.extractTo(out, ExtractOptions { symbolicLinks = true }, passwords = prompt)
        }
        assertContentEquals(text("alpha"), files.read("$out/a.txt"))
        assertEquals("a.txt", files.linkTarget("$out/link"))
        assertTrue("link" in asked, asked.toString())
    }
}
