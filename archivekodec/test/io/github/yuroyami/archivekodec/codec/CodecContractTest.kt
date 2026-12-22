package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What every codec of the registry promises alike. */
@OptIn(ArchiveKodecImplementationApi::class)
class CodecContractTest {
    private val sample = "The same words, again and again. ".repeat(400).encodeToByteArray() + Random(310).nextBytes(3000)

    /** Codecs whose format has no redundancy: any bytes decode, or a cut stream is a shorter valid one. */
    private val unchecked = setOf(CodecId.STORE)

    /** Damaged data fails with [ArchiveFormatException] in every codec, from an array and from a source (#310). */
    @Test
    fun damagedDataThrowsArchiveFormatException() {
        for (id in Codecs.REGISTRY.implemented.distinct()) {
            if (id in unchecked) continue
            val encoder = Codecs.REGISTRY.encoder(id) ?: continue
            val decoder = Codecs.REGISTRY.decoder(id) ?: continue
            val good = encoder.compress(sample)
            val random = Random(id.name.hashCode())
            val damaged = List(8) { good.copyOf(good.size * (it + 1) / 10) } +
                List(60) { good.copyOf().also { bytes -> repeat(1 + it % 4) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() } } }
            var refused = 0
            for ((i, bytes) in damaged.withIndex()) {
                val routes = listOf<Pair<String, () -> Unit>>(
                    "array" to { decoder.decompress(bytes, ArchiveLimits.DEFAULT) },
                    "source" to { decoder.decompress(ByteSource.of(bytes), { _, _, _ -> }, ArchiveLimits.DEFAULT) },
                )
                for ((route, decode) in routes) {
                    try {
                        decode()
                    } catch (error: ArchiveException) {
                        refused++
                        // A changed header can also ask for a feature or a size that is refused.
                        val header = i >= 8 && (error is ArchiveUnsupportedException || error is DecompressionBombException)
                        assertTrue(header || error is ArchiveFormatException, "${id.name} $route $i: ${error::class.simpleName} ${error.message}")
                    }
                }
            }
            assertTrue(refused > 0, "${id.name} accepted every damaged stream")
        }
    }

    private class CountingEncoder(private val encoder: Encoder) : Encoder by encoder {
        var compressed = 0
        override fun compress(data: ByteArray): ByteArray = encoder.compress(data).also { compressed++ }
        override fun compress(data: ByteArray, options: CodecOptions): ByteArray = encoder.compress(data, options).also { compressed++ }
        override fun encoder(sink: ByteSink): EncoderSession = encoder.encoder(sink).also { compressed++ }
        override fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession = encoder.encoder(sink, options).also { compressed++ }
    }

    /** Options are checked without an encode, so a writer encodes each entry once and a refused one never (#309). */
    @Test
    fun anOptionsCheckCompressesNothing() {
        val counting = CountingEncoder(Codecs.ZSTD)
        val registry = Codecs.REGISTRY.withMethodEncoder("zip", "93", EncoderMethod(counting))
        val options = ZipWriteOptions { codecs = registry }
        fun entry(name: String, given: CodecOptions) = EntrySpec.file(name, sample) { method = CodecId.ZSTD; this.options = given }
        val zip = ZipWriter.write(List(3) { entry("$it", LevelOptions(3)) }, options)
        assertTrue(zip.isNotEmpty())
        assertEquals(3, counting.compressed)
        assertFailsWith<IllegalArgumentException> { ZipWriter.write(listOf(entry("bad", LevelOptions(99))), options) }
        assertEquals(3, counting.compressed)
    }

    /** Each codec with levels takes its lowest and highest one in [Encoder.check], and no other class's options. */
    @Test
    fun everyLevelRangePassesItsOwnCheck() {
        for (id in Codecs.REGISTRY.implemented.distinct()) {
            val codec = Codecs.REGISTRY.byId(id) ?: continue
            val levels = codec.levels ?: continue
            for (level in listOf(levels.first, levels.last)) codec.check(LevelOptions(level))
            assertFailsWith<IllegalArgumentException>(id.name) { codec.check(LevelOptions(levels.last + 1)) }
        }
    }

    /** An encoder session is a sink, so an archive writer writes into it with no adapter (#309). */
    @Test
    fun aTarStreamWritesIntoAGzipSession() {
        val out = ByteArrayBuilder()
        Codecs.GZIP.encoder({ bytes, offset, length -> out.append(bytes, offset, length) }).use { gzip ->
            val tar = TarStreamWriter(gzip)
            tar.put(EntrySpec.file("a.bin", sample))
            tar.finish()
            gzip.finish()
        }
        TarReader(ByteArrayRandomAccessSource(Codecs.GZIP.decompress(out.takeByteArray()))).use { reader ->
            assertContentEquals(sample, reader.read(reader.entries().single()))
        }
    }
}
