package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.lzma.LzmaMethods
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.document.DocumentCodecs
import io.github.yuroyami.archivekodec.codec.fast.FastCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Each codec module's object hands out the same codecs as the core's [Codecs]. */
class ModuleCodecsTest {
    @Test
    fun moduleObjectsAreTheCoreCodecs() {
        val pairs: List<Pair<Codec, Codec>> = listOf(
            FlateCodecs.DEFLATE to Codecs.DEFLATE, FlateCodecs.DEFLATE64 to Codecs.DEFLATE64,
            FlateCodecs.GZIP to Codecs.GZIP, FlateCodecs.ZLIB to Codecs.ZLIB,
            DocumentCodecs.LZW to Codecs.LZW, DocumentCodecs.COMPRESS to Codecs.COMPRESS,
            DocumentCodecs.PACKBITS to Codecs.PACKBITS, DocumentCodecs.PALMDOC to Codecs.PALMDOC,
            BrotliCodecs.BROTLI to Codecs.BROTLI, ZstdCodecs.ZSTD to Codecs.ZSTD, Bzip2Codecs.BZIP2 to Codecs.BZIP2,
            PpmdCodecs.PPMD to Codecs.PPMD,
            LzmaCodecs.LZMA to Codecs.LZMA, LzmaCodecs.LZMA2 to Codecs.LZMA2, LzmaCodecs.XZ to Codecs.XZ, LzmaCodecs.LZIP to Codecs.LZIP,
            FastCodecs.LZ4 to Codecs.LZ4, FastCodecs.SNAPPY to Codecs.SNAPPY, FastCodecs.SNAPPY_FRAMED to Codecs.SNAPPY_FRAMED,
            FastCodecs.LZOP to Codecs.LZOP,
        )
        for ((module, core) in pairs) assertSame(core, module, core.id.name)
        // Every codec of the core but STORE comes from one module.
        val modules = listOf(FlateCodecs.ALL, DocumentCodecs.ALL, BrotliCodecs.ALL, ZstdCodecs.ALL, Bzip2Codecs.ALL, PpmdCodecs.ALL, LzmaCodecs.ALL, FastCodecs.ALL).flatten()
        assertEquals(pairs.map { it.first }.toSet(), modules.toSet())
    }

    /**
     * The umbrella's registry is STORE plus every module's [register]; each registration binds
     * what the umbrella binds for its codecs, with the same decoders.
     */
    @Test
    fun moduleRegistrationsAddUpToTheUmbrellaRegistry() {
        val registrations: List<Pair<List<Codec>, (CodecRegistry) -> CodecRegistry>> = listOf(
            FlateCodecs.ALL to FlateCodecs::register, Bzip2Codecs.ALL to Bzip2Codecs::register,
            LzmaCodecs.ALL to LzmaCodecs::register, ZstdCodecs.ALL to ZstdCodecs::register,
            BrotliCodecs.ALL to BrotliCodecs::register, PpmdCodecs.ALL to PpmdCodecs::register,
            FastCodecs.ALL to FastCodecs::register, DocumentCodecs.ALL to DocumentCodecs::register,
        )
        val wire = listOf("zip" to "14", "zip" to "98", "7z" to "030101", "7z" to "21", "7z" to "03",
            "7z" to "040108", "7z" to "040109", "7z" to "040202", "7z" to "030401") +
            (1..6).map { "squashfs" to "$it" } + LzmaMethods.SEVEN_ZIP_BRANCH.keys.map { "7z" to it }
        val bound = mutableSetOf<Pair<String, String>>()
        for ((codecs, register) in registrations) {
            val alone = register(CodecRegistry.EMPTY)
            assertEquals(codecs.map { it.id }.toSet(), alone.implemented.toSet())
            for (codec in codecs) assertSame(codec, alone.byId(codec.id))
            for (method in 0..255) alone.idForZipMethod(method)?.let { assertEquals(it, Codecs.REGISTRY.idForZipMethod(method), "zip $method") }
            for ((format, method) in wire) alone.method(format, method)?.let {
                assertSame(Codecs.REGISTRY.method(format, method), it, "$format:$method")
                assertTrue(bound.add(format to method), "$format:$method bound twice")
            }
        }
        assertEquals(wire.toSet(), bound, "every wire method comes from one module")
        val folded = registrations.fold(CodecRegistry.EMPTY.with(Codecs.STORE, zipMethod = 0)) { r, (_, register) -> register(r) }
        assertEquals(Codecs.REGISTRY.toString(), folded.toString())
        assertEquals(listOf(0, 8, 9, 12, 14, 93, 95, 98), (0..255).filter { Codecs.REGISTRY.idForZipMethod(it) != null })
    }

    /** A reader built with only its own methods decodes and registers no encoder (Stage 3, done-when 3). */
    @Test
    fun readerOnlyProfilesRegisterNoEncoder() {
        for ((name, registry) in listOf("ZIP" to ZipReader.METHODS, "7z" to SevenZipReader.METHODS)) {
            for (id in registry.implemented) {
                assertTrue(registry.decoder(id) != null, "$name: $id")
                assertEquals(null, registry.encoder(id), "$name registers an encoder for $id")
            }
        }
        assertEquals(listOf(CodecId.STORE, CodecId.DEFLATE, CodecId.DEFLATE64), ZipReader.METHODS.implemented)
        assertEquals(emptyList(), SevenZipReader.METHODS.implemented, "7z binds its coders as methods only")
    }
}
