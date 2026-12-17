package io.github.yuroyami.archivekodec.lha

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.lha.LhaReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-lha works with only the modules it depends on beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class LhaAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.xar.XarReader",
            "io.github.yuroyami.archivekodec.archive.tar.TarReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs",
            "io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs",
            "io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-lha")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsReaderRunsAlone() {
        // No fixture travels with this module; the core's tests read real archives. Here the
        // reader detects nothing in bytes that are no archive, and refuses to list them.
        val junk = ByteArray(65_536) { (it * 31 % 251 + 1).toByte() }
        assertNull(FormatRegistry.of(LhaReader.FORMAT).detect(ByteArrayRandomAccessSource(junk)))
        assertFailsWith<ArchiveException> {
            LhaReader.FORMAT.open(ByteArrayRandomAccessSource(junk), ArchiveOpenOptions.DEFAULT).use { it.entries() }
        }
        // One stored member, "a" holding "hi", in a level 0 header with its checksum and CRC-16.
        val header = byteArrayOf(0, 0) + "-lh0-".encodeToByteArray() + le(2) + le(2) + le(0) + byteArrayOf(0x20, 0) +
            byteArrayOf(1, 'a'.code.toByte()) + byteArrayOf(0, 0)
        header[0] = (header.size - 2).toByte()
        val crc = crc16("hi".encodeToByteArray())
        header[header.size - 2] = crc.toByte()
        header[header.size - 1] = (crc shr 8).toByte()
        header[1] = header.drop(2).sumOf { it.toInt() and 0xFF }.toByte()
        val archive = header + "hi".encodeToByteArray() + byteArrayOf(0)
        LhaReader(ByteArrayRandomAccessSource(archive)).use { lha ->
            val entry = lha.entries().single()
            assertEquals("a", entry.name)
            assertEquals("hi", lha.read(entry).decodeToString())
        }
    }

    private fun le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    private fun crc16(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
        }
        return crc
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.lha" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.lha")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.lha"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.archive.api" })
    }
}
