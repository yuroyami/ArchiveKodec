package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.codec.cabwim.CabWimCodecs
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.document.DocumentCodecs
import io.github.yuroyami.archivekodec.codec.lzw.LzwOptions
import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import io.github.yuroyami.archivekodec.codec.packbits.PackBitsOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

/** Every codec whose data needs settings to decode has a `decoder(...)` that reads arrays, streams and pulls. */
class ConfiguredDecoderTest {
    private val text = List(6000) { "line ${it * 7919 % 1000} of the text\n" }.joinToString("").encodeToByteArray()
    private val dictionary = text.copyOf(20_000)

    private fun check(decoder: Decoder, packed: ByteArray, expected: ByteArray = text) {
        assertContentEquals(expected, decoder.decompress(packed), "$decoder")
        val out = ByteArrayBuilder(16)
        decoder.decompress(ByteSource.of(packed), ByteSink { b, o, n -> out.append(b, o, n) }, ArchiveLimits.DEFAULT)
        assertContentEquals(expected, out.takeByteArray(), "$decoder to a sink")
        val pulled = ByteArrayBuilder(16)
        val piece = ByteArray(777)
        val source = decoder.source(ByteSource.of(packed))
        while (true) {
            val n = source.read(piece, 0, piece.size)
            if (n < 0) break
            pulled.append(piece, 0, n)
        }
        assertContentEquals(expected, pulled.takeByteArray(), "$decoder pulled")
    }

    @Test
    fun aPresetDictionaryDecodesZlibAndDeflate() {
        val options = DeflateOptions { dictionary = this@ConfiguredDecoderTest.dictionary }
        check(FlateCodecs.decoder(dictionary), Codecs.ZLIB.compress(text, options))
        check(FlateCodecs.decoder(dictionary, CodecId.DEFLATE), Codecs.DEFLATE.compress(text, options))
        check(FlateCodecs.decoder(dictionary), Codecs.ZLIB.compress(text))
    }

    @Test
    fun aWrongOrMissingZlibDictionaryIsRefused() {
        val packed = Codecs.ZLIB.compress(text, DeflateOptions { dictionary = this@ConfiguredDecoderTest.dictionary })
        val sink = ByteSink { _, _, _ -> }
        assertFailsWith<ArchiveFormatException> { FlateCodecs.decoder(byteArrayOf(1)).decompress(packed) }
        assertFailsWith<ArchiveFormatException> { FlateCodecs.decoder(byteArrayOf(1)).decompress(ByteSource.of(packed), sink, ArchiveLimits.DEFAULT) }
        assertFailsWith<ArchiveUnsupportedException> { Codecs.ZLIB.decompress(packed) }
        assertFailsWith<ArchiveUnsupportedException> { Codecs.ZLIB.decompress(ByteSource.of(packed), sink, ArchiveLimits.DEFAULT) }
        assertFailsWith<IllegalArgumentException> { FlateCodecs.decoder(dictionary, CodecId.GZIP) }
    }

    @Test
    fun theOptionsThatEncodedTheDataDecodeIt() {
        val pixels = ByteArray(50_000) { (it / 7 % 16).toByte() }
        check(DocumentCodecs.decoder(LzwOptions.gif(4)), Codecs.LZW.compress(pixels, LzwOptions.gif(4)), pixels)
        check(DocumentCodecs.decoder(LzwOptions.TIFF_OLD_STYLE), Codecs.LZW.compress(text, LzwOptions.TIFF_OLD_STYLE))
        // The PDF form stops at its end byte, which the TIFF form skips.
        check(DocumentCodecs.decoder(PackBitsOptions.PDF_RUN_LENGTH), Codecs.PACKBITS.compress(text, PackBitsOptions.PDF_RUN_LENGTH) + byteArrayOf(0, 1))
        val small = LzxOptions { windowBits = 15 }
        check(CabWimCodecs.decoder(small), Codecs.LZX.compress(text, small))
        check(BrotliCodecs.decoder(largeWindow = false), Codecs.BROTLI.compress(text))
    }
}
