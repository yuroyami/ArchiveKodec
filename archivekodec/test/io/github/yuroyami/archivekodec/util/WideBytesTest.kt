package io.github.yuroyami.archivekodec.util

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The platform's wide reads, writes and copies against the same thing done a byte at a time (#331). */
class WideBytesTest {
    private val data = Random(331).nextBytes(64)

    @Test
    fun readsMatchTheBytes() {
        for (offset in 0..data.size - 4) {
            var expected = 0L
            for (i in 3 downTo 0) expected = expected shl 8 or (data[offset + i].toLong() and 0xFF)
            assertEquals(expected.toInt(), readI32Le(data, offset), "offset $offset")
        }
        for (offset in 0..data.size - 8) {
            var expected = 0L
            for (i in 7 downTo 0) expected = expected shl 8 or (data[offset + i].toLong() and 0xFF)
            assertEquals(expected, readI64Le(data, offset), "offset $offset")
        }
    }

    @Test
    fun writesMatchTheBytes() {
        for (value in longArrayOf(0x0123456789ABCDEFL, -2L, Long.MIN_VALUE, 0x80FF7F01L)) for (offset in 0..data.size - 8) {
            val four = data.copyOf().also { for (i in 0..3) it[offset + i] = (value ushr (8 * i)).toByte() }
            assertContentEquals(four, data.copyOf().also { writeI32Le(it, offset, value.toInt()) }, "offset $offset")
            val eight = data.copyOf().also { for (i in 0..7) it[offset + i] = (value ushr (8 * i)).toByte() }
            assertContentEquals(eight, data.copyOf().also { writeI64Le(it, offset, value) }, "offset $offset")
        }
    }

    @Test
    fun matchesCopyAsOneByteAtATime() {
        val history = 70
        for (room in intArrayOf(0, 3, 7, 15, 40)) for (distance in 1..history) for (length in 0..150) {
            val bytes = Random(distance).nextBytes(history + length + room)
            val expected = bytes.copyOf()
            for (i in history until history + length) expected[i] = expected[i - distance]
            assertEquals(history + length, copyMatch(bytes, history, distance, length))
            val end = history + length
            assertContentEquals(expected.copyOf(end), bytes.copyOf(end), "distance $distance, length $length, room $room")
            // A short copy may change 16 bytes, and a longer one nothing after its end.
            for (i in maxOf(end, history + 16) until bytes.size) assertEquals(expected[i], bytes[i])
        }
    }

}
