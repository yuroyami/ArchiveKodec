package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.sinkAt
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FileRandomAccessSinkTest {
    @Test
    fun aFileSinkPatchesExtendsAndKeepsOrTruncates() {
        val file = File.createTempFile("archivekodec-sink", ".bin")
        try {
            file.writeBytes(ByteArray(100) { 5 })
            FileRandomAccessSink(file.path).use { sink ->
                assertEquals(0, sink.size)
                sink.sinkAt(4).write("data".encodeToByteArray(), 0, 4)
                sink.write(0, byteArrayOf(1, 2, 3, 4))
                assertEquals(8, sink.size)
            }
            assertContentEquals(byteArrayOf(1, 2, 3, 4) + "data".encodeToByteArray(), file.readBytes())
            FileRandomAccessSink(file.path, truncate = false).use { sink ->
                assertEquals(8, sink.size)
                sink.write(10, byteArrayOf(9))
                assertEquals(11, sink.size)
            }
            assertContentEquals(byteArrayOf(1, 2, 3, 4) + "data".encodeToByteArray() + byteArrayOf(0, 0, 9), file.readBytes())
            val closed = FileRandomAccessSink(file.path)
            closed.close()
            closed.close()
            assertFailsWith<ArchiveClosedException> { closed.write(0, byteArrayOf(1)) }
        } finally {
            file.delete()
        }
        assertFailsWith<ArchiveIOException> { FileRandomAccessSink(File(file.parentFile, "missing-dir/x.bin").path) }
    }

    private inline fun <T> FileRandomAccessSink.use(block: (FileRandomAccessSink) -> T): T = try { block(this) } finally { close() }
}
