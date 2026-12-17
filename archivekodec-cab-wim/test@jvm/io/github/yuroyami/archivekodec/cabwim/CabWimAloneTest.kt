package io.github.yuroyami.archivekodec.cabwim

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-cab-wim works with only the modules it depends on beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class CabWimAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.iso.IsoReader",
            "io.github.yuroyami.archivekodec.archive.rar.RarReader",
            "io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader",
            "io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader",
            "io.github.yuroyami.archivekodec.archive.tar.TarReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder",
            "io.github.yuroyami.archivekodec.codec.lz4.Lz4",
            "io.github.yuroyami.archivekodec.codec.lzma.Xz",
            "io.github.yuroyami.archivekodec.codec.lzw.Lzw",
            "io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder",
            "io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-cab-wim")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsReadersRunAlone() {
        // No fixture travels with this module; the core's tests read real archives. Here the
        // readers detect nothing in bytes that are no archive, and refuse to list them.
        val junk = ByteArray(65_536) { (it * 31 % 251).toByte() }
        assertNull(FormatRegistry.of(CabReader.FORMAT, WimReader.FORMAT).detect(ByteArrayRandomAccessSource(junk)))
        for (spec in listOf(CabReader.FORMAT, WimReader.FORMAT)) {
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
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.cabwim" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.cabwim")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.cab", "io.github.yuroyami.archivekodec.archive.wim", "io.github.yuroyami.archivekodec.codec.cabwim", "io.github.yuroyami.archivekodec.codec.lzms", "io.github.yuroyami.archivekodec.codec.lznt1", "io.github.yuroyami.archivekodec.codec.lzx", "io.github.yuroyami.archivekodec.codec.quantum", "io.github.yuroyami.archivekodec.codec.xpress"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.flate" })
    }
}
