package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.write
import io.github.yuroyami.archivekodec.archive.zipFile
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.archive.putLe
import io.github.yuroyami.archivekodec.archive.zip.ZipFormat
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.archive.zipExtentPiece
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Known algorithmic attacks cost at most [FACTOR] times an ordinary input of the same size.
 * Each cost is the best of three runs after a warm-up, in
 * CPU time of the test thread, so the bound is relative to the runner, not wall-clock.
 */
class TimeBoundTest {
    private val threads = ManagementFactory.getThreadMXBean()

    private fun now(): Long = if (threads.isCurrentThreadCpuTimeSupported) threads.currentThreadCpuTime else System.nanoTime()

    /** The least CPU time of three runs of [work], after one unmeasured run. */
    private fun cost(work: () -> Unit): Long {
        work()
        return (1..3).minOf {
            val start = now()
            work()
            now() - start
        }
    }

    private fun assertBounded(label: String, attack: () -> Unit, baseline: () -> Unit) {
        val ordinary = cost(baseline).coerceAtLeast(1_000_000)
        val attacked = cost(attack)
        assertTrue(attacked <= FACTOR * ordinary, "$label: ${attacked / 1_000_000} ms against ${ordinary / 1_000_000} ms for an ordinary input")
    }

    /** Words from a small vocabulary, about as compressible as prose. */
    private val text: ByteArray by lazy {
        val words = ("the of and to in is was that for it with as his on be at by had are but from or have an they which one " +
            "you were all her she there would their we him been has when who will more no if out so said what up its about into " +
            "than them can only other new some could time these two may then do first any my now such like our over man me even " +
            "most made after also did many before must through back years where much your way well down should because each just")
            .split(' ').map { it.encodeToByteArray() }
        val out = ByteArray(SIZE)
        var x = 0x2545F491
        var p = 0
        while (p < SIZE) {
            x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
            val word = words[(x ushr 1) % words.size]
            val n = minOf(word.size, SIZE - p)
            word.copyInto(out, p, 0, n)
            p += n
            if (p < SIZE) out[p++] = if (x and 0xF0 == 0) '\n'.code.toByte() else ' '.code.toByte()
        }
        out
    }

    /** One byte throughout, so every match is a distance-1 copy; a different byte every 64 KiB keeps blocks from being runs. */
    private val run: ByteArray by lazy { ByteArray(SIZE) { if (it % 65_536 == 0) 'b'.code.toByte() else 'a'.code.toByte() } }

    private fun decodes(codec: Codec, data: ByteArray): () -> Unit = {
        var total = 0L
        codec.decompress(data, ByteSink { _, _, length -> total += length }, ArchiveLimits.UNBOUNDED)
        assertEquals(SIZE.toLong(), total)
    }

    private fun overlappingMatches(codec: Codec, options: LevelOptions? = LevelOptions(1)) {
        fun compress(data: ByteArray) = if (options == null) codec.compress(data) else codec.compress(data, options)
        assertBounded(codec.id.toString(), decodes(codec, compress(run)), decodes(codec, compress(text)))
    }

    @Test
    fun deflateDistanceOneMatches() = overlappingMatches(Codecs.DEFLATE)

    @Test
    fun zstdDistanceOneMatches() = overlappingMatches(Codecs.ZSTD)

    @Test
    fun lz4DistanceOneMatches() = overlappingMatches(Codecs.LZ4, null)

    @Test
    fun lzmaDistanceOneMatches() = overlappingMatches(Codecs.LZMA)

    @Test
    fun xzDistanceOneMatches() = overlappingMatches(Codecs.XZ)

    @Test
    fun lzmaWindowJustUnderABufferSize() {
        // A .lzma header names any dictionary size. At 1 MiB less 273 the streamed output buffer
        // once stopped doubling 273 bytes above the window and moved the whole window to free
        // each match's 273 bytes; patched into the same stream, it costs what the 8 MiB one does.
        val stream = Codecs.LZMA.compress(run, LevelOptions(1))
        val patched = stream.copyOf().also { putLe(it, 1, (1 shl 20) - 273L, 4) }
        assertBounded("lzma window 1 MiB - 273", decodes(Codecs.LZMA, patched), decodes(Codecs.LZMA, stream))
    }

    /** [count] central directory records named by number, of one stored byte each, all at the local header at 0. */
    private fun zipOfOneSharedHeader(count: Int): ByteArray {
        val piece = zipExtentPiece("00000", byteArrayOf(7))
        val record = piece.directory
        val out = ByteArray(piece.local.size + count * record.size + 22)
        piece.local.copyInto(out)
        var p = piece.local.size
        for (i in 0 until count) {
            record.copyInto(out, p)
            i.toString().padStart(5, '0').encodeToByteArray().copyInto(out, p + 46)
            p += record.size
        }
        putLe(out, p, ZipFormat.EOCD, 4)
        putLe(out, p + 8, count.toLong(), 2); putLe(out, p + 10, count.toLong(), 2)
        putLe(out, p + 12, (count * record.size).toLong(), 4); putLe(out, p + 16, piece.local.size.toLong(), 4)
        return out
    }

    @Test
    fun zipRecordsSharingOneLocalHeader() {
        val count = 65_535
        val limits = ArchiveLimits.UNBOUNDED
        val shared = zipOfOneSharedHeader(count)
        val distinct = ZipWriter.write((0 until count).map { zipFile(it.toString().padStart(5, '0'), byteArrayOf(7), ZipMethod.STORED) })
        fun list(bytes: ByteArray): () -> Unit = {
            val reader = ZipReader(ByteArrayRandomAccessSource(bytes), ArchiveNameDecoder.UTF8, limits)
            try { assertEquals(count, reader.entries().size) } finally { reader.close() }
        }
        assertBounded("ZIP of $count records at one local header", list(shared), list(distinct))
    }

    @Test
    fun isoNamesThatStartAlike() {
        fun image(prefix: String): () -> Unit = {
            val entries = (0 until 8000).map { EntrySpec.file("d/$prefix$it", ByteArray(0)) }
            val names = IsoReader(ByteArrayRandomAccessSource(IsoWriter.write(entries))).use { reader -> reader.entries().map { it.name } }
            assertEquals(8000, names.count { it.startsWith("d/") && it != "d/" })
        }
        assertBounded("8,000 ISO names sharing 41 characters", image("a".repeat(41)), image(""))
    }

    private companion object {
        const val SIZE = 32 shl 20
        const val FACTOR = 20
    }
}
