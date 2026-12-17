package io.github.yuroyami.archivekodec.sevenzip

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipCoder
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.lzma.BranchArchitecture
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-sevenzip works with only the modules it depends on beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class SevenZipAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.cab.CabReader",
            "io.github.yuroyami.archivekodec.archive.iso.IsoReader",
            "io.github.yuroyami.archivekodec.archive.rar.RarReader",
            "io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader",
            "io.github.yuroyami.archivekodec.archive.tar.TarReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder",
            "io.github.yuroyami.archivekodec.codec.deflate.Inflate",
            "io.github.yuroyami.archivekodec.codec.lz4.Lz4",
            "io.github.yuroyami.archivekodec.codec.lzw.Lzw",
            "io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-sevenzip")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsReadersRunAlone() {
        // No fixture travels with this module; the core's tests read real archives. Here the
        // readers detect nothing in bytes that are no archive, and refuse to list them.
        val junk = ByteArray(65_536) { (it * 31 % 251).toByte() }
        assertNull(FormatRegistry.of(SevenZipReader.FORMAT).detect(ByteArrayRandomAccessSource(junk)))
        for (spec in listOf(SevenZipReader.FORMAT)) {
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
    fun itsWriterRunsAlone() {
        // LZMA2 under the x86 filter, AES and the header: all within this module and its dependencies.
        val data = ByteArray(100_000) { (it % 97 + it / 1000).toByte() }
        val options = SevenZipWriteOptions {
            methods = listOf(SevenZipCoder.branch(BranchArchitecture.X86), SevenZipCoder.lzma2())
            password = "pw".toCharArray()
            encryptHeaders = true
            keyDerivationPower = 4
        }
        val archive = SevenZipWriter.writeEntries(listOf(EntrySpec.directory("d"), EntrySpec.file("d/a", data)), sevenZip = options)
        SevenZipReader(ByteArrayRandomAccessSource(archive), ArchiveOpenOptions { password = ArchivePasswordProvider.of("pw") }).use { reader ->
            assertEquals(listOf("d", "d/a"), reader.entries().map { it.name })
            assertContentEquals(data, reader.read(reader.entries()[1]))
        }
        // PPMd lives in another module, which the message names.
        val missing = assertFailsWith<ArchiveUnsupportedException> {
            SevenZipWriter.writeEntries(listOf(EntrySpec.file("a", data)), sevenZip = SevenZipWriteOptions { methods = listOf(SevenZipCoder.ppmd()) })
        }
        assertTrue("archivekodec-ppmd" in missing.message!!, missing.message)
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.sevenzip" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.sevenzip")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.sevenzip"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.lzma" })
    }
}
