package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** xz's filters and blocks on write: every filter round-trips, alone and chained, one-shot and streamed. */
class XzFiltersTest {
    private val filters: List<XzFilter> = listOf(XzFilter.Delta(1), XzFilter.Delta(4), XzFilter.Delta(256)) +
        BranchArchitecture.entries.map { XzFilter.Branch(it) } +
        BranchArchitecture.entries.map { XzFilter.Branch(it, it.alignment * 4096) }

    @Test
    fun everyFilterRoundTrips() {
        for (data in listOf(ByteArray(0), ByteArray(3) { 0xE8.toByte() }, code(70_000), samples(50_000))) {
            for (filter in filters) {
                val packed = Codecs.XZ.compress(data, LzmaOptions { level = 1; this.filters = listOf(filter) })
                assertContentEquals(data, Codecs.XZ.decompress(packed), "$filter on ${data.size} bytes")
            }
        }
    }

    @Test
    fun chainsAndBlocksRoundTrip() {
        val data = code(300_000)
        val chain = listOf(XzFilter.Branch(BranchArchitecture.X86), XzFilter.Delta(2), XzFilter.Branch(BranchArchitecture.ARM64))
        for (blockSize in listOf(0, 1, 4096, 65_536, 299_999)) {
            val options = LzmaOptions { level = 0; filters = chain; this.blockSize = blockSize }
            if (blockSize == 1) {
                val small = data.copyOf(50)
                assertContentEquals(small, Codecs.XZ.decompress(Codecs.XZ.compress(small, options)))
                continue
            }
            assertContentEquals(data, Codecs.XZ.decompress(Codecs.XZ.compress(data, options)), "block size $blockSize")
            val out = ArrayList<Byte>()
            val session = Codecs.XZ.encoder(ByteSink { b, o, n -> for (i in o until o + n) out += b[i] }, options)
            var at = 0
            while (at < data.size) { val n = minOf(10_007, data.size - at); session.write(data, at, n); at += n }
            session.finish()
            assertContentEquals(data, Codecs.XZ.decompress(out.toByteArray()), "session, block size $blockSize")
        }
    }

    @Test
    fun aFilteredBlockReachesTheSinkInPieces() {
        val data = code(6_000_000)
        for (filter in listOf(XzFilter.Branch(BranchArchitecture.X86), XzFilter.Delta(4))) {
            val packed = Codecs.XZ.compress(data, LzmaOptions { level = 0; filters = listOf(filter) })
            var largest = 0
            var at = 0
            Codecs.XZ.decompress(packed, ByteSink { bytes, offset, length ->
                for (i in 0 until length) if (bytes[offset + i] != data[at + i]) error("$filter differs at ${at + i}")
                at += length
                largest = maxOf(largest, length)
            }, ArchiveLimits.DEFAULT)
            assertEquals(data.size, at)
            assertTrue(largest <= 2_000_000, "$filter wrote $largest bytes at once")
        }
    }

    @Test
    fun blocksAreIndependentAndCounted() {
        val data = code(100_000)
        val one = Codecs.XZ.compress(data, LzmaOptions { level = 0 })
        val many = Codecs.XZ.compress(data, LzmaOptions { level = 0; blockSize = 10_000 })
        assertTrue(many.size > one.size, "ten blocks restart the dictionary")
        // The index lists one record per block: count them from the index's record count, the byte after its indicator.
        val backwardSize = (many[many.size - 8].toInt() and 0xFF) + 1
        val indexStart = many.size - 12 - backwardSize * 4
        assertEquals(0, many[indexStart].toInt())
        assertEquals(10, many[indexStart + 1].toInt())
    }

    @Test
    fun x86FilterHelpsCode() {
        val data = code(200_000)
        val plain = Codecs.XZ.compress(data, LzmaOptions { level = 6 }).size
        val filtered = Codecs.XZ.compress(data, LzmaOptions { level = 6; filters = listOf(XzFilter.Branch(BranchArchitecture.X86)) }).size
        assertTrue(filtered < plain, "x86 filter $filtered vs plain $plain")
    }

    @Test
    fun otherCodecsAndBadSettingsAreRejected() {
        val withFilter = LzmaOptions { filters = listOf(XzFilter.Delta(1)) }
        assertFailsWith<IllegalArgumentException> { Codecs.LZMA.compress(ByteArray(10), withFilter) }
        assertFailsWith<IllegalArgumentException> { Codecs.LZMA2.compress(ByteArray(10), withFilter) }
        assertFailsWith<IllegalArgumentException> { Codecs.LZIP.compress(ByteArray(10), LzmaOptions { blockSize = 100 }) }
        assertFailsWith<IllegalArgumentException> { XzFilter.Delta(0) }
        assertFailsWith<IllegalArgumentException> { XzFilter.Delta(257) }
        assertFailsWith<IllegalArgumentException> { XzFilter.Branch(BranchArchitecture.ARM, 2) }
        assertFailsWith<IllegalArgumentException> { LzmaOptions { filters = List(4) { XzFilter.Delta(1) } } }
        assertFailsWith<IllegalArgumentException> { LzmaOptions { blockSize = -1 } }
    }

    /** Text interleaved with x86-like calls (E8 and a little-endian target) to nearby functions. */
    private fun code(n: Int): ByteArray {
        var x = 1234567
        val out = ByteArray(n)
        var i = 0
        while (i < n) {
            x = x * 1103515245 + 12345
            if ((x ushr 16) % 3 == 0 && i + 5 <= n) {
                val target = 4096 * ((x ushr 20) and 15) - i
                out[i] = 0xE8.toByte()
                for (k in 0 until 4) out[i + 1 + k] = (target ushr (8 * k)).toByte()
                i += 5
            } else {
                out[i++] = (0x40 + ((x ushr 24) and 31)).toByte()
            }
        }
        return out
    }

    /** 16-bit little-endian samples of a slow wave. */
    private fun samples(n: Int): ByteArray = ByteArray(n) { i -> if (i % 2 == 0) ((i / 2) % 200).toByte() else 0 }
}
