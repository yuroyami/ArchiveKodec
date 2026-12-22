package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.ArchiveWriter
import io.github.yuroyami.archivekodec.archive.CompressedArchiveWriter
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSink
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.ar.ArStreamWriter
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriteOptions
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipStreamWriter
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.wim.WimWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.zip.ZipEditor
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.security.ArchivePathException
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path

/** `archive(folder, ...)`, the mirror of `extract`, and ZipEditor over files. */
class FolderArchiveTest {
    private val noise = Random(5).nextBytes(200_000)
    private val text = "folder to archive\n".repeat(100).encodeToByteArray()

    /** a.txt, b/c.bin, b/d/e.txt, b/link -> ../a.txt, dl -> b/d, and an empty folder z. */
    private fun tree(): File {
        val root = Files.createTempDirectory("archivekodec-folder").toFile()
        File(root, "a.txt").writeBytes(text)
        File(root, "b/d").mkdirs()
        File(root, "b/c.bin").writeBytes(noise)
        File(root, "b/d/e.txt").writeBytes(text.copyOf(10))
        File(root, "z").mkdirs()
        Files.createSymbolicLink(File(root, "b/link").toPath(), File("../a.txt").toPath())
        Files.createSymbolicLink(File(root, "dl").toPath(), File("b/d").toPath())
        return root
    }

    private val names = listOf("a.txt", "b", "b/c.bin", "b/d", "b/d/e.txt", "b/link", "dl", "z")

    private fun data(name: String): ByteArray? = when (name) {
        "a.txt" -> text
        "b/c.bin" -> noise
        "b/d/e.txt" -> text.copyOf(10)
        else -> null
    }

    /** Names, link targets and data of an archive, with directory slashes dropped. */
    private fun listing(bytes: ByteArray): List<Triple<String, String?, ByteArray?>> = ArchiveKodec.open(bytes).use { reader ->
        reader.entries().map { entry ->
            val target = entry.linkTarget ?: if (entry.isSymbolicLink) reader.read(entry).decodeToString() else null
            Triple(entry.name.removeSuffix("/"), target, if (entry.isDirectory || entry.isSymbolicLink) null else reader.read(entry))
        }
    }

    private fun check(bytes: ByteArray, label: String) {
        val listed = listing(bytes)
        assertEquals(names, listed.map { it.first }, label)
        for ((name, target, content) in listed) {
            when (name) {
                "b/link" -> assertEquals("../a.txt", target ?: "", label)
                "dl" -> assertEquals("b/d", target ?: "", label)
                else -> data(name)?.let { assertContentEquals(it, content, "$label: $name") }
            }
        }
    }

    /** The reference tools list what [archive] wrote, when they are installed. */
    private fun tool(file: File, label: String) {
        val command = when (label) {
            "zip" -> listOf("zipinfo", "-1", file.path)
            "cpio", "odc" -> listOf("bsdtar", "-tf", file.path)
            else -> listOf("tar", "-tf", file.path)
        }
        if (System.getenv("PATH").orEmpty().split(File.pathSeparator).none { File(it, command[0]).canExecute() }) return
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "$label: $log")
        assertEquals(names, log.lines().filter { it.isNotBlank() }.map { it.removeSuffix("/") }, "$label: ${command[0]}")
    }

    @Test
    fun aFolderBecomesZipTarAndCpioWithItsLinksRecorded() = runTest {
        val root = tree()
        val out = Files.createTempDirectory("archivekodec-out").toFile()
        try {
            val folder = Path(root.path)
            fun tar(codec: Codec): (ArchiveFileSink) -> ArchiveWriter = { sink ->
                val compressor = codec.encoder(sink)
                CompressedArchiveWriter(TarStreamWriter(compressor), compressor)
            }
            val rows = listOf<Triple<String, Codec?, (ArchiveFileSink) -> ArchiveWriter>>(
                Triple("zip", null) { ZipStreamWriter(it) },
                Triple("tar", null) { TarStreamWriter(it) },
                Triple("cpio", null) { CpioStreamWriter(it) },
                Triple("odc", null) { CpioStreamWriter(it, CpioWriteOptions { dialect = CpioWriter.Dialect.ODC }) },
                Triple("tar.gz", Codecs.GZIP, tar(Codecs.GZIP)),
                Triple("tar.xz", Codecs.XZ, tar(Codecs.XZ)),
                Triple("tar.zst", Codecs.ZSTD, tar(Codecs.ZSTD)),
            )
            for ((label, codec, writer) in rows) {
                val into = File(out, "out.$label")
                var last = 0L to 0L
                val count = archive(folder, Path(into.path), progress = { done, total -> last = done to total }, writer = writer)
                assertEquals(names.size, count, label)
                assertEquals(last.second, last.first, label)
                assertEquals((text.size * 1L + noise.size + 10), last.second, label)
                val bytes = into.readBytes()
                val plain = codec?.decompress(bytes) ?: bytes
                check(plain, label)
                tool(into, label)
                // The same folder gives the same bytes.
                archive(folder, Path(into.path), writer = writer)
                assertContentEquals(bytes, into.readBytes(), label)
            }
            assertFailsWith<ArchiveFormatException> { archive(folder, Path(out.path, "x.ar")) { ArStreamWriter(it) } }
            assertFalse(File(out, "x.ar").exists(), "a failed archive is deleted")
        } finally {
            root.deleteTreeNoFollow()
            out.deleteTreeNoFollow()
        }
    }

    @Test
    fun aFolderBecomes7zIsoAndSquashfsThroughTheirWriters() = runTest {
        val root = tree()
        val out = Files.createTempDirectory("archivekodec-out").toFile()
        try {
            val folder = Path(root.path)
            val rows = listOf<Pair<String, (ArchiveFileSink) -> ArchiveWriter>>(
                "7z" to { SevenZipStreamWriter(it) }, "iso" to { IsoWriter.writer(it) }, "squashfs" to { SquashfsWriter.writer(it) },
            )
            for ((label, writer) in rows) {
                val into = File(out, "out.$label")
                assertEquals(names.size, archive(folder, Path(into.path), writer = writer), label)
                val bytes = into.readBytes()
                // These writers order entries their own way; compare by name.
                val listed = listing(bytes).sortedBy { it.first }
                assertEquals(names, listed.map { it.first }, label)
                for ((name, target, content) in listed) {
                    when (name) {
                        "b/link" -> assertEquals("../a.txt", target ?: "", label)
                        "dl" -> assertEquals("b/d", target ?: "", label)
                        else -> data(name)?.let { assertContentEquals(it, content, "$label: $name") }
                    }
                }
                archive(folder, Path(into.path), writer = writer)
                assertContentEquals(bytes, into.readBytes(), "$label: the same folder gives the same bytes")
            }
        } finally {
            root.deleteTreeNoFollow()
            out.deleteTreeNoFollow()
        }
    }

    /** WIM and CAB hold no symbolic links: skipped, they write the rest; recorded, the writer refuses them. */
    @Test
    fun aFolderBecomesWimAndCabWithoutItsLinks() = runTest {
        val root = tree()
        val out = Files.createTempDirectory("archivekodec-out").toFile()
        try {
            val folder = Path(root.path)
            val skip = FolderArchiveOptions { links = FolderLinks.SKIP }
            for ((label, writer) in listOf<Pair<String, (ArchiveFileSink) -> ArchiveWriter>>("wim" to { WimWriter.writer(it) }, "cab" to { CabWriter.writer(it) })) {
                val into = File(out, "out.$label")
                assertEquals(names.size - 2, archive(folder, Path(into.path), skip, writer = writer), label)
                val bytes = into.readBytes()
                val listed = listing(bytes).sortedBy { it.first }
                val expected = if (label == "cab") names.filter { data(it) != null } else names - listOf("b/link", "dl")
                assertEquals(expected, listed.map { it.first }, label)
                for ((name, _, content) in listed) data(name)?.let { assertContentEquals(it, content, "$label: $name") }
                archive(folder, Path(into.path), skip, writer = writer)
                assertContentEquals(bytes, into.readBytes(), "$label: the same folder gives the same bytes")
                assertFailsWith<ArchiveException>(label) { archive(folder, Path(into.path), writer = writer) }
                assertContentEquals(bytes, into.readBytes(), "$label: a failed archive leaves the old file")
                assertEquals(listOf(into.name), out.list()!!.filter { label in it }, "$label: no temporary file stays")
            }
        } finally {
            root.deleteTreeNoFollow()
            out.deleteTreeNoFollow()
        }
    }

    @Test
    fun linksOutOfTheFolderAreRefusedFollowedOrSkipped() = runTest {
        val root = tree()
        val outside = Files.createTempDirectory("archivekodec-outside").toFile()
        try {
            File(outside, "secret.txt").writeBytes(text)
            Files.createSymbolicLink(File(root, "b/out").toPath(), File(outside, "secret.txt").toPath())
            val folder = Path(root.path)
            val into = File(outside, "out.tar")
            assertFailsWith<ArchivePathException> { archive(folder, Path(into.path)) { TarStreamWriter(it) } }
            assertFalse(into.exists(), "a failed archive is deleted")
            assertFailsWith<ArchivePathException> { folderEntries(folder) }

            val followed = folderEntries(folder, FolderArchiveOptions { links = FolderLinks.FOLLOW_OUTSIDE })
            val out = followed.single { it.name == "b/out" }
            assertEquals(EntryType.FILE, out.type)
            assertContentEquals(text, out.openData().let { source -> ByteArray(text.size).also { var at = 0; while (at < it.size) at += source.read(it, at, it.size - at) } })
            assertEquals(EntryType.SYMBOLIC_LINK, followed.single { it.name == "b/link" }.type)

            val all = folderEntries(folder, FolderArchiveOptions { links = FolderLinks.FOLLOW })
            assertEquals(listOf("a.txt", "b", "b/c.bin", "b/d", "b/d/e.txt", "b/link", "b/out", "dl", "dl/e.txt", "z"), all.map { it.name })
            assertTrue(all.none { it.type == EntryType.SYMBOLIC_LINK })

            val skipped = folderEntries(folder, FolderArchiveOptions { links = FolderLinks.SKIP })
            assertEquals(listOf("a.txt", "b", "b/c.bin", "b/d", "b/d/e.txt", "z"), skipped.map { it.name })

            // A dangling link cannot be read, so it is refused unless links are skipped.
            File(root, "b/out").delete()
            Files.createSymbolicLink(File(root, "b/out").toPath(), File("missing").toPath())
            assertFailsWith<ArchivePathException> { folderEntries(folder) }
            assertEquals(skipped.map { it.name }, folderEntries(folder, FolderArchiveOptions { links = FolderLinks.SKIP }).map { it.name })
        } finally {
            root.deleteTreeNoFollow()
            outside.deleteTreeNoFollow()
        }
    }

    @Test
    fun aLoopOfFolderLinksIsRecordedOrRefused() = runTest {
        val root = tree()
        try {
            Files.createSymbolicLink(File(root, "b/d/up").toPath(), File("../..").toPath())
            val folder = Path(root.path)
            assertEquals("../..", folderEntries(folder).single { it.name == "b/d/up" }.linkTarget)
            assertFailsWith<ArchivePathException> { folderEntries(folder, FolderArchiveOptions { links = FolderLinks.FOLLOW }) }
        } finally {
            root.deleteTreeNoFollow()
        }
    }

    @Test
    fun anArchiveInsideTheFolderIsLeftOutAndCustomizeSetsMetadata() = runTest {
        val root = tree()
        try {
            val into = File(root, "self.zip")
            into.writeBytes(ByteArray(10))
            val options = FolderArchiveOptions {
                customize = { _, entry ->
                    entry.lastModified = ArchiveTime(1_700_000_000)
                    if (entry.type == EntryType.FILE) entry.mode = 0x1ED
                }
            }
            archive(Path(root.path), Path(into.path), options) { ZipStreamWriter(it) }
            ZipFile(into).use { zip ->
                assertEquals(listOf("a.txt", "b/", "b/c.bin", "b/d/", "b/d/e.txt", "b/link", "dl", "z/"), zip.entries().toList().map { it.name })
                assertEquals(1_700_000_000_000L, zip.getEntry("a.txt").lastModifiedTime.toMillis())
            }
        } finally {
            root.deleteTreeNoFollow()
        }
    }

    @Test
    fun zipEditorWorksOnAFileInPlace() = runTest {
        val root = tree()
        val out = Files.createTempDirectory("archivekodec-edit").toFile()
        try {
            val file = File(out, "a.zip")
            archive(Path(root.path), Path(file.path), FolderArchiveOptions { links = FolderLinks.SKIP }) { ZipStreamWriter(it) }
            val first = file.readBytes()
            FileRandomAccessSource(file.path).use { source ->
                FileRandomAccessSink(file.path, truncate = false).use { sink ->
                    ZipEditor.append(source, sink, listOf(EntrySpec.file("new.txt", text)))
                }
            }
            // Everything before the old central directory is untouched.
            val directory = java.nio.ByteBuffer.wrap(first, first.size - 22 + 16, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            assertContentEquals(first.copyOf(directory), file.readBytes().copyOf(directory))
            FileRandomAccessSource(file.path).use { source ->
                FileRandomAccessSink(file.path, truncate = false).use { sink ->
                    assertEquals(1, ZipEditor.delete(source, sink, listOf("b/c.bin"), compact = true))
                }
            }
            ZipFile(file).use { zip ->
                assertEquals(listOf("a.txt", "b/", "b/d/", "b/d/e.txt", "z/", "new.txt"), zip.entries().toList().map { it.name })
                assertContentEquals(text, zip.getInputStream(zip.getEntry("new.txt")).readBytes())
                assertContentEquals(text, zip.getInputStream(zip.getEntry("a.txt")).readBytes())
            }
            assertTrue(file.length() < first.size - noise.size / 2)
        } finally {
            root.deleteTreeNoFollow()
            out.deleteTreeNoFollow()
        }
    }

    @Test
    fun aFileSinkTakesSequentialAndPlacedWrites() {
        val placed = ByteArrayRandomAccessSink()
        val sink = ArchiveFileSink(placed)
        sink.write(noise, 0, 10)
        sink.write(noise, 10, 70_000)
        sink.write(noise, 70_010, 5)
        assertEquals(70_015L, sink.size)
        // A placed write sends what is gathered first, so it can replace it.
        sink.write(2, byteArrayOf(1, 2), 0, 2)
        sink.write(noise, 70_015, 1)
        sink.flush()
        val expected = noise.copyOf(70_016).also { it[2] = 1; it[3] = 2 }
        assertContentEquals(expected, placed.toByteArray())
    }

    private inline fun <T> FileRandomAccessSink.use(block: (FileRandomAccessSink) -> T): T = try { block(this) } finally { close() }

    private inline fun <T> FileRandomAccessSource.use(block: (FileRandomAccessSource) -> T): T = try { block(this) } finally { close() }

    @Test
    fun aFailedArchiveKeepsTheOldFile() = runTest {
        val root = tree()
        val out = Files.createTempDirectory("archivekodec-out").toFile()
        try {
            val into = File(out, "out.tar").apply { writeBytes(text) }
            assertFailsWith<IllegalStateException> {
                archive(Path(root.path), Path(into.path), progress = { _, _ -> error("stop") }) { TarStreamWriter(it) }
            }
            assertContentEquals(text, into.readBytes())
            assertEquals(listOf("out.tar"), out.list()!!.toList())
        } finally {
            root.deleteTreeNoFollow()
            out.deleteTreeNoFollow()
        }
    }
}
