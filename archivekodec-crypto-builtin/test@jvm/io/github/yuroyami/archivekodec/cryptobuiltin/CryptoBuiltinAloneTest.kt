package io.github.yuroyami.archivekodec.cryptobuiltin

import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-crypto-builtin works with only the modules it depends on beside it.
 * These tests run on that module's own classpath, so a class of another module is not there.
 */
class CryptoBuiltinAloneTest {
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
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder",
            "io.github.yuroyami.archivekodec.codec.deflate.Inflate",
            "io.github.yuroyami.archivekodec.codec.lz4.Lz4",
            "io.github.yuroyami.archivekodec.codec.lzma.Xz",
            "io.github.yuroyami.archivekodec.codec.lzw.Lzw",
            "io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder",
            "io.github.yuroyami.archivekodec.archive.ArchiveReader",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-crypto-builtin")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun hmacAndPbkdf2MatchPublishedVectors() {
        // RFC 6070, test vector 2: "password", "salt", 2 iterations.
        val key = BuiltInCryptoProvider.pbkdf2(CryptoHash.SHA1, "password".encodeToByteArray(), "salt".encodeToByteArray(), 2, 20)
        assertEquals("ea6c014dc72d6f8ccd1ed92ace1d41f0d8de8957", key.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
        assertEquals(16, BuiltInCryptoProvider.randomBytes(16).size)
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.crypto.builtin" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.crypto.builtin")
        assertEquals(setOf("io.github.yuroyami.archivekodec.crypto.builtin"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.base" })
    }
}
