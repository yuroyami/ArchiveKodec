package io.github.yuroyami.archivekodec.util

import io.github.yuroyami.archivekodec.archive.BlockCache
import io.github.yuroyami.archivekodec.archive.ExtentIndex
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Md5
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.MsbBits
import io.github.yuroyami.archivekodec.codec.MsbPrefixTable
import io.github.yuroyami.archivekodec.codec.SourceBuffer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The helpers that several codecs and readers share. */
class SharedInternalsTest {
    private fun digest(text: String, step: Int): String {
        val bytes = text.encodeToByteArray()
        val md5 = Md5()
        for (at in bytes.indices step step) md5.update(bytes, at, minOf(step, bytes.size - at))
        return md5.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    @Test
    fun md5MatchesTheVectorsOfRfc1321() {
        for (step in listOf(1, 7, 64, 1000)) {
            assertEquals("d41d8cd98f00b204e9800998ecf8427e", digest("", step))
            assertEquals("900150983cd24fb0d6963f7d28e17f72", digest("abc", step))
            assertEquals("d174ab98d277d9f5a5611c2c9f419d9f", digest("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789", step))
            assertEquals("57edf4a22be3c955ac49da2e2107b67a", digest("1234567890".repeat(8), step))
        }
    }

    @Test
    fun anExtentIndexFindsThePieceOfEveryPosition() {
        val lengths = longArrayOf(3, 0, 5, 1L shl 33, 2)
        val index = ExtentIndex(lengths)
        assertEquals(lengths.sum(), index.total)
        assertEquals(listOf(0, 0, 0, 2, 2, 2, 2, 2, 3), (0L..8L).map(index::find))
        assertEquals(3, index.find(8 + (1L shl 33) - 1))
        assertEquals(4, index.find(8 + (1L shl 33)))
        assertEquals(-1, index.find(index.total))
        assertEquals(-1, index.find(-1))
        assertEquals(8L, index.start(3))
        assertEquals(-1, ExtentIndex(LongArray(0)).find(0))
    }

    @Test
    fun aBlockCacheKeepsTheLastUsedBlocksWithinItsBudget() {
        val cache = BlockCache<Int>(100)
        cache[1] = ByteArray(40)
        cache[2] = ByteArray(40)
        assertNotNull(cache[1])
        cache[3] = ByteArray(40) // drops 2, the one not used for longest
        assertNull(cache[2])
        assertNotNull(cache[1])
        assertNotNull(cache[3])
        cache[4] = ByteArray(500) // above the budget, but the newest is always kept
        assertNotNull(cache[4])
        assertNull(cache[1])
        cache.clear()
        assertNull(cache[4])
    }

    private fun random(size: Int) = Random(size).nextBytes(size)

    @Test
    fun msbBitsReadWhatABitByBitReaderReads() {
        val bytes = random(5000)
        fun bit(at: Int) = (bytes[at / 8].toInt() ushr (7 - at % 8)) and 1
        for (step in listOf(1, 3, 5000)) {
            var given = 0
            val bits = MsbBits(SourceBuffer(ByteSource { into, offset, length ->
                val n = minOf(length, step, bytes.size - given)
                if (n == 0) -1 else { bytes.copyInto(into, offset, given, given + n); given += n; n }
            }), "test")
            val random = Random(step)
            var at = 0
            while (bytes.size * 8 - at >= 32) {
                val n = random.nextInt(33)
                var expected = 0
                for (i in 0 until n) expected = (expected shl 1) or bit(at + i)
                assertEquals(expected, bits.read(n), "$n bits at $at, input in steps of $step")
                at += n
                assertEquals((at / 8).toLong(), bits.byteOffset)
            }
            assertTrue(bits.has(bytes.size * 8 - at))
            assertTrue(!bits.has(bytes.size * 8 - at + 1))
            repeat(bytes.size * 8 - at) { bits.bit() }
            assertFailsWith<ArchiveFormatException> { bits.bit() }
        }
    }

    @Test
    fun aPrefixTableDecodesShortAndLongCodes() {
        // Lengths 1, 2, ... 14, 15, 15: a complete code whose long half lies past the root table.
        val lengths = IntArray(16) { minOf(it + 1, 15) }
        val table = MsbPrefixTable(16, maxLength = 15, rootBits = 6)
        assertEquals(0, table.build(lengths))
        val symbols = List(3000) { Random(it).nextInt(16) }
        val text = symbols.joinToString("") { "1".repeat(minOf(it, 15)) + if (it < 15) "0" else "" }
        val packed = ByteArray((text.length + 7) / 8)
        for (i in text.indices) if (text[i] == '1') packed[i / 8] = (packed[i / 8].toInt() or (0x80 ushr (i % 8))).toByte()
        val bits = MsbBits(SourceBuffer(packed), "test")
        assertContentEquals(symbols, symbols.map { bits.decode(table) })
        assertEquals(-1, table.build(intArrayOf(1, 1, 1)), "three codes of one bit")
        assertTrue(table.build(intArrayOf(2, 2, 0)) > 0, "half a code")
    }
}
