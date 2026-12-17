package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.checksum.Crc64
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdOptions
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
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
        assertEquals(setOf(CodecId.DEFLATE, CodecId.ZLIB, CodecId.GZIP, CodecId.BZIP2, CodecId.LZ4, CodecId.LZMA, CodecId.LZMA2,
            CodecId.XZ, CodecId.LZIP, CodecId.ZSTD, CodecId.PPMD, CodecId.BROTLI), levelled)
        // A level is the codec's own options at that level.
        for (level in 0..9) {
            assertContentEquals(Codecs.ZLIB.compress(data, DeflateOptions { this.level = level }), Codecs.ZLIB.compress(data, LevelOptions(level)))
        }
        for (level in 1..12) {
            assertContentEquals(Codecs.LZ4.compress(data, Lz4Options { this.level = level }), Codecs.LZ4.compress(data, LevelOptions(level)))
        }
        for (level in 0..9) {
            assertContentEquals(Codecs.XZ.compress(data, LzmaOptions { this.level = level }), Codecs.XZ.compress(data, LevelOptions(level)))
        }
        for (level in 1..9) {
            assertContentEquals(Codecs.PPMD.compress(data, PpmdOptions { this.level = level }), Codecs.PPMD.compress(data, LevelOptions(level)))
        }
        for (level in -7..22) {
            assertContentEquals(Codecs.ZSTD.compress(data, ZstdOptions { this.level = level }), Codecs.ZSTD.compress(data, LevelOptions(level)))
        }
        for (level in 1..9) {
            assertContentEquals(Codecs.BZIP2.compress(data, Bzip2Options { this.level = level }), Codecs.BZIP2.compress(data, LevelOptions(level)))
        }
        for (level in 0..11) {
            assertContentEquals(Codecs.BROTLI.compress(data, BrotliOptions { quality = level }), Codecs.BROTLI.compress(data, LevelOptions(level)))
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
        // The Zopfli mode, on a slice: it is slow, and only its determinism is checked here.
        out["DEFLATE zopfli 5"] = crc(Codecs.DEFLATE.compress(data.copyOf(1 shl 15), DeflateOptions { iterations = 5 }))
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
            "deflate 10" to "cb313b5e3ec17ef7",
            "deflate 11" to "00382dfa61bacbab",
            "deflate 12" to "00382dfa61bacbab",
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
            "gzip 10" to "ac2906efed14569a",
            "gzip 11" to "3c79b8df914fee48",
            "gzip 12" to "3c79b8df914fee48",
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
            "zlib 10" to "461e5c27f3e84f57",
            "zlib 11" to "c82b349433155d14",
            "zlib 12" to "c82b349433155d14",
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
            "lzma default" to "8ced4ddfe057b0e5",
            "lzma 0" to "a57ecc1ace504c50",
            "lzma 1" to "ad333d176048cca1",
            "lzma 2" to "5614f00fdb576cc3",
            "lzma 3" to "8ced4ddfe057b0e5",
            "lzma 4" to "569978f967fc243d",
            "lzma 5" to "33d4389ba528db67",
            "lzma 6" to "15a58f58d4986449",
            "lzma 7" to "15a58f58d4986449",
            "lzma 8" to "15a58f58d4986449",
            "lzma 9" to "15a58f58d4986449",
            "lzma2 default" to "3c18155d1d6e965f",
            "lzma2 0" to "afd971e4c6b9d4e3",
            "lzma2 1" to "6e2478dd6337d8fe",
            "lzma2 2" to "280b68fe41fc4310",
            "lzma2 3" to "3c18155d1d6e965f",
            "lzma2 4" to "e0b139474b87138e",
            "lzma2 5" to "71b68a4058919b91",
            "lzma2 6" to "022f3b6727ecefd5",
            "lzma2 7" to "022f3b6727ecefd5",
            "lzma2 8" to "022f3b6727ecefd5",
            "lzma2 9" to "022f3b6727ecefd5",
            "xz default" to "c6b538b996c00cca",
            "xz 0" to "85f515bbc22d8a92",
            "xz 1" to "5a182907e90deb8e",
            "xz 2" to "5086589ee81594c2",
            "xz 3" to "c6b538b996c00cca",
            "xz 4" to "dd5b2b6c91aae89d",
            "xz 5" to "db44ad2a4ebfb182",
            "xz 6" to "3fca662b267457c3",
            "xz 7" to "3fca662b267457c3",
            "xz 8" to "3fca662b267457c3",
            "xz 9" to "3fca662b267457c3",
            "lzip default" to "b9f217ac6e4d34bf",
            "lzip 0" to "ba803ddf9cfe43ba",
            "lzip 1" to "480be49b90d26211",
            "lzip 2" to "686243a67322e5bb",
            "lzip 3" to "f311e904e8eb7dbc",
            "lzip 4" to "955c94780ed0213c",
            "lzip 5" to "42ef7a0dc2bd7767",
            "lzip 6" to "162361689ce04e1d",
            "lzip 7" to "5e6dc67fdc7d4bee",
            "lzip 8" to "013447d6bab765ad",
            "lzip 9" to "013447d6bab765ad",
            "zstd default" to "7c93230112f69c1a",
            "zstd -7" to "74ecdfeee5fb7e0f",
            "zstd -6" to "1992bc2336b7416b",
            "zstd -5" to "23a0efd9cfd44ab1",
            "zstd -4" to "8956dc1d9b611def",
            "zstd -3" to "c95a393f5b8e5444",
            "zstd -2" to "eaf09daf2dec06e8",
            "zstd -1" to "ca3c6b400837e7bf",
            "zstd 0" to "7c93230112f69c1a",
            "zstd 1" to "ae379ab6c6b9e910",
            "zstd 2" to "311a6ccd4d4870d8",
            "zstd 3" to "7c93230112f69c1a",
            "zstd 4" to "1f97cca5c33a9ca9",
            "zstd 5" to "074252c587f234ee",
            "zstd 6" to "b8c2807154974edb",
            "zstd 7" to "41694cf6cd627bd2",
            "zstd 8" to "bdd45bff8505e8db",
            "zstd 9" to "8304973a890770c5",
            "zstd 10" to "620d5d6d6bbe03a0",
            "zstd 11" to "d85a5143d9e90a56",
            "zstd 12" to "adc9ce5b40a9a22b",
            "zstd 13" to "798ef99a728c8012",
            "zstd 14" to "4a523737dbe30362",
            "zstd 15" to "4e387a8d8b6db0eb",
            "zstd 16" to "636823fa5e8c9fbd",
            "zstd 17" to "eaf6af6ac00090aa",
            "zstd 18" to "3c493af1d9680892",
            "zstd 19" to "430262ecf85e3560",
            "zstd 20" to "430262ecf85e3560",
            "zstd 21" to "430262ecf85e3560",
            "zstd 22" to "430262ecf85e3560",
            "brotli default" to "375b456315f2b0c2",
            "brotli 0" to "86a3316480ac1a8c",
            "brotli 1" to "375b456315f2b0c2",
            "brotli 2" to "4ab80c5959006052",
            "brotli 3" to "cc6a94b94f6a651c",
            "brotli 4" to "76a232dd3fabf329",
            "brotli 5" to "eaf59e1291e72c5b",
            "brotli 6" to "a996c73468049b9e",
            "brotli 7" to "7acd1fc9b1935597",
            "brotli 8" to "16bdb83201ca059d",
            "brotli 9" to "ddda922a53b5bb08",
            "brotli 10" to "9a3feb0c79d081d5",
            "brotli 11" to "c6dfe8cb4cad474f",
            "ppmd default" to "3f290a22fb610bde",
            "ppmd 1" to "baafe4074ea4cfa0",
            "ppmd 2" to "481f7bb3a2c44bea",
            "ppmd 3" to "3f290a22fb610bde",
            "ppmd 4" to "3b1708aa2dac4cc6",
            "ppmd 5" to "e7128c5a6542d4da",
            "ppmd 6" to "35b77887be41a5fc",
            "ppmd 7" to "466c392ffd53c1ea",
            "ppmd 8" to "d61db0451e7d36fd",
            "ppmd 9" to "2208ca61acf8daad",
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
            "DEFLATE zopfli 5" to "7a710652f0fbb83c",
        )
    }
}
