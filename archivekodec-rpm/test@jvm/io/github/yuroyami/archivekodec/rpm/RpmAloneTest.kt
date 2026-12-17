package io.github.yuroyami.archivekodec.rpm

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.rpm.RpmReader
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.base.ArchiveException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-rpm works with only the modules it depends on beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class RpmAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.lha.LhaReader",
            "io.github.yuroyami.archivekodec.archive.xar.XarReader",
            "io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.lzfse.Lzfse",
            "io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-rpm")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsReaderRunsAlone() {
        // No fixture travels with this module; the core's tests read real packages. Here the
        // reader detects nothing in bytes that are no package, and refuses to list them.
        val junk = ByteArray(65_536) { (it * 31 % 251).toByte() }
        assertNull(FormatRegistry.of(RpmReader.FORMAT).detect(ByteArrayRandomAccessSource(junk)))
        assertFailsWith<ArchiveException> {
            RpmReader.FORMAT.open(ByteArrayRandomAccessSource(junk), ArchiveOpenOptions.DEFAULT).use { it.entries() }
        }
        // A lead with no signature header after it is refused as damage, not with another exception.
        val lead = byteArrayOf(0xED.toByte(), 0xAB.toByte(), 0xEE.toByte(), 0xDB.toByte(), 3, 0) + ByteArray(90 + 32)
        assertEquals(RpmReader.FORMAT, FormatRegistry.of(RpmReader.FORMAT).detect(ByteArrayRandomAccessSource(lead)))
        assertFailsWith<ArchiveException> { RpmReader(ByteArrayRandomAccessSource(lead)).use { it.entries() } }
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.rpm" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.rpm")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.rpm"), descriptor.exports().map { it.source() }.toSet())
        for (module in listOf("unix", "flate", "bzip2", "lzma", "zstd")) {
            assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.$module" }, module)
        }
    }
}
