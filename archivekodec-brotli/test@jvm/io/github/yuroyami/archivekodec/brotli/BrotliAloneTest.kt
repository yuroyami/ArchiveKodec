package io.github.yuroyami.archivekodec.brotli

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * archivekodec-brotli works with only the modules it depends on beside it (design/stage-3-module-split.md,
 * D6). These tests run on that module's own classpath, so a class of another module is not there.
 */
class BrotliAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        for (name in listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.ArchiveReader",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.codec.lzw.Lzw",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder",
            "io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Decoder",
            "io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodec",
            "io.github.yuroyami.archivekodec.codec.lzma.Xz",
            "io.github.yuroyami.archivekodec.codec.lz4.Lz4",
            "io.github.yuroyami.archivekodec.codec.brotli.encoder.BrotliEncoderCodecs",
        )) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-brotli")
            } catch (_: ClassNotFoundException) {
            }
        }
    }

    @Test
    fun everyCodecRoundTrips() {
        val data = ByteArray(100_000) { (it * 31 % 251).toByte() }
        var registry = CodecRegistry.EMPTY
        for (codec in BrotliCodecs.ALL) {
            assertContentEquals(data, codec.decompress(codec.compress(data)), codec.id.name)
            registry = registry.with(codec)
        }
        for (codec in BrotliCodecs.ALL) assertSame(codec, registry.byId(codec.id))
    }

    @Test
    fun onlyQualitiesZeroAndOneEncodeWithoutTheEncoderModule() {
        val codec = BrotliCodecs.BROTLI
        assertEquals(0..1, codec.levels)
        val data = ByteArray(300_000) { (it * 7 % 97 + it / 1000).toByte() }
        for (quality in 0..1) {
            assertContentEquals(data, codec.decompress(codec.compress(data, LevelOptions(quality))), "level $quality")
            val options = BrotliOptions { this.quality = quality }
            assertContentEquals(data, codec.decompress(codec.compress(data, options)), "quality $quality")
            val out = ByteArrayBuilder()
            val session = codec.encoder(ByteSink { b, o, l -> out.append(b, o, l) }, options)
            session.write(data, 0, data.size)
            session.finish()
            assertContentEquals(data, codec.decompress(out.toByteArray()), "session quality $quality")
        }
        for (quality in 2..11) {
            val byLevel = assertFailsWith<IllegalArgumentException> { codec.compress(data, LevelOptions(quality)) }
            assertTrue("archivekodec-brotli-encoder" in byLevel.message.orEmpty(), byLevel.message)
            val byOptions = assertFailsWith<IllegalArgumentException> { codec.compress(data, BrotliOptions { this.quality = quality }) }
            assertTrue("archivekodec-brotli-encoder" in byOptions.message.orEmpty(), byOptions.message)
            assertFailsWith<IllegalArgumentException> {
                codec.encoder(ByteSink { _, _, _ -> }, BrotliOptions { this.quality = quality })
            }
        }
        assertFailsWith<IllegalArgumentException> { codec.compress(data, LevelOptions(12)) }
    }

    @Test
    fun theJarDescribesItsModule() {
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.brotli" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.brotli")
        assertEquals(setOf("io.github.yuroyami.archivekodec.codec.brotli"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.flate" })
    }
}
