package io.github.yuroyami.archivekodec.iso

import kotlin.test.assertContentEquals
import io.github.yuroyami.archivekodec.archive.iso.RockRidge
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-iso works with only the modules it depends on beside it.
 * These tests run on that module's own classpath, so a class of another module is not there.
 */
class IsoAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.cab.CabReader",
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
                fail("$name is reachable from archivekodec-iso")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsReadersRunAlone() {
        // No fixture travels with this module; the core's tests read real archives. Here the
        // readers detect nothing in bytes that are no archive, and refuse to list them.
        val junk = ByteArray(65_536) { (it * 31 % 251).toByte() }
        assertNull(FormatRegistry.of(IsoReader.FORMAT).detect(ByteArrayRandomAccessSource(junk)))
        for (spec in listOf(IsoReader.FORMAT)) {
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
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.iso" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.iso")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.iso"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.archive.api" })
        // zisofs files are zlib streams.
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.flate" })
    }

    @Test
    fun aCharacterMayBeSplitBetweenTwoNameRecords() {
        val name = "é".encodeToByteArray()
        fun nm(flags: Int, part: ByteArray) = byteArrayOf('N'.code.toByte(), 'M'.code.toByte(), (5 + part.size).toByte(), 1, flags.toByte()) + part
        val parsed = RockRidge.parse(nm(1, name.copyOf(1)) + nm(0, name.copyOfRange(1, 2))) { _, _, _ -> error("no continuation") }
        assertContentEquals(name, parsed.name)
    }
}
