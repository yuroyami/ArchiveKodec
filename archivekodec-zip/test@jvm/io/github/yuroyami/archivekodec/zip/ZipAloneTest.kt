package io.github.yuroyami.archivekodec.zip

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-zip works with only the modules it depends on beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class ZipAloneTest {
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
            "io.github.yuroyami.archivekodec.archive.squashfs.SquashfsReader",
            "io.github.yuroyami.archivekodec.archive.tar.TarReader",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder",
            "io.github.yuroyami.archivekodec.codec.lz4.Lz4",
            "io.github.yuroyami.archivekodec.codec.lzma.Xz",
            "io.github.yuroyami.archivekodec.codec.lzw.Lzw",
            "io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-zip")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun anEncryptedZipRoundTripsThroughItsOwnRegistry() {
        val data = "hello from zip ".repeat(1000).encodeToByteArray()
        val zip = ZipWriter.write(listOf(ZipWriter.FileSpec("dir/hello.txt", data)), ZipEncryption("secret".toCharArray()))
        val source = ByteArrayRandomAccessSource(zip)
        val spec = FormatRegistry.of(ZipReader.FORMAT).detect(source) ?: fail("ZIP not detected")
        val reader = spec.open(source, ArchiveOpenOptions { password = ArchivePasswordProvider.of("secret") })
        try {
            val entry = reader.entries().single()
            assertEquals("dir/hello.txt", entry.name)
            assertContentEquals(data, reader.read(entry))
        } finally {
            reader.close()
        }
    }

    @Test
    fun aMethodOfAnotherModuleNamesThatModule() {
        val stored = ZipWriter.write(listOf(ZipWriter.FileSpec("a.txt", "abc".encodeToByteArray(), ZipMethod.STORED)))
        // Mark the member zstd (93) in its local header and its central directory entry.
        val zip = stored.copyOf()
        fun method(at: Int) { zip[at] = 93; zip[at + 1] = 0 }
        method(8)
        method((0 until zip.size - 4).first { zip[it] == 0x50.toByte() && zip[it + 1] == 0x4b.toByte() && zip[it + 2] == 1.toByte() && zip[it + 3] == 2.toByte() } + 10)
        val reader = ZipReader(ByteArrayRandomAccessSource(zip), ZipReader.METHODS)
        val error = try {
            assertFailsWith<ArchiveUnsupportedException> { reader.read(reader.entries().single()) }
        } finally {
            reader.close()
        }
        val message = error.message!!
        assertTrue("io.github.yuroyami:archivekodec-zstd" in message && "ZstdCodecs.register" in message, message)
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.zip" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.zip")
        assertEquals(setOf("io.github.yuroyami.archivekodec.archive.zip"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.crypto.builtin" })
    }
}
