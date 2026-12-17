package io.github.yuroyami.archivekodec.dmg

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.dmg.DmgReader
import io.github.yuroyami.archivekodec.archive.dmg.HfsReader
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.base.ArchiveException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-dmg works with only the modules it depends on beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class DmgAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.cpio.CpioReader",
            "io.github.yuroyami.archivekodec.archive.iso.IsoReader",
            "io.github.yuroyami.archivekodec.archive.rpm.RpmReader",
            "io.github.yuroyami.archivekodec.archive.xar.XarReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs",
            "io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-dmg")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsReadersRunAlone() {
        // No fixture travels with this module; the core's tests read real images. Here the
        // readers detect nothing in bytes that are no image, and refuse to list them.
        val junk = ByteArray(65_536) { (it * 31 % 251).toByte() }
        assertNull(FormatRegistry.of(DmgReader.FORMAT, HfsReader.FORMAT).detect(ByteArrayRandomAccessSource(junk)))
        assertFailsWith<ArchiveException> {
            DmgReader.FORMAT.open(ByteArrayRandomAccessSource(junk), ArchiveOpenOptions.DEFAULT).use { it.entries() }
        }
        assertFailsWith<ArchiveException> {
            HfsReader.FORMAT.open(ByteArrayRandomAccessSource(junk), ArchiveOpenOptions.DEFAULT).use { it.entries() }
        }
        // A trailer whose property list lies outside the image is refused as damage.
        val image = ByteArray(4096).also { b ->
            "koly".encodeToByteArray().copyInto(b, 4096 - 512)
            b[4096 - 512 + 7] = 4
            b[4096 - 512 + 10] = 0x02
            b[4096 - 512 + 216 + 6] = 0x7F
            b[4096 - 512 + 224 + 7] = 100
        }
        assertEquals(DmgReader.FORMAT, FormatRegistry.of(DmgReader.FORMAT).detect(ByteArrayRandomAccessSource(image)))
        assertFailsWith<ArchiveException> { DmgReader(ByteArrayRandomAccessSource(image)).use { it.entries() } }
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.dmg" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.dmg")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.dmg"), descriptor.exports().map { it.source() }.toSet())
        for (module in listOf("flate", "bzip2", "lzma", "lzfse")) {
            assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.$module" }, module)
        }
    }
}
