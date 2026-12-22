package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sibling-file volume names, and a byte-split ZIP read from files where there is a file system. */
class SiblingVolumesTest {
    @Test
    fun namesFollowTheArchivers() {
        val sevenZip = SiblingVolumes("/data/set.7z.001")
        assertEquals("/data/set.7z.001", sevenZip.path(0))
        assertEquals("/data/set.7z.002", sevenZip.path(1))
        assertEquals("/data/set.7z.1000", sevenZip.path(999))
        assertEquals("set.7z.003", sevenZip.name(2))
        assertEquals("C:\\a\\b.zip.0011", SiblingVolumes("C:\\a\\b.zip.0010").path(1))
        val split = SiblingVolumes("dir/name.zip")
        assertEquals("dir/name.zip", split.path(0))
        assertEquals("dir/name.z01", split.path(1))
        assertEquals("dir/name.z99", split.path(99))
        assertEquals("dir/name.z100", split.path(100))
        assertEquals("NAME.Z07", SiblingVolumes("NAME.ZIP").path(7))
        // A split WIM's parts after the first: name2.swm, name3.swm, ...
        val wim = SiblingVolumes("dir/install.swm")
        assertEquals("dir/install.swm", wim.path(0))
        assertEquals("dir/install2.swm", wim.path(1))
        assertEquals("dir/install12.swm", wim.path(11))
        assertEquals("BOOT3.SWM", SiblingVolumes("BOOT.SWM").path(2))
        // RAR: a part number in the name, or the old .rar, .r00, .r01 names.
        val parts = SiblingVolumes("dir/set.part1.rar")
        assertEquals("dir/set.part2.rar", parts.path(1))
        assertEquals("dir/set.part10.rar", parts.path(9))
        assertEquals("set.part04.rar", SiblingVolumes("set.part01.rar").name(3))
        assertEquals("a.b.part003.RAR", SiblingVolumes("a.b.part002.RAR").path(1))
        val old = SiblingVolumes("dir/name.rar")
        assertEquals("dir/name.r00", old.path(1))
        assertEquals("dir/name.r99", old.path(100))
        assertEquals("dir/name.s00", old.path(101))
        assertEquals("NAME.R05", SiblingVolumes("NAME.RAR").path(6))
        assertNull(old.path(901)) // past name.z99
        assertEquals("dir/part1.r00", SiblingVolumes("dir/part1.rar").path(1))
        // Other names have no further volumes.
        assertNull(SiblingVolumes("plain.7z").path(1))
        assertNull(SiblingVolumes("archive.tar").volume(1))
        assertNull(SiblingVolumes("noextension").path(1))
        assertEquals("volume 1 of plain.7z", SiblingVolumes("plain.7z").name(1))
        // Names an archive gives itself stay in the folder.
        for (name in listOf("../up.cab", "a/b.cab", "a\\b.cab", "..", "")) assertNull(SiblingVolumes("dir/x.cab").volumeNamed(name))
    }

    @Test
    fun readsAByteSplitZipFromFiles() {
        val notes = (1..2000).joinToString("\n") { "line $it" }.encodeToByteArray()
        val noise = Random(3).nextBytes(5000)
        val whole = ZipWriter.write(listOf(EntrySpec.file("notes.txt", notes), EntrySpec.file("noise.bin", noise)))
        val base = try {
            Path(SystemTemporaryDirectory, "archivekodec-volumes-${Random.nextLong().toULong()}.zip")
        } catch (_: Throwable) {
            return // no file system here
        }
        val cuts = listOf(0, 1000, 4000, whole.size)
        val paths = (1 until cuts.size).map { Path("$base.${it.toString().padStart(3, '0')}") }
        try {
            try {
                for ((i, path) in paths.withIndex()) SystemFileSystem.sink(path).buffered().use { it.write(whole, cuts[i], cuts[i + 1]) }
            } catch (_: Throwable) {
                return // no writable file system here
            }
            val first = paths[0].toString()
            val source = try {
                FileRandomAccessSource(first)
            } catch (_: ArchiveUnsupportedException) {
                return
            }
            val reader = ArchiveKodec.open(source, ArchiveOpenOptions { volumes = SiblingVolumes(first) })
            assertEquals(listOf("notes.txt", "noise.bin"), reader.entries().map { it.name })
            assertContentEquals(notes, reader.read(reader.entries()[0]))
            assertContentEquals(noise, reader.read(reader.entries()[1]))
            reader.close()
            // Without the last part the reader names the file it could not find.
            SystemFileSystem.delete(paths.last())
            val short = ArchiveKodec.open(FileRandomAccessSource(first), ArchiveOpenOptions { volumes = SiblingVolumes(first) })
            val error = assertFailsWith<ArchiveFormatException> { short.entries() }
            assertTrue(error.message!!.contains(paths.last().name), error.toString())
            short.close()
        } finally {
            for (path in paths) runCatching { SystemFileSystem.delete(path, mustExist = false) }
        }
    }
}
