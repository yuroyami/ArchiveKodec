package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.codec.ByteSink
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A member of 100 bytes must not cost the buffers of a large one: archives hold thousands of them. */
class SmallMemberAllocationTest {
    @Test
    fun aSmallZipMemberIsReadToASinkWithSmallBuffers() {
        val data = "a line of text that repeats, ".repeat(4).encodeToByteArray()
        val archive = ZipWriter.write(List(MEMBERS) { EntrySpec.file("$it.txt", data) })
        val reader = ZipReader(ByteArrayRandomAccessSource(archive))
        val entries = reader.entries()
        val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
        var bytes = 0L
        val sink = ByteSink { _, _, length -> bytes += length }
        reader.read(entries[0], sink)
        val thread = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(thread)
        for (entry in entries) reader.read(entry, sink)
        val each = (threads.getThreadAllocatedBytes(thread) - before) / MEMBERS
        assertEquals(data.size * (MEMBERS + 1L), bytes)
        // It was 1,184,096 bytes when both buffers started at their full size.
        assertTrue(each < 64 * 1024, "a member of ${data.size} bytes allocates $each bytes")
    }

    private companion object {
        const val MEMBERS = 500
    }
}
