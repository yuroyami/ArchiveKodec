package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.zip.ZipEditor
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * ZipEditor's appends, deletes and compactions of archives that Info-ZIP `zip`, 7-Zip and
 * `java.util.zip` wrote, checked by `unzip -t`, `zipinfo`, `7z t` and `java.util.zip.ZipFile`.
 * Tool rows are skipped when the tool is missing.
 */
class ZipEditorInteropTest {
    private val random = Random(12)
    private val files = linkedMapOf(
        "text.txt" to "in place, ".repeat(20_000).encodeToByteArray(),
        "noise.bin" to ByteArray(70_000).also { random.nextBytes(it) },
        "empty" to ByteArray(0),
        "sub/mixed.bin" to ByteArray(40_000) { i -> if (i % 3 == 0) random.nextInt().toByte() else (i / 50).toByte() },
    )
    private val added = "appended, ".repeat(5_000).encodeToByteArray()

    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private fun run(dir: File, vararg command: String): Pair<Int, String> {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        return process.waitFor() to log
    }

    /** The archives to edit: each tool's own, from the same files. */
    private fun sources(dir: File): List<Pair<String, ByteArray>> {
        val tree = File(dir, "tree").apply { mkdirs() }
        for ((name, data) in files) File(tree, name).apply { parentFile.mkdirs() }.writeBytes(data)
        val out = mutableListOf<Pair<String, ByteArray>>()
        val jdk = ByteArrayOutputStream()
        ZipOutputStream(jdk).use { zip ->
            zip.setComment("jdk comment")
            for ((name, data) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        out += "java.util.zip" to jdk.toByteArray()
        val rows = listOf(
            Triple("zip", "zip files", listOf("sh", "-c", "zip -q -X -r ../out.zip text.txt noise.bin empty sub")),
            // From a pipe, zip writes data descriptors; -fz writes ZIP64 extra fields and end records.
            Triple("zip", "zip pipe", listOf("sh", "-c", "zip -q -X -r - text.txt noise.bin empty sub | cat > ../out.zip")),
            Triple("zip", "zip zip64", listOf("sh", "-c", "zip -q -X -fz -r ../out.zip text.txt noise.bin empty sub")),
            Triple("zip", "zip encrypted", listOf("sh", "-c", "zip -q -X -P pw -r ../out.zip text.txt noise.bin empty sub")),
            Triple("7z", "7z", listOf("7z", "a", "-tzip", "../out.zip", "text.txt", "noise.bin", "empty", "sub")),
            Triple("7z", "7z aes", listOf("7z", "a", "-tzip", "-ppw", "-mem=AES256", "../out.zip", "text.txt", "noise.bin", "empty", "sub")),
        )
        for ((tool, label, command) in rows) {
            if (!onPath(tool)) { println("Skipped $label: no $tool"); continue }
            File(dir, "out.zip").delete()
            val (status, log) = run(tree, *command.toTypedArray())
            check(status == 0) { "$label: $log" }
            out += label to File(dir, "out.zip").readBytes()
        }
        return out
    }

    /** Check [archive] with every tool present; return what failed. */
    private fun check(dir: File, label: String, archive: ByteArray, names: List<String>, encrypted: Boolean): List<String> {
        val failures = mutableListOf<String>()
        val file = File(dir, "edited.zip").apply { writeBytes(archive) }
        val password = if (encrypted) arrayOf("-P", "pw") else emptyArray()
        // unzip 6.0 has no WinZip AES: a known gap of the tool, as in DifferentialTest.
        if (onPath("unzip") && "aes" !in label) {
            val (status, log) = run(dir, "unzip", *password, "-t", file.path)
            if (status != 0) failures += "$label: unzip -t: $log"
        }
        if (onPath("zipinfo")) {
            val (status, log) = run(dir, "zipinfo", "-1", file.path)
            if (status != 0 || log.lines().filter { it.isNotBlank() } != names) failures += "$label: zipinfo: $log"
        }
        if (onPath("7z")) {
            val (status, log) = run(dir, "7z", "t", if (encrypted) "-ppw" else "-p", file.path)
            if (status != 0) failures += "$label: 7z t: $log"
        }
        // java.util.zip refuses encrypted entries outright.
        if (!encrypted) ZipFile(file).use { jdk ->
            val listed = jdk.entries().toList().map { it.name }
            if (listed != names) failures += "$label: java.util.zip lists $listed"
            for (entry in jdk.entries()) {
                val want = files[entry.name] ?: if (entry.name == "added.txt") added else continue
                if (!jdk.getInputStream(entry).readBytes().contentEquals(want)) failures += "$label: java.util.zip reads ${entry.name} wrong"
            }
        }
        return failures
    }

    private fun names(archive: ByteArray): List<String> = ZipReader(ByteArrayRandomAccessSource(archive), Codecs.REGISTRY).use { r -> r.entries().map { it.name } }

    @Test
    @Feature("zip", "append")
    @Feature("zip", "delete")
    fun referenceToolsReadEditedArchives() {
        val dir = Files.createTempDirectory("archivekodec-zipedit").toFile()
        val failures = mutableListOf<String>()
        try {
            for ((label, archive) in sources(dir)) {
                val encrypted = "encrypted" in label || "aes" in label
                val before = names(archive)
                val appended = ZipEditor.append(archive, listOf(
                    EntrySpec.file("added.txt", added) { lastModified = ArchiveTime(1_700_000_000) },
                    EntrySpec("streamed.bin") { data(ByteSource.of(files.getValue("noise.bin")), 70_000); method = CodecId.STORE },
                ))
                assertEquals(before + listOf("added.txt", "streamed.bin"), names(appended), label)
                failures += check(dir, "$label + append", appended, before + listOf("added.txt", "streamed.bin"), encrypted)
                val removed = listOf("noise.bin", "added.txt")
                val kept = before + listOf("streamed.bin") - removed.toSet()
                failures += check(dir, "$label - delete", ZipEditor.delete(appended, removed), kept, encrypted)
                val compacted = ZipEditor.delete(appended, removed, compact = true)
                failures += check(dir, "$label - compact", compacted, kept, encrypted)
                if (compacted.size >= appended.size - files.getValue("noise.bin").size / 2) failures += "$label: compaction kept ${compacted.size} of ${appended.size} bytes"
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
        assertEquals(emptyList(), failures)
    }
}
