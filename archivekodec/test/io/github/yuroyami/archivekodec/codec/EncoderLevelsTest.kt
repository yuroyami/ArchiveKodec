package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.checksum.Crc64
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Options
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import io.github.yuroyami.archivekodec.codec.lzma.LzmaOptions
import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdOptions
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Every encoder takes [LevelOptions] over its [Encoder.levels], the same as its own options at that
 * level, and gives the same bytes on every platform.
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
            for (level in goldenLevels(range)) {
                if (isLargeLzmaLevel(encoder.id, level)) continue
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
            CodecId.XZ, CodecId.LZIP, CodecId.ZSTD, CodecId.PPMD, CodecId.BROTLI, CodecId.LZOP, CodecId.LZO1X, CodecId.LZX,
            CodecId.XPRESS_HUFFMAN), levelled)
        // A level is the codec's own options at that level.
        for (level in 0..9) {
            assertContentEquals(Codecs.ZLIB.compress(data, DeflateOptions { this.level = level }), Codecs.ZLIB.compress(data, LevelOptions(level)))
        }
        for (level in 1..12) {
            assertContentEquals(Codecs.LZ4.compress(data, Lz4Options { this.level = level }), Codecs.LZ4.compress(data, LevelOptions(level)))
        }
        for (level in 0..6) {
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
        for (level in goldenLevels(1..100)) {
            assertContentEquals(Codecs.LZX.compress(data, LzxOptions { this.level = level }), Codecs.LZX.compress(data, LevelOptions(level)))
        }
        // The defaults: lzop's 3 (LZO1X-1, as lzop's 2 to 6), and wimlib's 50.
        assertContentEquals(Codecs.LZO1X.compress(data, LevelOptions(3)), Codecs.LZO1X.compress(data))
        assertContentEquals(Codecs.LZX.compress(data, LevelOptions(50)), Codecs.LZX.compress(data))
        assertContentEquals(Codecs.XPRESS_HUFFMAN.compress(data, LevelOptions(50)), Codecs.XPRESS_HUFFMAN.compress(data))
    }

    /**
     * LZMA's levels 7 to 9, in LZMA, LZMA2, xz and lzip: their 16 to 64 MiB dictionaries need about
     * 170 to 600 MiB to encode (docs/compression.md), more than an Android app's heap, so they have
     * their own test, which the Android device run leaves out (integration-tests/android-device).
     */
    private fun isLargeLzmaLevel(id: CodecId, level: Int): Boolean =
        level >= 7 && id in setOf(CodecId.LZMA, CodecId.LZMA2, CodecId.XZ, CodecId.LZIP)

    @Test
    fun largeLzmaLevels() {
        val data = sample(20_000)
        for (encoder in encoders.filter { isLargeLzmaLevel(it.id, 7) }) {
            val decoder = Codecs.REGISTRY.decoder(encoder.id)!!
            for (level in 7..9) {
                val packed = encoder.compress(data, LevelOptions(level))
                assertContentEquals(data, decoder.decompress(packed), "${encoder.id} level $level")
                val session = ByteArrayBuilderSink()
                encoder.encoder(session, LevelOptions(level)).apply { write(data); finish() }
                assertContentEquals(data, decoder.decompress(session.bytes()), "${encoder.id} level $level, session")
            }
        }
        for (level in 7..9) {
            assertContentEquals(Codecs.XZ.compress(data, LzmaOptions { this.level = level }), Codecs.XZ.compress(data, LevelOptions(level)))
        }
        val actual = outputs(large = true)
        assertEquals(emptyMap(), actual.filter { (key, value) -> GOLDEN[key] != value }, "Changed outputs at LZMA's levels 7 to 9")
    }

    /**
     * The levels the golden table pins: all of a short range; of wimlib's 1 to 100, the ends,
     * every tenth and the levels where LZX and XPRESS change parser, which keeps the table quick
     * on JS and Wasm.
     */
    private fun goldenLevels(range: IntRange): List<Int> =
        if (range.last - range.first < 30) range.toList()
        else range.filter { it == range.first || it == range.last || it % 10 == 0 || it in setOf(29, 34, 35, 59) }

    /**
     * CRC-64 of each encoder's output at its default and at each level, on [sample]: LZMA's levels
     * 7 to 9 when [large], everything else otherwise.
     */
    private fun outputs(large: Boolean = false): Map<String, String> {
        val data = sample(1 shl 18)
        val out = linkedMapOf<String, String>()
        for (encoder in encoders) {
            if (!large) out["${encoder.id.name} default"] = crc(encoder.compress(data))
            encoder.levels?.let(::goldenLevels)?.filter { isLargeLzmaLevel(encoder.id, it) == large }
                ?.forEach { out["${encoder.id.name} $it"] = crc(encoder.compress(data, LevelOptions(it))) }
        }
        if (large) return out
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
        assertEquals(GOLDEN.keys, actual.keys + outputKeysAtLargeLzmaLevels())
    }

    private fun outputKeysAtLargeLzmaLevels(): Set<String> =
        encoders.filter { isLargeLzmaLevel(it.id, 7) }.flatMap { e -> (7..9).map { "${e.id.name} $it" } }.toSet()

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
            "lzma default" to "15a58f58d4986449",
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
            "lzma2 default" to "022f3b6727ecefd5",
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
            "xz default" to "3fca662b267457c3",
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
            "lzip default" to "162361689ce04e1d",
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
            "brotli default" to "c6dfe8cb4cad474f",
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
            "ppmd default" to "e7128c5a6542d4da",
            "ppmd 1" to "baafe4074ea4cfa0",
            "ppmd 2" to "481f7bb3a2c44bea",
            "ppmd 3" to "3f290a22fb610bde",
            "ppmd 4" to "3b1708aa2dac4cc6",
            "ppmd 5" to "e7128c5a6542d4da",
            "ppmd 6" to "35b77887be41a5fc",
            "ppmd 7" to "466c392ffd53c1ea",
            "ppmd 8" to "d61db0451e7d36fd",
            "ppmd 9" to "2208ca61acf8daad",
            "lz4 default" to "f2c8605e8f3532ff",
            "lz4 1" to "f2c8605e8f3532ff",
            "lz4 2" to "f2c8605e8f3532ff",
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
            "snappy default" to "1d0a957d80375637",
            "snappy-framed default" to "33412b15f7871e5b",
            "lzfse default" to "523c144b7e174a50",
            "lzvn default" to "d0784b01b36f8703",
        "lzop default" to "bc090834609997fc",
        "lzop 1" to "bf6fd64f45aecfbf",
        "lzop 2" to "5132b866048612c0",
        "lzop 3" to "8d5083c9b6c925d2",
        "lzop 4" to "3d89ef26765cec67",
        "lzop 5" to "bc090834609997fc",
        "lzop 6" to "c88832e0650cbd52",
        "lzop 7" to "45275d3170d079e9",
        "lzop 8" to "e90a8d550abd73d6",
        "lzop 9" to "f3baef46ccc86d02",
        "lzo1x default" to "49c71037e60074b5",
        "lzo1x 1" to "c4724313503fa4d0",
        "lzo1x 2" to "49c71037e60074b5",
        "lzo1x 3" to "49c71037e60074b5",
        "lzo1x 4" to "49c71037e60074b5",
        "lzo1x 5" to "49c71037e60074b5",
        "lzo1x 6" to "49c71037e60074b5",
        "lzo1x 7" to "8ffd58848d8f9e89",
        "lzo1x 8" to "f2952a34c114177a",
        "lzo1x 9" to "f2952a34c114177a",
        "lzx default" to "5f1bc6416b325f67",
        "lzx 1" to "31645bc93ac5cccf",
        "lzx 10" to "d7901abb82405805",
        "lzx 20" to "b8ff5c49b7c3fea0",
        "lzx 29" to "afcdbecb9b90b55b",
        "lzx 30" to "aa8b9f69df6f9bee",
        "lzx 34" to "dbfda133ffcc4f04",
        "lzx 35" to "e80f6dc8bcafd570",
        "lzx 40" to "4bfc4fa9660dd3e3",
        "lzx 50" to "5f1bc6416b325f67",
        "lzx 59" to "81d1c1a39e97ae08",
        "lzx 60" to "c13ff2e761c39fbd",
        "lzx 70" to "d8c860b56e35fd17",
        "lzx 80" to "58c4e8c7eb03c375",
        "lzx 90" to "016fb26eefecf2b1",
        "lzx 100" to "69713e1f1985d725",
        "xpress-huffman default" to "35a660e5bf84c06f",
        "xpress-huffman 1" to "0b46b4bc5afcdecb",
        "xpress-huffman 10" to "8481bd94c1ff49a7",
        "xpress-huffman 20" to "eaf89b562edc1a7f",
        "xpress-huffman 29" to "93c0e6912ebd3146",
        "xpress-huffman 30" to "347531bdb2e47a94",
        "xpress-huffman 34" to "31c6dafbe329b4f8",
        "xpress-huffman 35" to "1cd6cfa5554f677b",
        "xpress-huffman 40" to "96186ebacc4db4fa",
        "xpress-huffman 50" to "35a660e5bf84c06f",
        "xpress-huffman 59" to "c60ff0467cf7b6e0",
        "xpress-huffman 60" to "39ade3b003242682",
        "xpress-huffman 70" to "e1aebda55d38761a",
        "xpress-huffman 80" to "910941bd40dd85aa",
        "xpress-huffman 90" to "3205566e116f034c",
        "xpress-huffman 100" to "e82e8cca9e33a112",
        "lznt1 default" to "02a9e6776c005313",
            "lzw default" to "554a0cf69937f392",
            "compress default" to "e6a4587beb9d05cd",
            "packbits default" to "f2c821b91fa61d47",
            "palmdoc default" to "2c27730fcdeae7a7",
            "DEFLATE zopfli 5" to "7a710652f0fbb83c",
        )
    }
}
