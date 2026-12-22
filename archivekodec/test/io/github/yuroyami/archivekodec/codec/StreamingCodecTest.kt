package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdDictionary
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.wrapper.Gzip
import io.github.yuroyami.archivekodec.wrapper.GzipHeader
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.hex

/** Streaming DEFLATE, zlib and gzip (#154, Stage 2): sessions out, sources in, any chunking. */
class StreamingCodecTest {
    private val codecs = listOf(Codecs.DEFLATE, Codecs.ZLIB, Codecs.GZIP, Codecs.BZIP2, Codecs.XZ, Codecs.ZSTD, Codecs.LZ4, Codecs.LZIP, Codecs.LZMA2, Codecs.DEFLATE64, Codecs.LZOP, Codecs.LZMA, Codecs.SNAPPY_FRAMED, Codecs.PPMD, Codecs.BROTLI)
    /** These have no end marker or check, so a cut stream may read as a shorter one: no damage test. */
    private val lenient = listOf(Codecs.LZW, Codecs.PACKBITS, Codecs.COMPRESS, Codecs.PALMDOC)

    private class Collector : ByteSink {
        val out = ByteArrayBuilder(1024)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = out.append(bytes, offset, length)
    }

    /** A source that hands out at most [step] bytes per read. */
    private fun trickle(bytes: ByteArray, step: Int): ByteSource {
        var position = 0
        return ByteSource { into, offset, length ->
            if (position == bytes.size) -1 else {
                val n = minOf(length, step, bytes.size - position)
                bytes.copyInto(into, offset, position, position + n)
                position += n
                n
            }
        }
    }

    private fun data(size: Int, seed: Int = 1): ByteArray {
        var x = seed
        fun next(): Int { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); return x }
        val words = listOf("stream ", "chunk ", "window ", "session ", "flush ")
        val out = ByteArrayBuilder(size)
        while (out.size < size) {
            val w = words[(next() ushr 1) % words.size].encodeToByteArray()
            out.append(w, 0, minOf(w.size, size - out.size))
        }
        return out.takeByteArray()
    }

    private fun encode(codec: Codec, input: ByteArray, piece: Int, options: CodecOptions? = null): ByteArray {
        val sink = Collector()
        val session = if (options == null) codec.encoder(sink) else codec.encoder(sink, options)
        var at = 0
        while (at < input.size) {
            val n = minOf(piece, input.size - at)
            session.write(input, at, n)
            at += n
        }
        session.finish()
        session.finish()
        return sink.out.takeByteArray()
    }

    private fun decode(codec: Codec, stream: ByteArray, step: Int, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray {
        val sink = Collector()
        val count = codec.decompress(trickle(stream, step), sink, limits)
        val out = sink.out.takeByteArray()
        assertEquals(out.size.toLong(), count)
        return out
    }

    @Test
    fun sessionsAndSourcesRoundTripAtEveryChunking() {
        // Across the 1 MiB chunk edge, so matches must reach into the previous chunk's window.
        val big = data(3_000_000)
        for (codec in codecs + lenient) {
            for (input in listOf(ByteArray(0), "x".encodeToByteArray(), data(70_000), big)) {
                for (piece in listOf(1 shl 20, 100_003, 4096)) {
                    if (input.size < 100 && piece != 4096) continue
                    val stream = encode(codec, input, piece)
                    // The whole-array decoder reads the streamed encoding, and the streamed decoder
                    // reads it a few bytes at a time or a large window at a time.
                    assertContentEquals(input, codec.decompress(stream, ArchiveLimits.UNBOUNDED), "${codec.id} array")
                    for (step in listOf(7, 65_536)) {
                        if (input.size > 100_000 && step == 7 && piece != 4096) continue
                        assertContentEquals(input, decode(codec, stream, step, ArchiveLimits.UNBOUNDED), "${codec.id} step $step")
                    }
                }
            }
            // A one-byte trickle through a small stream exercises every refill path.
            val small = data(5000, 9)
            assertContentEquals(small, decode(codec, codec.compress(small), 1))
        }
    }

    @Test
    fun streamingCostsLittleAgainstAWholeArrayEncode() {
        // The second half repeats the first, past a chunk edge: the dictionary keeps it a match.
        val half = data(1_500_000, 4)
        val input = half + half
        val whole = Codecs.DEFLATE.compress(input).size
        val streamed = encode(Codecs.DEFLATE, input, 65_536).size
        assertTrue(streamed < whole * 1.05 + 1024, "streamed $streamed vs whole $whole")
        val level9 = encode(Codecs.GZIP, input, 65_536, DeflateOptions { level = 9 })
        assertContentEquals(input, decode(Codecs.GZIP, level9, 4096, ArchiveLimits.UNBOUNDED))
    }

    @Test
    fun gzipStreamsReadEveryMemberHeaderAndPadding() {
        val a = data(10_000, 2)
        val b = data(20_000, 3)
        val named = Gzip.compress(b, GzipHeader { name = "b.txt"; comment = "second member"; hasHeaderCrc = true; extra = ByteArray(300) { it.toByte() } })
        val stream = Gzip.compress(a) + ByteArray(5) + named + ByteArray(3)
        for (step in listOf(1, 13, 1 shl 16)) assertContentEquals(a + b, decode(Codecs.GZIP, stream, step))
    }

    @Test
    fun damageTruncationAndLimitsFail() {
        val input = data(200_000, 5)
        for (codec in codecs) {
            val stream = codec.compress(input)
            assertFailsWith<io.github.yuroyami.archivekodec.base.ArchiveException>("${codec.id} cut") { decode(codec, stream.copyOf(stream.size - 3), 1000) }
            assertFailsWith<DecompressionBombException>("${codec.id} size") { decode(codec, stream, 1000, ArchiveLimits { maxUncompressedBytes = 100_000 }) }
        }
        assertFailsWith<ArchiveFormatException> { decode(Codecs.ZLIB, Codecs.ZLIB.compress(input) + byteArrayOf(1), 1000) }
        assertFailsWith<ArchiveFormatException> { decode(Codecs.DEFLATE, Codecs.DEFLATE.compress(input) + byteArrayOf(1), 1000) }
        assertFailsWith<ArchiveFormatException> { decode(Codecs.GZIP, Codecs.GZIP.compress(input) + byteArrayOf(9, 9), 1000) }
        val crc = Codecs.GZIP.compress(input).also { it[it.size - 6] = (it[it.size - 6].toInt() xor 1).toByte() }
        assertFailsWith<ArchiveFormatException> { decode(Codecs.GZIP, crc, 1000) }
        // The ratio counts the compressed bytes read so far: zeros expand far past 50:1.
        val zeros = Codecs.GZIP.compress(ByteArray(2_000_000))
        assertFailsWith<DecompressionBombException> { decode(Codecs.GZIP, zeros, 512, ArchiveLimits { maxCompressionRatio = 50 }) }
    }

    @Test
    fun theFinalFlushOfAStreamedInflateAnswersToTheRatio() {
        // 500 KB of zeros never fills the 1 MiB output buffer, so all of it goes out in the
        // final flush; it is still measured against the compressed bytes, about 1000:1.
        val zeros = ByteArray(500_000)
        for (codec in listOf(Codecs.DEFLATE, Codecs.ZLIB, Codecs.GZIP)) {
            val stream = codec.compress(zeros)
            val sink = Collector()
            assertFailsWith<DecompressionBombException>(codec.id.toString()) {
                codec.decompress(ByteSource.of(stream), sink, ArchiveLimits { maxCompressionRatio = 100 })
            }
            assertEquals(0, sink.out.size, codec.id.toString())
            assertContentEquals(zeros, decode(codec, stream, 4096, ArchiveLimits { maxCompressionRatio = 2000 }), codec.id.toString())
        }
        // Across gzip members the ratio still counts from the start of the stream: a little over
        // the whole stream's ratio passes, though the second member alone is twice as dense.
        val twice = Codecs.GZIP.compress(zeros) + Codecs.GZIP.compress(zeros)
        val ratio = 2 * zeros.size / twice.size
        assertContentEquals(zeros + zeros, decode(Codecs.GZIP, twice, 4096, ArchiveLimits { maxCompressionRatio = ratio + ratio / 10 }))
        assertFailsWith<DecompressionBombException> { decode(Codecs.GZIP, twice, 4096, ArchiveLimits { maxCompressionRatio = ratio / 2 }) }
    }

    @Test
    fun singleBytesPutBeforeTheLastFlushStillAnswerToTheLimits() {
        // brotli: MLEN 1,000,000 of one 0-bit literal, 13 bytes; zstd: eight RLE blocks of
        // 131,072 bytes, 38 bytes. Both put single bytes, which once reached the sink in the final
        // flush without a limit check.
        val brotli = hex("ea47e8014004057e01f8a73b00")
        val zstd = hex("28b52ffd00500200104102001041020010410200104102001041020010410200104103001041")
        for ((codec, stream) in listOf(Codecs.BROTLI to brotli, Codecs.ZSTD to zstd)) {
            val sink = Collector()
            assertFailsWith<DecompressionBombException>(codec.id.toString()) {
                codec.decompress(ByteSource.of(stream), sink, ArchiveLimits { maxUncompressedBytes = 100_000 })
            }
            assertTrue(sink.out.size <= 100_000, "${codec.id}: ${sink.out.size} bytes reached the sink")
            assertFailsWith<DecompressionBombException>(codec.id.toString()) {
                codec.decompress(ByteSource.of(stream), Collector(), ArchiveLimits { maxCompressionRatio = 10_000 })
            }
        }
    }

    @Test
    fun rawLzma2DecodesWithinTheDecoderMemoryLimit() {
        // Raw LZMA2 names no dictionary: the decoder keeps maxDecoderMemory of history, and a
        // match that reaches further fails instead of reading outside it.
        var x = 7
        val noise = ByteArray(100_000) { x = x * 1103515245 + 12345; (x ushr 16).toByte() }
        val stream = Codecs.LZMA2.compress(noise + noise)
        assertContentEquals(noise + noise, decode(Codecs.LZMA2, stream, 4096, ArchiveLimits { maxDecoderMemory = 1L shl 20 }))
        assertFailsWith<ArchiveFormatException> { decode(Codecs.LZMA2, stream, 4096, ArchiveLimits { maxDecoderMemory = 65_536 }) }
    }

    @Test
    fun flushedSessionsStayOneStream() {
        val a = data(300_000, 10)
        val b = data(200_000, 11)
        for (codec in listOf(Codecs.LZMA2, Codecs.DEFLATE64)) {
            val sink = Collector()
            val session = codec.encoder(sink)
            session.write(a, 0, a.size)
            session.flush()
            session.flush()
            session.write(b, 0, b.size)
            session.finish()
            val stream = sink.out.takeByteArray()
            assertContentEquals(a + b, codec.decompress(stream, ArchiveLimits.UNBOUNDED), codec.id.toString())
            assertContentEquals(a + b, decode(codec, stream, 1000, ArchiveLimits.UNBOUNDED), codec.id.toString())
        }
    }

    /**
     * After [EncoderSession.flush], the output so far plus the format's shortest ending decodes to
     * everything written; after [EncoderSession.fullFlush], raw DEFLATE, zstd and LZ4 output from
     * that point on is a stream of its own.
     */
    @Test
    fun aFlushMakesEverythingWrittenDecodable() {
        val a = data(150_000, 21)
        val b = data(90_000, 22)
        // The bytes that end a stream at a flush point, where a format has a short ending.
        val endings = mapOf(
            Codecs.DEFLATE to byteArrayOf(3, 0), // a final, empty fixed-Huffman block
            Codecs.DEFLATE64 to byteArrayOf(3, 0),
            Codecs.LZ4 to byteArrayOf(), Codecs.SNAPPY_FRAMED to byteArrayOf(),
            Codecs.LZOP to byteArrayOf(0, 0, 0, 0), // the end-of-stream block
            Codecs.BROTLI to byteArrayOf(3), // ISLAST, ISLASTEMPTY
            Codecs.LZMA2 to byteArrayOf(0), // the end marker
        )
        val fullFlushing = listOf(Codecs.DEFLATE, Codecs.ZLIB, Codecs.GZIP, Codecs.DEFLATE64, Codecs.ZSTD, Codecs.LZ4,
            Codecs.LZMA2, Codecs.XZ, Codecs.LZIP, Codecs.BZIP2, Codecs.LZOP, Codecs.SNAPPY_FRAMED)
        for (codec in (endings.keys + fullFlushing).distinct()) for (full in listOf(false, true)) {
            if (full && codec !in fullFlushing) continue
            val name = "${codec.id} full=$full"
            val sink = Collector()
            val session = codec.encoder(sink)
            session.write(a, 0, a.size)
            if (full) session.fullFlush() else session.flush()
            val prefix = sink.out.toByteArray()
            endings[codec]?.let { ending ->
                assertTrue(a.contentEquals(codec.decompress(prefix + ending, ArchiveLimits.UNBOUNDED)), "$name: the flushed prefix")
            }
            // A streaming decoder gives everything written without the stream's end.
            if (codec in listOf(Codecs.ZSTD, Codecs.XZ, Codecs.LZMA2)) {
                val source = codec.source(ByteSource.of(prefix), ArchiveLimits.UNBOUNDED)
                val read = ByteArray(a.size)
                var at = 0
                while (at < read.size) at += source.read(read, at, read.size - at).also { check(it > 0) { "$name ends at $at" } }
                assertContentEquals(a, read, name)
            }
            session.write(b, 0, b.size)
            session.finish()
            val stream = sink.out.takeByteArray()
            assertTrue((a + b).contentEquals(decode(codec, stream, 1000, ArchiveLimits.UNBOUNDED)), name)
            if (full && codec in listOf(Codecs.DEFLATE, Codecs.ZSTD, Codecs.LZ4)) {
                val tail = stream.copyOfRange(prefix.size, stream.size)
                assertTrue(b.contentEquals(codec.decompress(tail, ArchiveLimits.UNBOUNDED)), "$name: the tail stands alone")
            }
        }
        for (codec in listOf(Codecs.BROTLI, Codecs.LZMA, Codecs.PPMD)) {
            assertFailsWith<UnsupportedOperationException>(codec.id.toString()) { codec.encoder(Collector()).fullFlush() }
        }
    }

    /** Sessions of these codecs keep one window for all input, so they lose nearly nothing against `compress`. */
    @Test
    fun longSessionsStayAsSmallAsOneShotOutput() {
        // A block of noise that comes back 3 MB later: only a window over the whole input finds it.
        val noise = kotlin.random.Random(5).nextBytes(700_000)
        val input = noise + data(3_000_000, 31) + noise + ByteArray(400_000) + data(1_000_000, 32)
        val cases = listOf<Pair<Codec, CodecOptions>>(
            Codecs.ZSTD to LevelOptions(9), Codecs.ZSTD to LevelOptions(17),
            Codecs.LZMA2 to LevelOptions(3), Codecs.LZMA2 to LevelOptions(4),
            Codecs.XZ to LevelOptions(3), Codecs.LZIP to LevelOptions(6),
        )
        for ((codec, options) in cases) {
            val whole = codec.compress(input, options)
            for (piece in listOf(4097, input.size)) {
                val stream = encode(codec, input, piece, options)
                assertContentEquals(input, codec.decompress(stream, ArchiveLimits.UNBOUNDED), "${codec.id} $options piece $piece")
                assertTrue(stream.size < whole.size * 1.01, "${codec.id} $options: ${stream.size} bytes against ${whole.size}")
            }
        }
    }

    /** Input of several windows, so the encoders move their buffers and tables many times. */
    @Test
    fun sessionsSlideOverInputOfManyWindows() {
        val block = data(300_000, 41) + kotlin.random.Random(6).nextBytes(60_000)
        val input = ByteArray(12_000_000) { block[(it + it / 1_000_003) % block.size] }
        val dictionary = ZstdDictionary.of(data(300_000, 41))
        val cases = listOf<Pair<Codec, CodecOptions>>(
            Codecs.ZSTD to LevelOptions(1), Codecs.ZSTD to LevelOptions(3), Codecs.ZSTD to LevelOptions(5),
            Codecs.ZSTD to LevelOptions(13), Codecs.ZSTD to LevelOptions(16),
            Codecs.ZSTD to ZstdOptions { level = 1; this.dictionary = dictionary },
            Codecs.LZMA2 to LevelOptions(0), Codecs.XZ to LevelOptions(1), Codecs.LZIP to LevelOptions(1),
        )
        for ((codec, options) in cases) {
            val stream = encode(codec, input, 1_000_000, options)
            val decoder = if ((options as? ZstdOptions)?.dictionary != null) ZstdCodecs.decoder(dictionary) else codec
            assertContentEquals(input, decoder.decompress(stream, ArchiveLimits.UNBOUNDED), "${codec.id} $options")
        }
    }

    @Test
    fun sessionsWriteWhatTheOneShotEncodersWrite() {
        val input = data(700_000, 12)
        val runs = ByteArray(300_000) { (it / 1000 % 3).toByte() }
        val cases = listOf<Triple<Codec, CodecOptions?, ByteArray>>(
            Triple(Codecs.LZW, null, input),
            Triple(Codecs.LZW, io.github.yuroyami.archivekodec.codec.lzw.LzwOptions.TIFF_OLD_STYLE, input),
            Triple(Codecs.LZW, io.github.yuroyami.archivekodec.codec.lzw.LzwOptions.gif(4), ByteArray(200_000) { (it * 7 / 13 % 16).toByte() }),
            Triple(Codecs.COMPRESS, null, input),
            Triple(Codecs.LZOP, null, input),
            Triple(Codecs.SNAPPY_FRAMED, null, input),
            // Below 1 MiB the session holds the input; past it, the model is the largest.
            Triple(Codecs.PPMD, null, input),
            Triple(Codecs.PPMD, null, data(1_300_000, 14)),
            // Past several 512 KiB pieces. A brotli session takes window 22 where compress fits the
            // window to the input. Quality 11, the default, is slow, so its input is shorter.
            Triple(Codecs.BROTLI, io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions { quality = 1; window = 22 }, data(2_500_000, 15)),
            Triple(Codecs.BROTLI, io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions { window = 22 }, data(1_100_000, 15)),
        )
        for ((codec, options, bytes) in cases) {
            val expected = if (options == null) codec.compress(bytes) else codec.compress(bytes, options)
            for (piece in listOf(1, 4097, 1 shl 20)) {
                if (piece == 1 && bytes.size > 300_000) continue
                assertContentEquals(expected, encode(codec, bytes, piece, options), "${codec.id} $options piece $piece")
            }
            assertContentEquals(expected, encode(codec, bytes, bytes.size, options), "${codec.id} whole")
        }
        for (empty in listOf(Codecs.LZW, Codecs.COMPRESS, Codecs.LZOP, Codecs.PACKBITS, Codecs.PALMDOC, Codecs.SNAPPY_FRAMED, Codecs.PPMD)) {
            assertContentEquals(empty.compress(ByteArray(0)), encode(empty, ByteArray(0), 1), empty.id.toString())
        }
        assertContentEquals(Codecs.BROTLI.compress(ByteArray(0), io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions { window = 22 }),
            encode(Codecs.BROTLI, ByteArray(0), 1), "brotli")
        // PackBits breaks runs at its 64 KiB pieces, so only its decoding matches. PDF's variant
        // ends with the length byte 128, which the PDF decode stops at.
        assertContentEquals(runs, Codecs.PACKBITS.decompress(encode(Codecs.PACKBITS, runs, 3000)))
        val pdf = io.github.yuroyami.archivekodec.codec.packbits.PackBitsOptions.PDF_RUN_LENGTH
        val stream = encode(Codecs.PACKBITS, runs, 5000, pdf)
        assertEquals(-128, stream.last().toInt())
        assertContentEquals(runs, io.github.yuroyami.archivekodec.codec.packbits.PackBits.decode(stream, pdf).output)
        assertFailsWith<IllegalArgumentException> { Codecs.LZW.encoder(Collector(), DeflateOptions.DEFAULT) }
        assertFailsWith<IllegalArgumentException> { Codecs.PACKBITS.encoder(Collector(), DeflateOptions.DEFAULT) }
        assertFailsWith<IllegalArgumentException> { encode(Codecs.LZW, byteArrayOf(1, 2, 40), 1, io.github.yuroyami.archivekodec.codec.lzw.LzwOptions.gif(4)) }
    }

    @Test
    fun lenientStreamsStillAnswerToDamageAndLimits() {
        val input = data(200_000, 13)
        for (codec in lenient) {
            assertFailsWith<DecompressionBombException>("${codec.id} size") { decode(codec, codec.compress(input), 1000, ArchiveLimits { maxUncompressedBytes = 100_000 }) }
        }
        // A literal run or a repeat past the end, and an LZW code past the table.
        assertFailsWith<ArchiveFormatException> { decode(Codecs.PACKBITS, byteArrayOf(5, 1, 2), 1) }
        assertFailsWith<ArchiveFormatException> { decode(Codecs.PACKBITS, byteArrayOf(-3), 1) }
        assertFailsWith<ArchiveFormatException> { decode(Codecs.LZW, byteArrayOf(-128, 0, 0x7F, -1), 1) }
        // A PalmDOC copy that reaches before the output, and a framed Snappy chunk with a bad checksum.
        assertFailsWith<ArchiveFormatException> { decode(Codecs.PALMDOC, byteArrayOf(0x41, 0x80.toByte(), 0x10), 1) }
        val framed = Codecs.SNAPPY_FRAMED.compress(input).also { it[16] = (it[16].toInt() xor 1).toByte() }
        assertFailsWith<ArchiveFormatException> { decode(Codecs.SNAPPY_FRAMED, framed, 1000) }
        // Skippable chunks are read past; the stream may hold several identifiers.
        val padded = Codecs.SNAPPY_FRAMED.compress(input) + byteArrayOf(-2, 3, 0, 0, 1, 2, 3) + Codecs.SNAPPY_FRAMED.compress(input)
        assertContentEquals(input + input, decode(Codecs.SNAPPY_FRAMED, padded, 777))
        // Each stops where the array decoder does: PackBits at the input's end, LZW at its end code.
        assertContentEquals(byteArrayOf(1, 2, 2, 2), decode(Codecs.PACKBITS, byteArrayOf(0, 1, -128, -2, 2), 1))
    }

    @Test
    fun encoderOptionsAreCheckedWhenASessionOpens() {
        assertFailsWith<IllegalArgumentException> { Codecs.XZ.encoder(Collector(), DeflateOptions.DEFAULT) }
        assertFailsWith<IllegalArgumentException> { Codecs.BZIP2.encoder(Collector(), DeflateOptions.DEFAULT) }
    }

    @Test
    fun theStreamingXxHash64MatchesTheOneShotHashAtEverySplit() {
        val data = data(300, 8)
        for (length in listOf(0, 1, 7, 31, 32, 33, 64, 100, 300)) {
            val expected = io.github.yuroyami.archivekodec.checksum.XxHash64.hash(data, 0, length)
            for (split in 0..length) {
                val h = io.github.yuroyami.archivekodec.checksum.XxHash64.Streaming()
                h.update(data, 0, split)
                h.update(data, split, length - split)
                assertEquals(expected, h.value(), "length $length split $split")
            }
        }
    }
}
