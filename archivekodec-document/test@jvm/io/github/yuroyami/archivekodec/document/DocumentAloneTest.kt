package io.github.yuroyami.archivekodec.document

import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.document.DocumentCodecs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-document works with only the modules it depends on beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class DocumentAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.ArchiveReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.deflate.Inflate",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder",
            "io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder",
            "io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec",
            "io.github.yuroyami.archivekodec.codec.lzma.Xz",
            "io.github.yuroyami.archivekodec.codec.lz4.Lz4",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-document")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun everyCodecRoundTrips() {
        val data = ByteArray(100_000) { (it * 31 % 251).toByte() }
        var registry = CodecRegistry.EMPTY
        for (codec in DocumentCodecs.ALL) {
            assertContentEquals(data, codec.decompress(codec.compress(data)), codec.id.name)
            registry = registry.with(codec)
        }
        for (codec in DocumentCodecs.ALL) assertSame(codec, registry.byId(codec.id))
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.document" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.document")
        assertEquals(setOf("io.github.yuroyami.archivekodec.codec.document", "io.github.yuroyami.archivekodec.codec.lzw", "io.github.yuroyami.archivekodec.codec.packbits", "io.github.yuroyami.archivekodec.codec.palmdoc", "io.github.yuroyami.archivekodec.codec.huffcdic"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.base" })
    }
}
