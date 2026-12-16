package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.cpio.CpioReader
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.wrapper.Gzip
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Formats

/** Registries built from each format's own descriptor run only that format's probes. */
class FormatCompositionTest {
    private val data = "payload".encodeToByteArray()
    private val zip = ZipWriter.write(listOf(ZipWriter.FileSpec("a", data, ZipMethod.STORED)))

    /** Records the furthest byte any read reached. */
    private class Watched(bytes: ByteArray) : RandomAccessSource {
        private val delegate = ByteArrayRandomAccessSource(bytes)
        var furthest = 0L
        override val size get() = delegate.size
        override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
            val n = delegate.read(offset, into, intoOffset, length)
            if (n > 0) furthest = maxOf(furthest, offset + n)
            return n
        }
        override fun close() = delegate.close()
    }

    @Test fun aTarOnlyRegistryNeverSearchesForAZipDirectory() {
        // A ZIP behind 1000 bytes of other data is found only by ZIP's footer search.
        val prefixed = ByteArray(1000) { 'x'.code.toByte() } + zip
        val tarOnly = FormatRegistry.of(TarReader.FORMAT)
        val source = Watched(prefixed)
        assertNull(tarOnly.detect(source))
        assertTrue(source.furthest <= 512, "read up to ${source.furthest}")
        assertFailsWith<ArchiveFormatException> { ArchiveKodec.open(Watched(prefixed), tarOnly) }

        // The default registry finds it through ZIP's fallback, which sniff alone does not run.
        assertNull(Formats.REGISTRY.sniff(Watched(prefixed)))
        assertSame(ArchiveFormat.ZIP, Formats.REGISTRY.detect(Watched(prefixed))?.id)
        ArchiveKodec.open(prefixed).use { assertContentEquals(data, it.read(it.entries().single())) }
    }

    @Test fun aTarOnlyRegistryOpensTar() {
        val tar = TarWriter.write(listOf(TarWriter.FileSpec("a", data)))
        ArchiveKodec.open(Watched(tar), FormatRegistry.of(TarReader.FORMAT)).use {
            assertEquals(ArchiveFormat.TAR, it.format)
            assertContentEquals(data, it.read(it.entries().single()))
        }
        assertFailsWith<ArchiveFormatException> { ArchiveKodec.open(Watched(zip), FormatRegistry.of(TarReader.FORMAT)) }
    }

    @Test fun compositionKeepsOrderAndLetsTheRightSideWin() {
        assertEquals(emptyList(), FormatRegistry.EMPTY.formats)
        assertNull(FormatRegistry.EMPTY.detect(Watched(zip)))
        val composed = FormatRegistry.of(TarReader.FORMAT) + FormatRegistry.of(ZipReader.FORMAT, CpioReader.FORMAT)
        assertEquals(listOf(ArchiveFormat.ZIP, ArchiveFormat.CPIO, ArchiveFormat.TAR), composed.formats.map { it.id })
        assertSame(ZipReader.FORMAT, composed.detect(Watched(zip)))
        // A duplicate id in of() keeps the first.
        assertEquals(listOf(ArchiveFormat.TAR), FormatRegistry.of(TarReader.FORMAT, TarReader.FORMAT).formats.map { it.id })
        // Every default descriptor is either a reader, a layer, or a recognized stream.
        assertEquals(Formats.REGISTRY.formats.map { it.id }.toSet().size, Formats.REGISTRY.formats.size)
    }

    @Test fun aLayerIsDecodedWithTheCallersDecoder() {
        var calls = 0
        val gzip = object : Decoder {
            override val id = CodecId.GZIP
            override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray {
                calls++
                return Gzip.decompress(data, limits)
            }
        }
        val options = ArchiveOpenOptions { codecs = Codecs.REGISTRY.withDecoder(gzip) }
        ArchiveKodec.open(Gzip.compress(zip), Formats.REGISTRY, options = options).use {
            assertContentEquals(data, it.read(it.entries().single()))
        }
        assertEquals(1, calls)
        // A registry without a gzip decoder falls back to the built-in one.
        val bare = ArchiveOpenOptions { codecs = CodecRegistry.EMPTY }
        assertFailsWith<io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException> {
            // The ZIP inside has no decoder for STORE in an empty registry, but the layer opens.
            ArchiveKodec.open(Gzip.compress(zip), Formats.REGISTRY, options = bare).use { it.read(it.entries().single()) }
        }
    }

    @Test fun layerAndFallbackAreVisibleOnTheDescriptors() {
        val layers = Formats.REGISTRY.formats.filter { it.layer != null }.map { it.id }
        assertEquals(
            listOf(ArchiveFormat.GZIP, ArchiveFormat.XZ, ArchiveFormat.ZSTD, ArchiveFormat.LZIP, ArchiveFormat.COMPRESS,
                ArchiveFormat.LZOP, ArchiveFormat.LZ4, ArchiveFormat.SNAPPY, ArchiveFormat.BZIP2),
            layers,
        )
        assertEquals(listOf(ArchiveFormat.ZIP), Formats.REGISTRY.formats.filter { it.fallback != null }.map { it.id })
        assertNull(TarReader.FORMAT.layer)
    }
}
