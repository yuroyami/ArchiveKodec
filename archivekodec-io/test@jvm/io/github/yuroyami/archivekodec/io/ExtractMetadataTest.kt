package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.archive.use
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking

/** What extractTo restores besides the bytes, seen through `java.nio.file`. */
class ExtractMetadataTest {
    private val time = 1_000_000_000L // 2001-09-09

    private val archive = TarWriter.write(
        listOf(
            EntrySpec.directory("d/") { mode = 0x16D; lastModified = ArchiveTime(time) }, // 0555
            EntrySpec.file("d/run.sh", "#!/bin/sh".encodeToByteArray()) { mode = 0x1ED; lastModified = ArchiveTime(time) }, // 0755
            EntrySpec.file("root", ByteArray(3)) { mode = 0x9ED }, // 04755
            EntrySpec.file("plain", ByteArray(1)) { mode = 0x180; lastModified = ArchiveTime(time) }, // 0600
        ),
    )

    private fun inFolder(block: suspend (File) -> Unit) {
        val out = Files.createTempDirectory("archivekodec-metadata").toFile()
        try {
            if ("posix" in out.toPath().fileSystem.supportedFileAttributeViews()) runBlocking { block(out) }
        } finally {
            out.deleteTreeNoFollow()
        }
    }

    private fun mode(file: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))

    @Test
    fun permissionsAndTimesComeBack() = inFolder { out ->
        ArchiveKodec.open(archive).use { it.extractTo(out.path) }
        assertEquals("rwxr-xr-x", mode(File(out, "d/run.sh")))
        assertEquals("rwxr-xr-x", mode(File(out, "root")))
        assertEquals("rw-------", mode(File(out, "plain")))
        assertEquals("r-xr-xr-x", mode(File(out, "d")))
        for (name in listOf("d", "d/run.sh", "plain")) assertEquals(time * 1000, File(out, name).lastModified(), name)
    }

    @Test
    fun bothCanBeTurnedOff() = inFolder { out ->
        ArchiveKodec.open(archive).use { it.extractTo(out.path, ExtractOptions { restorePermissions = false; restoreTimes = false }) }
        assertTrue(!File(out, "d/run.sh").canExecute())
        assertTrue(File(out, "d").canWrite())
        assertTrue(File(out, "plain").lastModified() > time * 1000)
    }

    @Test
    fun workRunsOnTheGivenDispatcher() = inFolder { out ->
        val executor = Executors.newSingleThreadExecutor { Thread(it, "extraction") }
        try {
            val names = HashSet<String>()
            val progress = ProgressSink { _, _ -> names += Thread.currentThread().name.substringBefore(" @") }
            executor.asCoroutineDispatcher().let { dispatcher ->
                ArchiveKodec.open(archive).use { it.extractTo(out.path, progress = progress, dispatcher = dispatcher) }
            }
            assertEquals(setOf("extraction"), names)
        } finally {
            executor.shutdown()
        }
    }
}
