package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.hex
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * brotli's large-window extension (`brotli --large_window=N`): BrotliCodecs.decoder(largeWindow = true)
 * reads it and the default decoder refuses it, and BrotliOptions.largeWindow writes it byte for
 * byte as brotli 1.1.0 does. Streams that reach further than 16 MiB are in
 * BrotliLargeWindowInteropTest.
 */
class BrotliLargeWindowTest {
    private val text = "Large-window brotli reaches a gigabyte back. Large-window brotli reaches a gigabyte back, and only decoders that opt in read it.\n"
        .encodeToByteArray()

    // brotli 1.1.0 on that text: brotli -q N --large_window=W, on a file and on a pipe alike.
    private val q3w25 = hex(
        "115900020000db66fb2fd3b1ff374dbf2c9652f2a18f09518964565cdc7a29ba3c5b8d7da386e75484501bb240e8daa99e14546a5f01b81b640cb779" +
            "c0d29c25167250c2ff841a4288a1592e",
    )
    private val q4w26 = hex(
        "115a0002001055378f5115862b8531fdd78c2584917d06d88003c754175a7c1c7400ba2f525456848be53adf008f9895fd044a5cb736080fe7fc5b77" +
            "87ae01407a53093beda695a6dad0f0cefc1af1a24443f43800",
    )
    private val q5w25 = hex(
        "1159000200109d5bb7a4872229590a0cc6d89c38a4a88e03f601ade10457c7d7855e07b3c3c6189d258d6995c5e536b5010d52d93ba072783f303c9c" +
            "e5b7bd3bdc2200636f2aaa0cb5ba5b0f1a5ee68de2a0a188a601",
    )
    private val q11w25 = hex(
        "1159000200304e8e95eb71ab1498749bd73bfeeafc154584d0903d39e5c0b5856180613b7dbb1e3c64a12ba7da24a34cf8363dd069dec427c71519a2" +
            "9f7e17e80bc88294350d99c77156d2ea4764a1306d1e",
    )

    private class Sink : ByteSink {
        private val out = ByteArrayBuilder(256)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = out.append(bytes, offset, length)
        fun bytes(): ByteArray = out.takeByteArray()
    }

    private fun toHex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun options(quality: Int, window: Int?) = BrotliOptions { this.quality = quality; this.window = window; largeWindow = true }

    @Test
    @Feature("brotli", "large-window")
    fun readsLargeWindowStreamsOnlyWhenAskedTo() {
        val decoder = BrotliCodecs.decoder(largeWindow = true)
        for (stream in listOf(q3w25, q4w26, q5w25, q11w25)) {
            assertContentEquals(text, decoder.decompress(stream))
            val out = Sink()
            assertEquals(text.size.toLong(), decoder.decompress(ByteSource.of(stream), out, ArchiveLimits.DEFAULT))
            assertContentEquals(text, out.bytes())
            assertFailsWith<ArchiveFormatException> { Codecs.BROTLI.decompress(stream) }
            assertFailsWith<ArchiveFormatException> { BrotliCodecs.BROTLI.decompress(stream) }
        }
        // RFC 7932 streams read as before.
        assertContentEquals(text, decoder.decompress(Codecs.BROTLI.compress(text)))
        // The 14-bit header (0010001, a 0 bit, six bits of window) then an empty last meta-block.
        assertContentEquals(ByteArray(0), decoder.decompress(byteArrayOf(0x11, 0xD9.toByte())))
        assertFailsWith<ArchiveFormatException>("the reserved bit") { decoder.decompress(byteArrayOf(0x91.toByte(), 0xD9.toByte())) }
        assertFailsWith<ArchiveFormatException>("window 9") { decoder.decompress(byteArrayOf(0x11, 0xC9.toByte())) }
        assertFailsWith<ArchiveFormatException>("window 31") { decoder.decompress(byteArrayOf(0x11, 0xDF.toByte())) }
        assertFailsWith<ArchiveFormatException>("truncated") { decoder.decompress(q5w25.copyOf(q5w25.size - 3)) }
        // Streamed, the window counts as decoder memory.
        val tight = ArchiveLimits { maxDecoderMemory = 1L shl 24 }
        assertFailsWith<DecompressionBombException> { decoder.decompress(ByteSource.of(q5w25), Sink(), tight) }
    }

    @Test
    @Feature("brotli", "large-window-encode")
    fun writesWhatTheBrotliToolWrites() {
        assertContentEquals(q3w25, Codecs.BROTLI.compress(text, options(3, 25)))
        assertContentEquals(q4w26, Codecs.BROTLI.compress(text, options(4, 26)))
        assertContentEquals(q5w25, Codecs.BROTLI.compress(text, options(5, 25)))
        assertContentEquals(q11w25, Codecs.BROTLI.compress(text, options(11, 25)))
        val session = Sink()
        Codecs.BROTLI.encoder(session, options(5, 25)).apply { write(text); finish() }
        assertContentEquals(q5w25, session.bytes())
        assertEquals("11d9", toHex(Codecs.BROTLI.compress(ByteArray(0), options(5, 25))))
        assertEquals("111e0000027803", toHex(Codecs.BROTLI.compress(byteArrayOf(0x78), options(5, 30))))

        // Any window takes the large-window header with the option; without a window, compress
        // fits it to the input, as without the option.
        for (window in listOf(10, 18, 24, 30)) for (quality in listOf(3, 9, 10)) {
            val packed = Codecs.BROTLI.compress(text, options(quality, window))
            assertEquals(0x11, packed[0].toInt())
            assertEquals(window, packed[1].toInt() and 0x3F, "quality $quality, window $window")
            assertContentEquals(text, BrotliCodecs.decoder(largeWindow = true).decompress(packed))
        }
        assertEquals(10, Codecs.BROTLI.compress(text, options(5, null))[1].toInt() and 0x3F)

        // Qualities 0 to 2 ignore it, as brotli's SanitizeParams does: an RFC 7932 stream, window at most 24.
        for (quality in 0..2) {
            val plain = Codecs.BROTLI.compress(text, BrotliOptions { this.quality = quality; window = 24 })
            assertContentEquals(plain, Codecs.BROTLI.compress(text, options(quality, 30)), "quality $quality")
            assertContentEquals(text, Codecs.BROTLI.decompress(plain))
        }
    }

    @Test
    fun theOptionValidatesAndPrints() {
        assertFailsWith<IllegalArgumentException> { BrotliOptions { window = 25 } }
        assertFailsWith<IllegalArgumentException> { BrotliOptions { window = 31; largeWindow = true } }
        assertEquals(30, BrotliOptions { window = 30; largeWindow = true }.window)
        assertEquals(BrotliOptions.LARGE_WINDOWS, 10..30)
        assertNotEquals(BrotliOptions { window = 20 }, BrotliOptions { window = 20; largeWindow = true })
        assertEquals(options(5, 25), BrotliOptions { quality = 5 }.copy { window = 25; largeWindow = true })
        assertTrue("largeWindow=true" in options(5, 25).toString())
        assertEquals("BrotliOptions(quality=5, window=null)", BrotliOptions { quality = 5 }.toString())
    }

    @Test
    @Feature("brotli", "large-window")
    fun distanceSymbolsPastTheLimitAreRefused() {
        // Large-window header with WBITS 10, one meta-block of insert 0 and copy 38, and a
        // one-symbol distance code of symbol 76 (distance 0), 75 (negative) or 74 (2^31): libbrotli
        // refuses all three, and once 74 to 76 passed a signed limit, hung or overran the window.
        for (stream in listOf("114afc000080c00b63820906000000", "114afc000080c00b63620900000000", "114afc000080c00b63420906000000")) {
            val bytes = hex(stream)
            assertFailsWith<ArchiveFormatException>(stream) { BrotliCodecs.decoder(largeWindow = true).decompress(bytes) }
            assertFailsWith<ArchiveFormatException>(stream) {
                BrotliCodecs.decoder(largeWindow = true).decompress(ByteSource.of(bytes), Sink(), ArchiveLimits.DEFAULT)
            }
        }
    }
}
