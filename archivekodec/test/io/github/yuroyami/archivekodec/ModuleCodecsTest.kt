package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.codec.Codec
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
}
