package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.wim.WimWriteOptions
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.archive.wim.WimWriter
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.lz4.Lz4
import io.github.yuroyami.archivekodec.codec.lz4.Lz4BlockSize
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Decoders declare the memory a header asks for before they allocate it:
 * one byte under the declared amount fails with a [DecompressionBombException] that names
 * the decoder memory limit, and the declared amount itself decodes.
 */
class DecoderMemoryTest {
    private val text = LzxCabinet.sample(100_000, 7)

    private fun limit(bytes: Long) = ArchiveLimits { maxDecoderMemory = bytes }

    private fun streamed(codec: Codec, data: ByteArray, limits: ArchiveLimits): ByteArray {
        val out = ArrayList<Byte>()
        codec.decompress(ByteSource.of(data), ByteSink { b, o, n -> for (i in o until o + n) out += b[i] }, limits)
        return out.toByteArray()
    }

    private fun refused(what: String, block: () -> Unit) {
        val error = assertFailsWith<DecompressionBombException>(what) { block() }
        assertTrue("decoder memory limit" in error.message!!, error.message)
    }

    @Test
    fun lz4FramesDeclareTheirBlocks() {
        for ((size, bytes) in listOf(Lz4BlockSize.KB_64 to 64 * 1024L, Lz4BlockSize.MB_4 to (4L shl 20))) {
            val frame = Codecs.LZ4.compress(text, Lz4Options { blockSize = size })
            val memory = 2 * bytes + 2 * 65_536
            refused("$size") { streamed(Codecs.LZ4, frame, limit(memory - 1)) }
            assertContentEquals(text, streamed(Codecs.LZ4, frame, limit(memory)), "$size")
        }
    }

    @Test
    fun bzip2DeclaresItsBlockTable() {
        val stream = Codecs.BZIP2.compress(text)
        val memory = 4L * (stream[3] - '0'.code.toByte()) * 100_000
        refused("bzip2") { Codecs.BZIP2.decompress(stream, limit(memory - 1)) }
        assertContentEquals(text, Codecs.BZIP2.decompress(stream, limit(memory)))
    }

    @Test
    fun lzfseDeclaresItsTables() {
        val stream = Lzfse.compress(text)
        // The decoder's need is internal to its module; the refusal names it.
        val needed = assertFailsWith<DecompressionBombException> { Lzfse.decompress(stream, limit(1)) }
            .message.orEmpty().let { Regex("""needs (\d+) B""").find(it)?.groupValues?.get(1)?.toLong() }
        assertTrue(needed != null && needed > 1, "the refusal names the memory it needs")
        refused("lzfse") { Lzfse.decompress(stream, limit(needed - 1)) }
        assertContentEquals(text, Lzfse.decompress(stream, limit(needed)))
    }

    @Test
    fun lz4LegacyBlocksDeclareThemselves() {
        val block = Lz4.blockCompress(text)
        val size = block.size
        val legacy = byteArrayOf(0x02, 0x21, 0x4c, 0x18) +
            byteArrayOf(size.toByte(), (size ushr 8).toByte(), (size ushr 16).toByte(), (size ushr 24).toByte()) + block
        val memory = size + (8L shl 20)
        refused("legacy") { streamed(Codecs.LZ4, legacy, limit(memory - 1)) }
        assertContentEquals(text, streamed(Codecs.LZ4, legacy, limit(memory)))
    }

    @Test
    fun lzopBlocksDeclareThemselves() {
        val packed = Codecs.LZOP.compress(text)
        refused("lzop") { streamed(Codecs.LZOP, packed, limit(text.size - 1L)) }
        assertContentEquals(text, streamed(Codecs.LZOP, packed, limit(2L * text.size)))
    }

    @Test
    fun cabinetLzxDeclaresItsWindow() {
        for (bits in listOf(15, 21)) {
            val cab = LzxCabinet.build(listOf("t" to text), bits)
            // Two windows, a frame, a frame's E8 copy and the match slack.
            val memory = (2L shl bits) + 2 * 32_768 + 512
            CabReader(ByteArrayRandomAccessSource(cab), limit(memory - 1)).use { reader ->
                refused("2^$bits") { reader.read(reader.entries()[0]) }
            }
            CabReader(ByteArrayRandomAccessSource(cab), limit(memory)).use { reader ->
                assertContentEquals(text, reader.read(reader.entries()[0]), "2^$bits")
            }
        }
    }

    @Test
    fun wimChunksDeclareThemselves() {
        for (compression in listOf(CodecId.XPRESS_HUFFMAN, CodecId.LZX)) {
            val wim = WimWriter.write(listOf(EntrySpec.file("t", text)), WimWriteOptions {
                this.compression = compression
                chunkSize = 1 shl 15
            })
            val memory = 2L * (1 shl 15)
            WimReader(ByteArrayRandomAccessSource(wim), limit(memory - 1)).use { reader ->
                refused("$compression") { reader.read(reader.entries().single { it.name == "t" }) }
            }
            WimReader(ByteArrayRandomAccessSource(wim), limit(memory)).use { reader ->
                assertContentEquals(text, reader.read(reader.entries().single { it.name == "t" }), "$compression")
            }
        }
    }
}
