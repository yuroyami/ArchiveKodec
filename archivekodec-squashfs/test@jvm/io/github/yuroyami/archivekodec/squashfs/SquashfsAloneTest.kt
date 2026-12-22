package io.github.yuroyami.archivekodec.squashfs

import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriteOptions
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter
import io.github.yuroyami.archivekodec.base.ArchiveException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-squashfs works with only the modules it depends on beside it.
 * These tests run on that module's own classpath, so a class of another module is not there.
 */
class SquashfsAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.cab.CabReader",
            "io.github.yuroyami.archivekodec.archive.iso.IsoReader",
            "io.github.yuroyami.archivekodec.archive.rar.RarReader",
            "io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader",
            "io.github.yuroyami.archivekodec.archive.tar.TarReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder",
            "io.github.yuroyami.archivekodec.codec.lzw.Lzw",
            "io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec",
            "io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-squashfs")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsReadersRunAlone() {
        // No fixture travels with this module; the core's tests read real archives. Here the
        // readers detect nothing in bytes that are no archive, and refuse to list them.
        val junk = ByteArray(65_536) { (it * 31 % 251).toByte() }
        assertNull(FormatRegistry.of(SquashfsReader.FORMAT).detect(ByteArrayRandomAccessSource(junk)))
        for (spec in listOf(SquashfsReader.FORMAT)) {
            assertFailsWith<ArchiveException>(spec.id.toString()) {
                val reader = spec.open(ByteArrayRandomAccessSource(junk), ArchiveOpenOptions.DEFAULT)
                try {
                    reader.entries()
                } finally {
                    reader.close()
                }
            }
        }
    }

    @Test
    fun itsWriterRunsAloneWithEveryCompressor() {
        // SquashfsWriter.METHODS binds the encoders of the modules this one depends on.
        val text = (0 until 2000).joinToString("") { "line $it\n" }.encodeToByteArray()
        for (compression in SquashfsWriter.Compression.entries) {
            val image = SquashfsWriter.write(
                listOf(EntrySpec.file("dir/text.txt", text), EntrySpec.symbolicLink("link", "dir/text.txt")),
                SquashfsWriteOptions { this.compression = compression; blockSize = 4096 },
            )
            val reader = SquashfsReader(ByteArrayRandomAccessSource(image))
            try {
                assertEquals(listOf("dir/", "dir/text.txt", "link"), reader.entries().map { it.name }, compression.name)
                assertContentEquals(text, reader.read(reader.entries().single { it.name == "dir/text.txt" }), compression.name)
            } finally {
                reader.close()
            }
        }
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.squashfs" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.squashfs")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.squashfs"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.zstd" })
    }
}
