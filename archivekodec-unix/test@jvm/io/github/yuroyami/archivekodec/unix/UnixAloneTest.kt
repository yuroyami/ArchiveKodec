package io.github.yuroyami.archivekodec.unix

import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.ar.ArReader
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.fail

/** archivekodec-unix reads and writes TAR with only archive-api and base beside it. */
class UnixAloneTest {
    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.deflate.Inflate",
            "io.github.yuroyami.archivekodec.wrapper.Gzip",
        )) {
            try {
                Class.forName(name, false, javaClass.classLoader)
                fail("$name is reachable from archivekodec-unix")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun tarRoundTripsThroughItsOwnRegistry() {
        val data = "hello from tar".encodeToByteArray()
        val tar = TarWriter.write(listOf(EntrySpec.file("dir/hello.txt", data)))
        val formats = FormatRegistry.of(TarReader.FORMAT, ArReader.FORMAT, CpioReader.FORMAT)
        val source = ByteArrayRandomAccessSource(tar)
        val spec = formats.detect(source) ?: fail("TAR not detected")
        assertSame(TarReader.FORMAT, spec)
        val reader = spec.open(source, ArchiveOpenOptions.DEFAULT)
        try {
            val entry = reader.entries().single()
            assertEquals("dir/hello.txt", entry.name)
            assertContentEquals(data, reader.read(entry))
        } finally {
            reader.close()
        }
    }
}
