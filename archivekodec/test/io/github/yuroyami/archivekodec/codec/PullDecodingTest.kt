package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** `Decoder.source`: the caller asks for decoded bytes, and the codec reads only what it needs for them. */
class PullDecodingTest {
    /** Counts what is read, and that it was closed. */
    private class Counting(private val bytes: ByteArray, private val step: Int = Int.MAX_VALUE) : ByteSource {
        var read = 0
        var closed = false
        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (read == bytes.size) return -1
            val n = minOf(length, step, bytes.size - read)
            bytes.copyInto(into, offset, read, read + n)
            read += n
            return n
        }
        override fun close() { closed = true }
    }

    private val onDemand = listOf(
        Codecs.DEFLATE, Codecs.DEFLATE64, Codecs.ZLIB, Codecs.GZIP, Codecs.BZIP2, Codecs.ZSTD, Codecs.LZ4, Codecs.LZMA, Codecs.LZMA2,
        Codecs.XZ, Codecs.LZIP, Codecs.LZOP, Codecs.COMPRESS,
    )
    private val all = onDemand + listOf(Codecs.BROTLI, Codecs.SNAPPY, Codecs.SNAPPY_FRAMED, Codecs.PPMD, Codecs.LZW, Codecs.PACKBITS, Codecs.PALMDOC)

    /** Text with stretches of noise, so literals, matches and stored blocks all occur. */
    private fun sample(size: Int): ByteArray {
        val random = Random(7)
        val words = "the window holds what a match may copy from an earlier block of data ".encodeToByteArray()
        return ByteArray(size) { i -> if (i / 5000 % 4 == 3) random.nextInt().toByte() else words[(i * 7L / 5 % words.size).toInt()] }
    }

    private fun drain(source: ByteSource, piece: Int): ByteArray {
        val out = ByteArrayBuilder()
        val buffer = ByteArray(piece + 2)
        while (true) {
            val n = source.read(buffer, 1, piece)
            if (n < 0) break
            assertTrue(n in 1..piece, "a read of $piece gave $n")
            out.append(buffer, 1, n)
        }
        assertEquals(-1, source.read(buffer, 0, 1), "the end stays the end")
        return out.takeByteArray()
    }

    @Test
    fun everyCodecGivesItsBytesInAnyPieces() {
        for (data in listOf(ByteArray(0), byteArrayOf(5), sample(150_000))) for (codec in all) {
            val packed = codec.compress(data)
            for ((step, piece) in listOf(Int.MAX_VALUE to 65_536, 1000 to 777, 1 to 4096)) {
                val input = Counting(packed, step)
                val source = codec.source(input)
                assertContentEquals(data, drain(source, piece), "$codec, ${data.size} bytes, input by $step, output by $piece")
                source.close()
                assertTrue(input.closed, "$codec closes its input")
            }
        }
    }

    @Test
    fun aFewBytesNeedLittleOfTheInput() {
        val short = Random(3).nextBytes(4_000_000)
        // A block is the least a codec can decode, and LZ4's hold 4 MiB.
        val long = Random(3).nextBytes(10_000_000)
        for (codec in onDemand) {
            val data = if (codec == Codecs.LZ4) long else short
            val input = Counting(codec.compress(data))
            codec.source(input).use { source ->
                val head = ByteArray(100)
                var got = 0
                while (got < head.size) got += source.read(head, got, head.size - got)
                assertContentEquals(data.copyOf(100), head, "$codec")
            }
            assertTrue(input.read < data.size * 5L / 8, "$codec read ${input.read} bytes for 100")
        }
    }

    @Test
    fun joinedGzipMembersReadAsOneStream() {
        val parts = List(3) { sample(1000 + it) }
        val joined = parts.map { Codecs.GZIP.compress(it) }.reduce { a, b -> a + b }
        assertContentEquals(parts.reduce { a, b -> a + b }, drain(Codecs.GZIP.source(Counting(joined, 7)), 100))
    }

    @Test
    fun cutStreamsFailInTheReadThatReachesTheDamage() {
        val data = sample(100_000)
        for (codec in onDemand.filter { it != Codecs.COMPRESS }) {
            val packed = codec.compress(data)
            assertFailsWith<ArchiveException>("$codec") { drain(codec.source(Counting(packed.copyOf(packed.size * 2 / 3))), 5000) }
        }
    }

    @Test
    fun limitsApplyAsTheBytesAreRead() {
        val data = sample(400_000)
        val limits = ArchiveLimits { maxUncompressedBytes = 200_000 }
        for (codec in all) assertFailsWith<DecompressionBombException>("$codec") { drain(codec.source(Counting(codec.compress(data)), limits), 5000) }
    }
}
