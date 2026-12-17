package io.github.yuroyami.archivekodec.brotli.encoder

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import io.github.yuroyami.archivekodec.codec.brotli.encoder.BrotliEncoderCodecs
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-brotli-encoder works with only the modules it depends on beside it
 * (design/stage-4-encoder-parity.md, D5). These tests run on that module's own classpath.
 */
class BrotliEncoderAloneTest {
    private val loader = javaClass.classLoader
    private val data = ByteArray(200_000) { (it * 7 % 97 + it / 1000).toByte() }

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.ArchiveReader",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-brotli-encoder")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun everyQualityRoundTrips() {
        val codec = BrotliEncoderCodecs.BROTLI
        assertEquals(0..11, codec.levels)
        for (quality in 0..11) {
            val packed = codec.compress(data, LevelOptions(quality))
            assertContentEquals(data, BrotliCodecs.BROTLI.decompress(packed), "quality $quality")
            val out = ByteArrayBuilder()
            val session = codec.encoder(ByteSink { b, o, l -> out.append(b, o, l) }, BrotliOptions { this.quality = quality })
            session.write(data, 0, data.size / 2)
            session.flush()
            session.write(data, data.size / 2, data.size - data.size / 2)
            session.finish()
            assertContentEquals(data, codec.decompress(out.toByteArray()), "session quality $quality")
        }
    }

    @Test
    fun theDefaultMatchesTheLeanCodec() {
        // Without options: the lean codec's highest quality, 1; the full codec brotli's default, 11.
        assertContentEquals(BrotliEncoderCodecs.BROTLI.compress(data, LevelOptions(1)), BrotliCodecs.BROTLI.compress(data))
        assertContentEquals(BrotliEncoderCodecs.BROTLI.compress(data, LevelOptions(11)), BrotliEncoderCodecs.BROTLI.compress(data))
        for (quality in 0..1) {
            val options = LevelOptions(quality)
            assertContentEquals(BrotliCodecs.BROTLI.compress(data, options), BrotliEncoderCodecs.BROTLI.compress(data, options))
        }
    }

    @Test
    fun theRegistryTakesTheFullCodec() {
        val registry = BrotliEncoderCodecs.register(CodecRegistry.EMPTY)
        assertSame(BrotliEncoderCodecs.BROTLI, registry.byId(BrotliEncoderCodecs.BROTLI.id))
        assertEquals(listOf(BrotliEncoderCodecs.BROTLI), BrotliEncoderCodecs.ALL)
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.brotli.encoder" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.brotli.encoder")
        assertEquals(setOf("io.github.yuroyami.archivekodec.codec.brotli.encoder"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.brotli" })
    }
}
