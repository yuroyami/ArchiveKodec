package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdOptions
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdRestore
import io.github.yuroyami.archivekodec.codec.ppmd.PpmdZip
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * PPMd var.I's freeze restore method (ZIP restore method 2). 7-Zip's builds leave it out, so the
 * reference is 7-Zip 24's `Ppmd8.c`, `Ppmd8Enc.c` and `Ppmd8Dec.c` built with
 * `PPMD8_FREEZE_SUPPORT`, writing ZIP's framing as `PpmdZip.cpp` does.
 */
class PpmdFreezeTest {
    /** 200,000 bytes of word salad, whose model fills 1 MiB at order 16 and freezes. */
    private val input: ByteArray by lazy {
        val words = ("the of and to in is was that for it with as his on be at by had are but from or have an they which one " +
            "you were her all she there would their we him been has when who will more no if out so said what up its about into " +
            "than them can only other new some could time these two may then do first any my now such like our over man me even " +
            "most made after also did many before must through back years where much your way well down should because each " +
            "just those people").split(' ')
        var x = 0x2545F4914F6CDD1DL
        val out = StringBuilder()
        while (out.length < 200_000) {
            x = x * 6364136223846793005L + 1442695040888963407L
            val r = (x ushr 33).toInt()
            out.append(words[r % words.size])
            out.append(when (r ushr 24 and 15) { 0 -> ". "; 1 -> ", "; 2 -> "\n"; else -> " " })
            if (r ushr 20 and 63 == 0) out.append((r and 0xFFFF).toString(16)).append(' ')
        }
        out.toString().encodeToByteArray().copyOf(200_000)
    }

    private val freeze = PpmdOptions { order = 16; memoryMiB = 1; restore = PpmdRestore.FREEZE }

    @Feature("ppmd", "freeze-restore")
    @Test
    fun encodesAsSevenZipsFreezeBuildAndDecodesBack() {
        val stream = PpmdZip.compress(input, freeze)
        // The reference's output for the same input and settings: 46,776 bytes, CRC-32 0x015CF848.
        assertEquals(0x0F, stream[0].toInt() and 0xFF)
        assertEquals(0x20, stream[1].toInt() and 0xFF)
        assertEquals(46_776, stream.size)
        assertEquals(0x015CF848L, Crc32.of(stream))
        var freezes = 0
        assertContentEquals(input, PpmdZip.decompress(stream, ArchiveLimits.DEFAULT, input.size.toLong()) { freezes = it.freezes })
        assertEquals(1, freezes, "the model must fill and freeze")
        assertContentEquals(input, Codecs.PPMD.decompress(stream))
        val streamed = mutableListOf<ByteArray>()
        Codecs.PPMD.decompress(ByteSource.of(stream), { bytes, offset, length -> streamed += bytes.copyOfRange(offset, offset + length) }, ArchiveLimits.DEFAULT)
        assertContentEquals(input, streamed.fold(ByteArray(0)) { a, b -> a + b })
        // Freezing keeps the statistics of a stationary input; restarting forgets them.
        assertTrue(stream.size < PpmdZip.compress(input, freeze.copy { restore = PpmdRestore.RESTART }).size)
    }

    @Feature("ppmd", "freeze-restore")
    @Test
    fun everyOrderRoundTripsWhenFrozen() {
        for (order in listOf(2, 3, 6, 9, 12)) {
            val options = PpmdOptions { this.order = order; memoryMiB = 1; restore = PpmdRestore.FREEZE }
            val stream = Codecs.PPMD.compress(input, options)
            assertEquals(2, (stream[1].toInt() and 0xFF) ushr 4)
            assertContentEquals(input, Codecs.PPMD.decompress(stream), "order $order")
        }
    }

    @Test
    fun damagedFrozenStreamsFail() {
        val stream = PpmdZip.compress(input, freeze)
        for (end in listOf(2, 3, 10, stream.size / 2, stream.size - 2)) {
            assertFailsWith<ArchiveFormatException>("truncated to $end") { Codecs.PPMD.decompress(stream.copyOf(end)) }
        }
    }
}
