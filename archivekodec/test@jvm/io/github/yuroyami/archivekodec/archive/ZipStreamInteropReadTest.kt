package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamReader
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

/**
 * Stage 2 step 11: the ZIP sequential profile reads archives that other writers produce, as
 * [ZipReader] reads them: `java.util.zip` (descriptors, and stored entries with sizes),
 * Info-ZIP `zip` from a pipe (descriptors) and from files, and 7-Zip's bzip2, LZMA and
 * Deflate64. Tool rows are skipped when the tool is missing.
 */
class ZipStreamInteropReadTest {
    private val random = Random(31)
    private val files = linkedMapOf(
        "text.txt" to "forward only, ".repeat(20_000).encodeToByteArray(),
        "noise.bin" to ByteArray(150_000).also { random.nextBytes(it) },
        "empty" to ByteArray(0),
        "sub/mixed.bin" to ByteArray(90_000) { i -> if (i % 3 == 0) random.nextInt().toByte() else (i / 50).toByte() },
    )

    private fun compare(archive: ByteArray, label: String, step: Int = 3000) {
        val want = ZipReader(ByteArrayRandomAccessSource(archive), Codecs.REGISTRY).use { r ->
            r.entries().filter { !it.isDirectory }.map { it.name to r.read(it) }
        }
        var at = 0
        val source = ByteSource { into, offset, length ->
            if (at == archive.size) -1 else minOf(length, step, archive.size - at).also { archive.copyInto(into, offset, at, at + it); at += it }
        }
        val reader = ZipStreamReader(source, codecs = Codecs.REGISTRY)
        val got = mutableListOf<Pair<String, ByteArray>>()
        while (true) {
            val entry = reader.next() ?: break
            if (entry.isDirectory) continue
            val out = ByteArrayOutputStream()
            reader.read(ByteSink { b, o, n -> out.write(b, o, n) })
            got += entry.name to out.toByteArray()
        }
        assertEquals(want.map { it.first }, got.map { it.first }, label)
        for ((w, g) in want.zip(got)) assertContentEquals(w.second, g.second, "$label: ${w.first}")
    }

    @Test
    fun javaUtilZipBothWays() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in files) {
                // Deflated entries get descriptors; stored ones need their sizes up front.
                val stored = name == "noise.bin"
                zip.putNextEntry(ZipEntry(name).apply {
                    if (stored) {
                        method = ZipEntry.STORED; size = data.size.toLong(); compressedSize = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    }
                })
                zip.write(data)
                zip.closeEntry()
            }
        }
        compare(out.toByteArray(), "java.util.zip")
    }

    @Test
    fun referenceTools() {
        val dir = Files.createTempDirectory("archivekodec-zipstream").toFile()
        val failures = mutableListOf<String>()
        try {
            val tree = File(dir, "tree").apply { mkdirs() }
            for ((name, data) in files) File(tree, name).apply { parentFile.mkdirs() }.writeBytes(data)
            val rows = listOf(
                Triple("zip", "zip files", listOf("sh", "-c", "zip -q -r ../out.zip .")),
                // From a pipe, zip cannot seek back, so it writes descriptors.
                Triple("zip", "zip pipe", listOf("sh", "-c", "zip -q -r - . | cat > ../out.zip")),
                Triple("zip", "zip pipe stored", listOf("sh", "-c", "zip -q -0 -r - . | cat > ../out.zip")),
                Triple("7z", "7z bzip2", listOf("7z", "a", "-tzip", "-mm=BZip2", "../out.zip", ".")),
                Triple("7z", "7z lzma", listOf("7z", "a", "-tzip", "-mm=LZMA", "../out.zip", ".")),
                Triple("7z", "7z deflate64", listOf("7z", "a", "-tzip", "-mm=Deflate64", "../out.zip", ".")),
            )
            for ((tool, label, command) in rows) {
                if (!onPath(tool)) { println("Skipped $label: no $tool"); continue }
                File(dir, "out.zip").delete()
                val process = ProcessBuilder(command).directory(tree).redirectErrorStream(true).start()
                val log = process.inputStream.readBytes().decodeToString()
                if (process.waitFor() != 0) { failures += "$label: $log"; continue }
                val archive = File(dir, "out.zip").readBytes()
                runCatching {
                    // Info-ZIP's piped stored entries carry signed descriptors; others are plain.
                    compare(archive, label)
                }.onFailure { failures += "$label: $it" }
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun aMethodTheRegistryLacksIsRefused() {
        if (!onPath("7z")) return
        val dir = Files.createTempDirectory("archivekodec-zipstream").toFile()
        try {
            File(dir, "a.txt").writeText("x".repeat(1000))
            val process = ProcessBuilder("7z", "a", "-tzip", "-mm=BZip2", "out.zip", "a.txt").directory(dir).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            check(process.waitFor() == 0)
            val reader = ZipStreamReader(ByteSource.of(File(dir, "out.zip").readBytes()))
            reader.next()
            assertFailsWith<ArchiveUnsupportedException> { reader.read(ByteSink { _, _, _ -> }) }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }
}
