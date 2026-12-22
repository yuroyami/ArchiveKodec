package io.github.yuroyami.archivekodec.xar

import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.archive.xar.XarXml
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.xar.XarReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-xar works with only the modules it depends on beside it.
 * These tests run on that module's own classpath, so a class of another module is not there.
 */
class XarAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.lha.LhaReader",
            "io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader",
            "io.github.yuroyami.archivekodec.archive.tar.TarReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs",
            "io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-xar")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsReaderRunsAlone() {
        // No fixture travels with this module; the core's tests read real archives. Here the
        // reader detects nothing in bytes that are no archive, and refuses to list them.
        val junk = ByteArray(65_536) { (it * 31 % 251).toByte() }
        assertNull(FormatRegistry.of(XarReader.FORMAT).detect(ByteArrayRandomAccessSource(junk)))
        assertFailsWith<ArchiveException> {
            XarReader.FORMAT.open(ByteArrayRandomAccessSource(junk), ArchiveOpenOptions.DEFAULT).use { it.entries() }
        }
        // A header with an empty table of contents is refused as damage, not with another exception.
        val header = "xar!".encodeToByteArray() + byteArrayOf(0, 28, 0, 1) + ByteArray(20)
        assertFailsWith<ArchiveException> { XarReader(ByteArrayRandomAccessSource(header)).use { it.entries() } }
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.xar" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.xar")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.xar"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.lzfse" })
    }

    @Test
    fun theParsedTableOfContentsCountsAgainstTheDecoderMemory() {
        // 100,000 four-byte elements make a tree many times larger than their text.
        val text = "<xar>" + "<a/>".repeat(100_000) + "</xar>"
        assertEquals(100_000, XarXml(text).parse().children.size)
        assertFailsWith<DecompressionBombException> {
            XarXml(text, maxMemory = 4L shl 20).parse()
        }
    }
}
