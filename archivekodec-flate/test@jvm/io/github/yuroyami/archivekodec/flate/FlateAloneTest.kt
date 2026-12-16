package io.github.yuroyami.archivekodec.flate

import io.github.yuroyami.archivekodec.codec.deflate.Deflate
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.wrapper.Gzip
import io.github.yuroyami.archivekodec.wrapper.Zlib
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The first proof of the split (design/stage-1-module-boundaries.md, D6): a consumer of
 * archivekodec-flate gets DEFLATE, gzip and zlib with only the base module beside it. These tests
 * run on that module's own classpath, so a class of another module is not there to be found.
 */
class FlateAloneTest {
    private val loader = javaClass.classLoader

    @Test
    fun noOtherModuleIsReachable() {
        val absent = listOf(
            "io.github.yuroyami.archivekodec.ArchiveKodec",
            "io.github.yuroyami.archivekodec.Codecs",
            "io.github.yuroyami.archivekodec.archive.ArchiveReader",
            "io.github.yuroyami.archivekodec.archive.FormatRegistry",
            "io.github.yuroyami.archivekodec.archive.zip.ZipReader",
            "io.github.yuroyami.archivekodec.archive.tar.TarReader",
            "io.github.yuroyami.archivekodec.codec.zstd.ZstdDecoder",
            "io.github.yuroyami.archivekodec.codec.brotli.BrotliDecoder",
            "io.github.yuroyami.archivekodec.codec.lzma.Xz",
        )
        for (name in absent) {
            try {
                Class.forName(name, false, loader)
                fail("$name is reachable from archivekodec-flate")
            } catch (_: ClassNotFoundException) {
            }
        }
        // The module itself, and base, are there.
        Class.forName("io.github.yuroyami.archivekodec.codec.deflate.Inflate", false, loader)
        Class.forName("io.github.yuroyami.archivekodec.codec.Codec", false, loader)
    }

    @Test
    fun everyCodecRoundTrips() {
        val data = ByteArray(100_000) { (it * 31 % 251).toByte() }
        assertContentEquals(data, Inflate.inflate(Deflate.encode(data), ArchiveLimits.DEFAULT))
        assertContentEquals(data, Gzip.decompress(Gzip.compress(data), ArchiveLimits.DEFAULT))
        assertContentEquals(data, Zlib.decompress(Zlib.compress(data), ArchiveLimits.DEFAULT))
        for (codec in FlateCodecs.ALL) assertContentEquals(data, codec.decompress(codec.compress(data)), codec.id.name)
    }

    @Test
    fun theJarDescribesItsModule() {
        // Each jar on the test classpath carries one; the JDK's modules carry their own.
        val descriptor = loader.getResources("module-info.class").toList()
            .map { url -> url.openStream().use { java.lang.module.ModuleDescriptor.read(it) } }
            .firstOrNull { it.name() == "io.github.yuroyami.archivekodec.flate" }
            ?: fail("no module-info.class for io.github.yuroyami.archivekodec.flate")
        assertEquals(setOf("io.github.yuroyami.archivekodec.codec.deflate", "io.github.yuroyami.archivekodec.wrapper"), descriptor.exports().map { it.source() }.toSet())
        assertTrue(descriptor.requires().any { it.name() == "io.github.yuroyami.archivekodec.base" })
    }
}
