package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.cabwim.CabWimCodecs
import io.github.yuroyami.archivekodec.codec.lzo.Lzop
import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The codecs that gained encoders in Stage 6: LZX, XPRESS
 * Huffman and LZNT1 from archivekodec-cab-wim, LZO1X from archivekodec-fast. Each decodes the
 * reference examples and round trips its own output at its levels, whole and through a session.
 */
@OptIn(ExperimentalEncodingApi::class)
class MsCodecsTest {
    // [MS-XCA] 3.2: "abcdefghijklmnopqrstuvwxyz" as literals, then "abc" and a 297-byte match.
    private val xpressLetters = Base64.decode(
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAUFVVVVVVVVVVVVVFRAQAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAANhSPteUEVvpGV/51nzfjQQAAAAA",
    )
    private val xpressRepeat = Base64.decode(
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAMCMAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAAAAAAAAAAAAAAAAAAgAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAKjcAAD/JgE=",
    )

    // [MS-XCA] 3.3: the 142-byte string below, NUL included, as Windows' standard LZNT1 engine writes it.
    private val lznt1Example = Base64.decode("OLCIRiMgACBHIEEAEKJHAaBFIEQACEUBUHkAwEUgBSQTiAW0AkpE7wNYAowJFgFIRQC+AJ4ABAEYkAA=")
    private val lznt1Text = "F# F# G A A G F# E D D E F# F# E E F# F# G A A G F# E D D E F# E D D E E F# D E F# G F# D E " +
        "F# G F# E D E A F# F# G A A G F# E D D E F# E D D"

    // lzop 1.04 `lzop --crc32 -9` of "hello hello hello hello lzop\n": the raw LZO1X-999 block.
    private val lzo999 = Base64.decode("F2hlbGxvIDAUAAJsem9wChEAAA==")

    private val sources = listOf(ByteArray(0), byteArrayOf(42), "abcabcabcabcabc".encodeToByteArray(), text(90_000), x86(70_000), noise(20_000), ByteArray(150_000))

    @Feature("xpress-huffman", "decode")
    @Test
    fun xpressDecodesTheSpecificationExamples() {
        assertEquals("abcdefghijklmnopqrstuvwxyz", Codecs.XPRESS_HUFFMAN.decompress(xpressLetters).decodeToString())
        assertEquals("abc".repeat(100), Codecs.XPRESS_HUFFMAN.decompress(xpressRepeat).decodeToString())
        assertEquals("abc".repeat(100), stream(Codecs.XPRESS_HUFFMAN, xpressRepeat).decodeToString())
    }

    @Feature("lznt1", "decode")
    @Test
    fun lznt1DecodesTheSpecificationExample() {
        val expected = (lznt1Text + "\u0000").encodeToByteArray()
        assertContentEquals(expected, Codecs.LZNT1.decompress(lznt1Example))
        assertContentEquals(expected, stream(Codecs.LZNT1, lznt1Example))
        // Ours is shorter than Windows' 59 bytes and decodes the same.
        val ours = Codecs.LZNT1.compress(expected)
        assertTrue(ours.size <= lznt1Example.size, "${ours.size}")
        assertContentEquals(expected, Codecs.LZNT1.decompress(ours))
    }

    @Feature("lzo1x", "decode")
    @Test
    fun lzo1xDecodesTheReferenceLibrarysBlock() {
        assertContentEquals("hello hello hello hello lzop\n".encodeToByteArray(), Codecs.LZO1X.decompress(lzo999))
        assertContentEquals("hello hello hello hello lzop\n".encodeToByteArray(), stream(Codecs.LZO1X, lzo999))
    }

    @Feature("lznt1", "encode")
    @Test
    fun lznt1RoundTrips() {
        for (data in sources) roundTrip(Codecs.LZNT1, data, null)
        // An incompressible 4 KiB chunk is stored: two bytes of header over its size.
        val noise = noise(4096)
        assertEquals(4098, Codecs.LZNT1.compress(noise).size)
        assertTrue(Codecs.LZNT1.compress(text(90_000)).size < 45_000)
    }

    @Feature("xpress-huffman", "encode")
    @Test
    fun xpressRoundTripsAtWimlibsLevels() {
        for (level in listOf(1, 29, 30, 50, 59, 60, 100)) for (data in sources) roundTrip(Codecs.XPRESS_HUFFMAN, data, LevelOptions(level))
        val text = text(90_000)
        val sizes = listOf(1, 30, 60, 100).map { Codecs.XPRESS_HUFFMAN.compress(text, LevelOptions(it)).size }
        assertTrue(sizes.zipWithNext().all { (a, b) -> b <= a }, "$sizes")
    }

    @Feature("lzx", "encode")
    @Test
    fun lzxRoundTripsAtEachWindow() {
        for (window in listOf(15, 16, 17, 21)) {
            val decoder = CabWimCodecs.decoder(LzxOptions { windowBits = window })
            for (level in listOf(1, 34, 35, 100)) for (data in sources) {
                val options = LzxOptions { windowBits = window; this.level = level }
                val packed = Codecs.LZX.compress(data, options)
                assertContentEquals(data, decoder.decompress(packed), "LZX 2^$window level $level, ${data.size} bytes")
                assertContentEquals(packed, session(Codecs.LZX, data, options), "LZX 2^$window level $level session")
                assertContentEquals(data, stream(decoder, packed))
            }
        }
        val text = text(90_000)
        assertTrue(Codecs.LZX.compress(text, LevelOptions(100)).size <= Codecs.LZX.compress(text, LevelOptions(1)).size)
    }

    @Feature("lzx", "e8-translation")
    @Test
    fun lzxTranslatesE8Calls() {
        val code = x86(70_000)
        val translated = Codecs.LZX.compress(code, LzxOptions { e8Translation = true })
        assertContentEquals(code, Codecs.LZX.decompress(translated))
        assertTrue(translated.size < Codecs.LZX.compress(code).size)
    }

    @Feature("lzx", "decode")
    @Test
    fun lzxDeclaresItsWindowAgainstTheLimits() {
        val packed = Codecs.LZX.compress(text(10_000))
        assertFailsWith<DecompressionBombException> { Codecs.LZX.decompress(packed, ArchiveLimits { maxDecoderMemory = 1L shl 20 }) }
        assertContentEquals(text(10_000), CabWimCodecs.decoder(LzxOptions { windowBits = 15 }).decompress(Codecs.LZX.compress(text(10_000), LzxOptions { windowBits = 15 }), ArchiveLimits { maxDecoderMemory = 1L shl 20 }))
        // A match beyond a smaller decoder's window fails, never reads outside it.
        val far = text(40_000).let { it + noise(70_000) + it }
        val wide = Codecs.LZX.compress(far, LzxOptions { windowBits = 17 })
        assertFailsWith<ArchiveException> { CabWimCodecs.decoder(LzxOptions { windowBits = 15 }).decompress(wide) }
        assertFailsWith<IllegalArgumentException> { CabWimCodecs.decoder(LzxOptions { windowBits = 22 }) }
    }

    @Feature("lzx", "decode")
    @Test
    fun lzxRefusesRepeatedOffsetsAboveTwoToTheThirtyOne() {
        // No E8 translation, an uncompressed block of one byte, then R0 = 0x80000000, R1 = R2 = 1.
        val header = byteArrayOf(0x00, 0x30, 0x10, 0x00)
        fun block(r0: Int) = header + ByteArray(12).also { b ->
            for ((i, r) in intArrayOf(r0, 1, 1).withIndex()) for (k in 0 until 4) b[4 * i + k] = (r ushr (8 * k)).toByte()
        } + byteArrayOf('A'.code.toByte(), 0)
        assertContentEquals(byteArrayOf('A'.code.toByte()), CabWimCodecs.decoder(LzxOptions { windowBits = 15 }).decompress(block(1)))
        assertFailsWith<ArchiveException> { CabWimCodecs.decoder(LzxOptions { windowBits = 15 }).decompress(block(Int.MIN_VALUE)) }
        assertFailsWith<ArchiveException> { CabWimCodecs.decoder(LzxOptions { windowBits = 15 }).decompress(block(-1)) }
    }

    @Feature("lzo1x", "encode")
    @Test
    fun lzo1xRoundTripsAtLzopsLevels() {
        for (level in 1..9) for (data in sources) roundTrip(Codecs.LZO1X, data, LevelOptions(level))
        val text = text(90_000)
        assertTrue(Codecs.LZO1X.compress(text, LevelOptions(9)).size < Codecs.LZO1X.compress(text, LevelOptions(1)).size)
        assertFailsWith<ArchiveException> { Codecs.LZO1X.decompress(ByteArray(0)) }
    }

    @Feature("lzop", "encode-levels")
    @Test
    fun lzopWritesItsLevelsMethodAndLevel() {
        val text = text(90_000)
        // The header's method and level bytes: LZO1X-1(15) at 1, LZO1X-1 at 2 to 6, LZO1X-999 from 7.
        for ((level, method) in listOf(1 to 2, 3 to 1, 6 to 1, 7 to 3, 9 to 3)) {
            val file = Codecs.LZOP.compress(text, LevelOptions(level))
            assertEquals(method, file[15].toInt(), "level $level")
            assertEquals(level, file[16].toInt(), "level $level")
            assertContentEquals(text, Codecs.LZOP.decompress(file))
            assertContentEquals(file, Lzop.compress(text, level))
        }
        assertContentEquals(Lzop.compress(text, 5), Codecs.LZOP.compress(text))
    }

    private fun roundTrip(codec: Codec, data: ByteArray, options: CodecOptions?) {
        val packed = if (options == null) codec.compress(data) else codec.compress(data, options)
        assertContentEquals(data, codec.decompress(packed), "${codec.id} $options, ${data.size} bytes")
        assertContentEquals(data, stream(codec, packed), "${codec.id} $options streamed, ${data.size} bytes")
        assertContentEquals(packed, session(codec, data, options), "${codec.id} $options session, ${data.size} bytes")
    }

    /** Encode through a session in uneven pieces. */
    private fun session(codec: Codec, data: ByteArray, options: CodecOptions?): ByteArray {
        val out = ByteArrayBuilder(1024)
        val sink = ByteSink { b, o, n -> out.append(b, o, n) }
        val session = if (options == null) codec.encoder(sink) else codec.encoder(sink, options)
        var at = 0
        var step = 1
        while (at < data.size) {
            val n = minOf(step, data.size - at)
            session.write(data, at, n)
            at += n
            step = step * 3 + 7
        }
        session.finish()
        return out.takeByteArray()
    }

    /** Decode from a source to a sink. */
    private fun stream(decoder: Decoder, packed: ByteArray): ByteArray {
        val out = ByteArrayBuilder(1024)
        decoder.decompress(ByteSource.of(packed), { b, o, n -> out.append(b, o, n) }, ArchiveLimits.DEFAULT)
        return out.takeByteArray()
    }

    private companion object {
        fun text(size: Int): ByteArray {
            val words = "cabinet folder window frame block verbatim aligned literal match offset length the a of and ".split(' ')
            var x = 0x1234567
            val out = ByteArray(size)
            var i = 0
            while (i < size) {
                x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
                for (c in (words[(x ushr 1) % words.size] + " ").encodeToByteArray()) if (i < size) out[i++] = c
            }
            return out
        }

        fun noise(size: Int): ByteArray {
            var x = 99
            return ByteArray(size) { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); x.toByte() }
        }

        /** Code-like bytes: E8 calls with nearby relative targets between short instruction runs. */
        fun x86(size: Int): ByteArray {
            var x = 5
            val out = ByteArray(size)
            var i = 0
            val ops = byteArrayOf(0x55, 0x48, 0x89.toByte(), 0xE5.toByte(), 0x8B.toByte(), 0x45, 0xF8.toByte(), 0x5D, 0xC3.toByte())
            while (i < size) {
                x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
                if (x and 3 == 0 && i + 5 <= size) {
                    // A call to one of a few functions: the relative operand changes with the position.
                    val target = 4096 * ((x ushr 4) and 7)
                    val relative = target - (i + 5)
                    out[i] = 0xE8.toByte()
                    for (k in 0 until 4) out[i + 1 + k] = (relative ushr (8 * k)).toByte()
                    i += 5
                } else {
                    out[i++] = ops[(x ushr 3).mod(ops.size)]
                }
            }
            return out
        }
    }
}
