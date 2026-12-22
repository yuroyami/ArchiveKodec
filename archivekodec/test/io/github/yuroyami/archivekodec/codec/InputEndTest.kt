package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.write
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** How decoders treat the end of their input: padding, other framings and sources that stall. */
class InputEndTest {
    private val data = "hello".encodeToByteArray()

    private fun streamed(codec: Decoder, bytes: ByteArray): ByteArray {
        val out = ByteArrayBuilder()
        codec.decompress(ByteSource.of(bytes), { b, o, n -> out.append(b, o, n) }, ArchiveLimits.DEFAULT)
        return out.toByteArray()
    }

    @Test
    fun zeroBytesMayPadStreamsWithoutSkippableFrames() {
        for (codec in listOf(Codecs.GZIP, Codecs.BZIP2, Codecs.XZ, Codecs.LZIP)) {
            // xz padding comes in groups of four.
            for (padding in listOf(4, 512, 100_000)) {
                val padded = codec.compress(data) + ByteArray(padding)
                assertContentEquals(data, codec.decompress(padded), "${codec.id} $padding")
                assertContentEquals(data, streamed(codec, padded), "${codec.id} $padding streamed")
                val junk = padded + byteArrayOf(1)
                assertFailsWith<ArchiveException>("${codec.id}") { codec.decompress(junk) }
                assertFailsWith<ArchiveException>("${codec.id} streamed") { streamed(codec, junk) }
            }
            assertContentEquals(data + data, codec.decompress(codec.compress(data) + codec.compress(data)), "${codec.id} twice")
        }
        for (codec in listOf(Codecs.ZSTD, Codecs.LZ4)) {
            assertFailsWith<ArchiveException>("${codec.id}") { codec.decompress(codec.compress(data) + ByteArray(512)) }
        }
    }

    @Test
    fun gzipDoesNotReadZlib() {
        val zlib = Codecs.ZLIB.compress(data)
        assertFailsWith<ArchiveFormatException> { Codecs.GZIP.decompress(zlib) }
        assertFailsWith<ArchiveFormatException> { streamed(Codecs.GZIP, zlib) }
    }

    @Test
    fun aSourceThatReturnsNothingFails() {
        for (codec in listOf(Codecs.SNAPPY, Codecs.GZIP, Codecs.XZ, Codecs.ZSTD)) {
            var calls = 0
            val stalled = ByteSource { _, _, _ -> if (++calls > 1_000) -1 else 0 }
            assertFailsWith<ArchiveFormatException>("${codec.id}") { codec.decompress(stalled, { _, _, _ -> }, ArchiveLimits.DEFAULT) }
            assertEquals(1, calls, "${codec.id}")
        }
    }

    @Test
    fun sevenZipTakesZstdAsAnEntryMethod() {
        val bytes = SevenZipWriter.write(listOf(EntrySpec.file("a", ByteArray(100)) { method = CodecId.ZSTD }), SevenZipWriteOptions { codecs = Codecs.REGISTRY })
        SevenZipReader(ByteArrayRandomAccessSource(bytes), ArchiveOpenOptions { codecs = Codecs.REGISTRY }).let { assertContentEquals(ByteArray(100), it.read(it.entries().single())) }
    }

    @Test
    fun aZstdFrameNeverStartsWithAnRleBlock() {
        // Decoders before zstd 1.4.4 refuse a frame whose first block is RLE.
        val frame = Codecs.ZSTD.compress(ByteArray(1_000))
        val descriptor = frame[4].toInt() and 0xFF
        val single = descriptor and 0x20 != 0
        val sizeField = when (descriptor ushr 6) { 0 -> if (single) 1 else 0; 1 -> 2; 2 -> 4; else -> 8 }
        val block = 5 + (if (single) 0 else 1) + sizeField
        assertEquals(2, (frame[block].toInt() ushr 1) and 3, "block type")
        assertContentEquals(ByteArray(1_000), Codecs.ZSTD.decompress(frame))
    }
}
