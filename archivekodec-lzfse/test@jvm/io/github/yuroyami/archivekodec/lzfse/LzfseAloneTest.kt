package io.github.yuroyami.archivekodec.lzfse

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseCodecs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-lzfse works with only archivekodec-base beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class LzfseAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.ArchiveReader",
            "io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs",
            "io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-lzfse")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun itsDecodersRunAlone() {
        // "hello" in a raw block, then the end-of-stream block, as `lzfse -encode` writes it.
        val stream = "bvx-".encodeToByteArray() + byteArrayOf(5, 0, 0, 0) + "hello".encodeToByteArray() + "bvx$".encodeToByteArray()
        assertEquals("hello", Lzfse.decompress(stream).decodeToString())
        val registry = LzfseCodecs.register(CodecRegistry.EMPTY)
        assertSame(LzfseCodecs.LZFSE, registry.decoder(Lzfse.ID))
        assertSame(LzfseCodecs.LZVN, registry.decoder(Lzfse.LZVN_ID))
        assertSame(LzfseCodecs.LZFSE, registry.encoder(Lzfse.ID))
        assertSame(LzfseCodecs.LZVN, registry.encoder(Lzfse.LZVN_ID))
        assertEquals("hello", registry.decoder(Lzfse.ID)!!.decompress(stream).decodeToString())
        assertFailsWith<ArchiveFormatException> { Lzfse.decompress(stream.copyOf(stream.size - 1)) }
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.lzfse" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.lzfse")
        assertEquals(setOf("io.github.yuroyami.archivekodec.codec.lzfse"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.base" })
    }
}
