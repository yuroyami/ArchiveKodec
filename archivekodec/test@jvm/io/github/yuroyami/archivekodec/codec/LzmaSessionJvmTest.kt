package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** The streaming `.lzma` encoder slides its window many times and stays a standard stream (#154, Stage 2). */
class LzmaSessionJvmTest {
    private fun input(): ByteArray {
        // 24 MiB: noise blocks that recur at distances up to just under the 4 MiB dictionary,
        // so matches cross every slide of the window.
        var x = 99
        val block = ByteArray(1 shl 20) { x = x * 1103515245 + 12345; (x ushr 16).toByte() }
        val out = ByteArrayOutputStream()
        for (i in 0 until 24) {
            val copy = block.copyOf()
            copy[i] = i.toByte()
            out.write(copy, 0, if (i % 3 == 2) copy.size - 4097 else copy.size)
        }
        return out.toByteArray()
    }

    @Test
    fun aLongStreamRoundTripsThroughTheSlidingWindow() {
        val data = input()
        val sink = ByteArrayOutputStream()
        val session = Codecs.LZMA.encoder(ByteSink { b, o, n -> sink.write(b, o, n) })
        var at = 0
        while (at < data.size) {
            val n = minOf(100_003, data.size - at)
            session.write(data, at, n)
            at += n
        }
        session.finish()
        val stream = sink.toByteArray()
        // The repeats compress: each recurring megabyte costs far less than its size.
        assertTrue(stream.size < data.size / 4, "${stream.size} of ${data.size}")
        val out = ByteArrayOutputStream()
        Codecs.LZMA.decompress(ByteSource.of(stream), ByteSink { b, o, n -> out.write(b, o, n) }, ArchiveLimits.UNBOUNDED)
        assertContentEquals(data, out.toByteArray())

        val xz = listOf("/usr/bin/xz", "/bin/xz").map(::File).firstOrNull { it.canExecute() } ?: return
        val process = ProcessBuilder(xz.path, "--format=lzma", "-dc").redirectErrorStream(false).start()
        val writer = Thread { process.outputStream.use { it.write(stream) } }.apply { start() }
        val decoded = process.inputStream.readBytes()
        writer.join()
        assertTrue(process.waitFor() == 0, "xz refused the stream")
        assertContentEquals(data, decoded, "xz")
    }
}
