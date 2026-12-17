package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.archive.cpio.InitramfsReader
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Stage 2 step 9: initramfs images that mix stored and compressed cpio segments, as the kernel
 * unpacks them, built with the reference tools (skipped when one is missing). Each image holds a
 * stored early archive, then compressed archives with zero padding between them; the reader must
 * list every segment and read every file as the tools archived it.
 */
class InitramfsSegmentsTest {
    /** A compressor command reading stdin, its codec, and its tool. */
    private class Compressor(val codec: CodecId, val tool: String, vararg val command: String)

    private val compressors = listOf(
        Compressor(CodecId.GZIP, "gzip", "gzip", "-9", "-n"),
        Compressor(CodecId.BZIP2, "bzip2", "bzip2", "-9"),
        Compressor(CodecId.LZMA, "lzma", "lzma", "-9"),
        Compressor(CodecId.XZ, "xz", "xz", "--check=crc32", "-9"),
        Compressor(CodecId.LZOP, "lzop", "lzop", "-9"),
        // The kernel's LZ4 images use the legacy frame.
        Compressor(CodecId.LZ4, "lz4", "lz4", "-l", "-9"),
        Compressor(CodecId.ZSTD, "zstd", "zstd", "-19"),
    )

    @Test
    fun mixedImagesListAndReadEverySegment() {
        if (!onPath("cpio")) return
        val dir = Files.createTempDirectory("archivekodec-initramfs").toFile()
        val failures = mutableListOf<String>()
        try {
            val early = File(dir, "early").apply { mkdirs() }
            File(early, "kernel/x86/microcode").mkdirs()
            File(early, "kernel/x86/microcode/GenuineIntel.bin").writeBytes(ByteArray(5000) { (it * 7).toByte() })
            val main = File(dir, "main").apply { mkdirs() }
            build(main)
            val earlyCpio = cpio(early)
            val mainCpio = cpio(main)
            val expected = files(early) + files(main)
            for (compressor in compressors) {
                if (!onPath(compressor.tool)) { println("Skipped ${compressor.codec}: no ${compressor.tool}"); continue }
                runCatching {
                    val packed = compress(mainCpio, compressor)
                    // Stored early archive, compressed main archive, 512 bytes of padding, and the main archive again.
                    val image = earlyCpio + packed + ByteArray(512) + packed
                    check(image, expected + files(main), listOf(null, compressor.codec, compressor.codec))
                }.onFailure { failures += "${compressor.codec}: $it" }
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun withoutDecodersACompressedSegmentIsRefused() {
        val packed = Codecs.GZIP.compress(cpioOf("a" to "one"))
        assertFailsWith<ArchiveUnsupportedException> {
            InitramfsReader(ByteArrayRandomAccessSource(packed)).use { it.entries() }
        }
        // With decoders it reads, and a decoded stream above the limits is refused.
        InitramfsReader(ByteArrayRandomAccessSource(packed), ArchiveNameDecoder.UTF8, ArchiveLimits.DEFAULT, Codecs.REGISTRY).use { reader ->
            assertEquals("one", reader.read(reader.entries().single()).decodeToString())
            assertEquals(CodecId.GZIP, reader.segments().single().codec)
        }
        assertFailsWith<DecompressionBombException> {
            InitramfsReader(ByteArrayRandomAccessSource(packed), ArchiveNameDecoder.UTF8,
                ArchiveLimits { maxUncompressedBytes = 100 }, Codecs.REGISTRY).use { it.entries() }
        }
    }

    private fun check(image: ByteArray, expected: List<Pair<String, ByteArray?>>, codecs: List<CodecId?>) {
        InitramfsReader(ByteArrayRandomAccessSource(image), ArchiveNameDecoder.UTF8, ArchiveLimits.DEFAULT, Codecs.REGISTRY).use { reader ->
            val segments = reader.segments()
            assertEquals(codecs, segments.map { it.codec }, "segment codecs")
            assertTrue(segments.all { it.hasTrailer })
            assertEquals(image.size.toLong(), segments.last().endOffset, "the last segment ends the image")
            val entries = reader.entries()
            assertEquals(expected.map { it.first }, entries.map { it.name })
            for ((entry, want) in entries.zip(expected)) {
                val data = want.second ?: continue
                assertContentEquals(data, reader.read(entry), entry.name)
                val out = ByteArrayOutputStream()
                assertEquals(data.size.toLong(), reader.read(entry, ByteSink { b, o, n -> out.write(b, o, n) }), entry.name)
                assertContentEquals(data, out.toByteArray(), entry.name)
            }
        }
    }

    /** The tree's records in the order `find | sort` gives them, with each regular file's data. */
    private fun files(root: File): List<Pair<String, ByteArray?>> =
        listOf("." to null) + root.walkTopDown().filter { it != root }.map { it.relativeTo(root).path }.sorted().map { path ->
            val file = File(root, path)
            path to if (Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) file.readBytes()
                else if (Files.isSymbolicLink(file.toPath())) Files.readSymbolicLink(file.toPath()).toString().toByteArray() else null
        }

    private fun build(root: File) {
        val random = Random(9)
        File(root, "bin").mkdirs()
        File(root, "bin/busybox").writeBytes(ByteArray(700_000) { i -> if (i % 5 == 0) random.nextInt().toByte() else (i / 31).toByte() })
        File(root, "etc").mkdirs()
        File(root, "etc/init").writeText("#!/bin/sh\nexec /bin/busybox sh\n")
        File(root, "empty").writeBytes(ByteArray(0))
        runCatching {
            Files.createSymbolicLink(File(root, "init").toPath(), File("etc/init").toPath())
            Files.createLink(File(root, "bin/sh").toPath(), File(root, "bin/busybox").toPath())
        }
    }

    private fun cpio(root: File): ByteArray {
        val process = ProcessBuilder("sh", "-c", "find . | LC_ALL=C sort | cpio -o -H newc 2>/dev/null").directory(root).start()
        val bytes = process.inputStream.readBytes()
        check(process.waitFor() == 0) { "cpio failed" }
        return bytes
    }

    private fun compress(data: ByteArray, compressor: Compressor): ByteArray {
        val process = ProcessBuilder(*compressor.command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val writer = Thread { process.outputStream.use { it.write(data) } }.apply { start() }
        val bytes = process.inputStream.readBytes()
        writer.join()
        check(process.waitFor() == 0) { "${compressor.tool} failed" }
        return bytes
    }

    private fun cpioOf(vararg files: Pair<String, String>): ByteArray =
        io.github.yuroyami.archivekodec.archive.cpio.CpioWriter.write(files.map { (name, text) ->
            io.github.yuroyami.archivekodec.archive.cpio.CpioWriter.FileSpec(name, text.encodeToByteArray())
        })

    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }
}
