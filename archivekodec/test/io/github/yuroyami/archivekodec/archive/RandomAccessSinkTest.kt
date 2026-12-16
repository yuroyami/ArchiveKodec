package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RandomAccessSinkTest {
    @Test
    fun writesPatchExtendAndLeaveZerosInGaps() {
        val sink = ByteArrayRandomAccessSink()
        // A writer reserves a header, streams the data after it, then fills the header in.
        val data = sink.sinkAt(8)
        data.write("hello".encodeToByteArray(), 0, 5)
        data.write("world!".encodeToByteArray(), 1, 4)
        sink.write(0, byteArrayOf(1, 2, 3, 4))
        assertEquals(17, sink.size)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 0, 0, 0, 0) + "helloorld".encodeToByteArray(), sink.toByteArray())
        sink.write(20, byteArrayOf(9), 0, 1)
        assertEquals(21, sink.size)
        assertContentEquals(byteArrayOf(0, 0, 0, 9), sink.toByteArray().copyOfRange(17, 21))
        sink.write(2, byteArrayOf(7, 7, 7), 1, 1)
        assertEquals(7, sink.toByteArray()[2])
        assertEquals(21, sink.size)
    }

    @Test
    fun invalidWritesAndAClosedSinkFail() {
        val sink = ByteArrayRandomAccessSink(4)
        assertFailsWith<IllegalArgumentException> { sink.write(-1, byteArrayOf(1)) }
        assertFailsWith<IllegalArgumentException> { sink.write(0, byteArrayOf(1), 1, 1) }
        assertFailsWith<IllegalArgumentException> { sink.sinkAt(-2) }
        sink.close()
        assertFailsWith<ArchiveClosedException> { sink.write(0, byteArrayOf(1)) }
    }
}
