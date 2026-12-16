package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.checksum.Crc64
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Every encoder takes [LevelOptions] over its [Encoder.levels], the same as its own options at that
 * level, and gives the same bytes on every platform (design/stage-4-encoder-parity.md, D1 and D2).
 */
class EncoderLevelsTest {
    private val encoders = Codecs.REGISTRY.implemented.distinct().filter { it != CodecId.STORE }
        .mapNotNull { Codecs.REGISTRY.encoder(it) }

    @Test
    fun levelOptionsCoverEachEncodersLevels() {
        val data = sample(20_000)
        val levelled = mutableSetOf<CodecId>()
        for (encoder in encoders) {
            val range = encoder.levels
            if (range == null) {
                assertFailsWith<IllegalArgumentException>("${encoder.id}") { encoder.compress(data, LevelOptions(1)) }
                continue
            }
            levelled += encoder.id
            val decoder = Codecs.REGISTRY.decoder(encoder.id)!!
            for (level in range) {
                val packed = encoder.compress(data, LevelOptions(level))
                assertContentEquals(data, decoder.decompress(packed), "${encoder.id} level $level")
                val session = ByteArrayBuilderSink()
                encoder.encoder(session, LevelOptions(level)).apply { write(data); finish() }
                assertContentEquals(data, decoder.decompress(session.bytes()), "${encoder.id} level $level, session")
            }
            assertFailsWith<IllegalArgumentException>("${encoder.id}") { encoder.compress(data, LevelOptions(range.last + 1)) }
            assertFailsWith<IllegalArgumentException>("${encoder.id}") { encoder.compress(data, LevelOptions(range.first - 1)) }
        }
        assertEquals(setOf(CodecId.DEFLATE, CodecId.ZLIB, CodecId.GZIP, CodecId.BZIP2, CodecId.LZ4), levelled)
        // A level is the codec's own options at that level.
        for (level in 0..9) {
            assertContentEquals(Codecs.ZLIB.compress(data, DeflateOptions { this.level = level }), Codecs.ZLIB.compress(data, LevelOptions(level)))
        }
        for (level in 1..12) {
            assertContentEquals(Codecs.LZ4.compress(data, Lz4Options { this.level = level }), Codecs.LZ4.compress(data, LevelOptions(level)))
        }
        for (level in 1..9) {
            assertContentEquals(Codecs.BZIP2.compress(data, Bzip2Options { this.level = level }), Codecs.BZIP2.compress(data, LevelOptions(level)))
        }
    }

    /** CRC-64 of each encoder's output at its default and at each level, on [sample]. */
    private fun outputs(): Map<String, String> {
        val data = sample(1 shl 18)
        val out = linkedMapOf<String, String>()
        for (encoder in encoders) {
            out["${encoder.id.name} default"] = crc(encoder.compress(data))
            encoder.levels?.forEach { out["${encoder.id.name} $it"] = crc(encoder.compress(data, LevelOptions(it))) }
        }
        return out
    }

    @Test
    fun encodersAreDeterministicAcrossPlatforms() {
        val actual = outputs()
        val mismatches = actual.filter { (key, value) -> GOLDEN[key] != value }
        assertEquals(emptyMap(), mismatches, "Changed outputs; the whole table is:\n" +
            actual.entries.joinToString("\n") { (k, v) -> "        \"$k\" to \"$v\"," })
        assertEquals(GOLDEN.keys, actual.keys)
    }

    private fun crc(bytes: ByteArray): String = Crc64.of(bytes).toULong().toString(16).padStart(16, '0')

    private class ByteArrayBuilderSink : ByteSink {
        private val out = io.github.yuroyami.archivekodec.util.ByteArrayBuilder(1024)
        override fun write(bytes: ByteArray, offset: Int, length: Int) { out.append(bytes, offset, length) }
        fun bytes(): ByteArray = out.takeByteArray()
    }

    private companion object {
        /**
         * A fixed mix of text, structured binary and runs, from an LCG so every platform makes the
         * same bytes.
         */
        fun sample(size: Int): ByteArray {
            val words = "the quick brown fox jumps over a lazy dog while archive codecs compress text and tables ".split(' ')
            val out = ByteArray(size)
            var seed = 0x2545F491L
            fun next(): Int { seed = (seed * 6364136223846793005L + 1442695040888963407L); return (seed ushr 33).toInt() }
            var i = 0
            while (i < size) {
                when (next() and 3) {
                    0, 1 -> for (c in (words[next().mod(words.size)] + " ").encodeToByteArray()) if (i < size) out[i++] = c
                    2 -> { val v = next(); repeat(8) { if (i < size) out[i++] = (v ushr (it * 4)).toByte() } }
                    else -> { val b = next().toByte(); repeat(next().mod(40)) { if (i < size) out[i++] = b } }
                }
            }
            return out
        }

        val GOLDEN: Map<String, String> = mapOf(
            "deflate default" to "ad7d58f508763d38",
            "deflate 0" to "9dabc1986213491b",
            "deflate 1" to "0bd6aff143211203",
            "deflate 2" to "2840b2e0affa0d60",
            "deflate 3" to "2620dac0295c6dde",
            "deflate 4" to "55f1452613592b53",
            "deflate 5" to "61ac2ac9dd5a3cf1",
            "deflate 6" to "ad7d58f508763d38",
            "deflate 7" to "bab32290dad28334",
            "deflate 8" to "48998f6d4f44160a",
            "deflate 9" to "48998f6d4f44160a",
            "deflate64 default" to "01e1d0626130f79a",
            "gzip default" to "c520c40eeb2008b1",
            "gzip 0" to "f08a7a766e4acf16",
            "gzip 1" to "8b73460ebb4b8adf",
            "gzip 2" to "034391894ef17546",
            "gzip 3" to "0b8263d25c6e034b",
            "gzip 4" to "c410abcfb8aac6e7",
            "gzip 5" to "e288643dca51afba",
            "gzip 6" to "c520c40eeb2008b1",
            "gzip 7" to "3dadf52726ad834a",
            "gzip 8" to "3546c64ec9b55ba3",
            "gzip 9" to "3546c64ec9b55ba3",
            "zlib default" to "8df0565e83722b1f",
            "zlib 0" to "a809e106d4400fb0",
            "zlib 1" to "65ba693f40f0d685",
            "zlib 2" to "9c499931a6cd83b9",
            "zlib 3" to "35224201315affc4",
            "zlib 4" to "94f90c012d23d38d",
            "zlib 5" to "544df57f437cf59e",
            "zlib 6" to "8df0565e83722b1f",
            "zlib 7" to "0ceeb124e6cd547b",
            "zlib 8" to "8055d20360c30895",
            "zlib 9" to "8055d20360c30895",
            "bzip2 default" to "4fb14972dcea68ec",
            "bzip2 1" to "38362cd2cbd22848",
            "bzip2 2" to "7cc943e87ea684ad",
            "bzip2 3" to "94ca989d0f3dbfd6",
            "bzip2 4" to "bba869abaaee3c38",
            "bzip2 5" to "53abb2dedb750743",
            "bzip2 6" to "f977706ae6d6544b",
            "bzip2 7" to "1174ab1f974d6f30",
            "bzip2 8" to "a7b29207ad715397",
            "bzip2 9" to "4fb14972dcea68ec",
            "lzma default" to "3829b12333a20339",
            "lzma2 default" to "9fa27f92e62acc50",
            "xz default" to "5796ef70dc01a8a0",
            "lzip default" to "4f281422d13cfb9a",
            "zstd default" to "c0277774c7b51a32",
            "brotli default" to "c85b2039b20026a1",
            "ppmd default" to "3f290a22fb610bde",
            "lz4 default" to "f57ec0b9652bf212",
            "lz4 1" to "f57ec0b9652bf212",
            "lz4 2" to "f57ec0b9652bf212",
            "lz4 3" to "f8c1fbc8698b024c",
            "lz4 4" to "0d1d2eef63f240b3",
            "lz4 5" to "1c02ac7664be1673",
            "lz4 6" to "11d3ab95c5e11c93",
            "lz4 7" to "0007e6cbf9cb5bdf",
            "lz4 8" to "2c582f640249b1f5",
            "lz4 9" to "84726a80b210bdb5",
            "lz4 10" to "b28a891aeeccced5",
            "lz4 11" to "2a21a7e06081b2b5",
            "lz4 12" to "2a21a7e06081b2b5",
            "snappy default" to "199a9bc497317fcf",
            "snappy-framed default" to "a7d95a93ce4cffde",
            "lzop default" to "bc090834609997fc",
            "lzw default" to "554a0cf69937f392",
            "compress default" to "e6a4587beb9d05cd",
            "packbits default" to "f2c821b91fa61d47",
            "palmdoc default" to "2c27730fcdeae7a7",
        )
    }
}
