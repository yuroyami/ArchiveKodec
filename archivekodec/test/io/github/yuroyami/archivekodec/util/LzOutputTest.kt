package io.github.yuroyami.archivekodec.util

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LzOutputTest {
    @Test
    fun theDictionaryStartDoesNotWrapAfterTwoGiB() {
        val out = LzOutput(ArchiveLimits.UNBOUNDED, Int.MAX_VALUE, sink = ByteSink { _, _, _ -> }, window = 4096)
        val chunk = ByteArray(1 shl 20)
        out.put(chunk, 0, chunk.size)
        // As it stands after nearly 2 GiB of dropped output.
        out.dictionaryStart = Int.MIN_VALUE + 7
        val before = out.produced - (out.discarded + out.dictionaryStart)
        repeat(8) { out.put(chunk, 0, chunk.size) }
        assertTrue(out.dictionaryStart < 0)
        assertTrue(out.hasDistance(4000))
        // LZMA's position masks read the low 4 bits of the distance from the reset.
        val after = out.produced - (out.discarded + out.dictionaryStart)
        assertEquals(before and 15, after and 15)
    }

    @Test
    fun aLargeWindowIsNotMovedForEveryChunk() {
        val window = 16 shl 20
        val out = LzOutput(ArchiveLimits.UNBOUNDED, Int.MAX_VALUE, sink = ByteSink { _, _, _ -> }, window = window)
        val chunk = ByteArray(1 shl 16)
        var slides = 0
        var last = 0L
        repeat(3 * window / chunk.size) {
            out.put(chunk, 0, chunk.size)
            if (out.discarded != last) { slides++; last = out.discarded }
        }
        assertTrue(slides <= 5, "$slides slides")
        assertTrue(out.bytes.size <= window + window / 2)
    }
}
