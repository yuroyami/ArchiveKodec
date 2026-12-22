package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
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
 * Stage 2 step 7: a reader that streams an entry to a sink must write exactly what [ArchiveReader.read]
 * returns. Each row archives a small tree with a reference tool (skipped when the tool is missing)
 * and compares the two reads for every entry. The tree has an empty file, a file larger than the
 * 1 MiB pieces readers copy in, a file with holes for GNU tar's sparse members, links and a folder.
 */
class SinkReadParityTest {
    private class Row(val name: String, val output: String, vararg val command: String)

    private val rows = listOf(
        Row("tar-gnu-sparse", "a.tar", "tar", "--format=gnu", "--sparse", "-cf", "a.tar", "d"),
        Row("tar-pax-sparse", "a.tar", "tar", "--format=pax", "--sparse", "-cf", "a.tar", "d"),
        Row("tar-ustar", "a.tar", "tar", "--format=ustar", "-cf", "a.tar", "d"),
        Row("cpio-crc", "a.cpio", "sh", "-c", "find d | cpio -o -H crc > a.cpio 2>/dev/null"),
        Row("cpio-newc", "a.cpio", "sh", "-c", "find d | cpio -o -H newc > a.cpio 2>/dev/null"),
        Row("cpio-odc", "a.cpio", "sh", "-c", "find d | cpio -o -H odc > a.cpio 2>/dev/null"),
        Row("ar", "a.a", "sh", "-c", "ar rc a.a d/big.bin d/small.txt d/empty"),
        Row("iso-rock-ridge", "a.iso", "xorriso", "-as", "mkisofs", "-quiet", "-R", "-J", "-o", "a.iso", "d"),
        Row("zip-lzma", "a.zip", "7z", "a", "-tzip", "-mm=LZMA", "a.zip", "d"),
        Row("zip-aes", "a.zip", "7z", "a", "-tzip", "-mem=AES256", "-p$PASSWORD", "a.zip", "d"),
        Row("zip-zipcrypto", "a.zip", "7z", "a", "-tzip", "-mem=ZipCrypto", "-p$PASSWORD", "a.zip", "d"),
        Row("7z-solid", "a.7z", "7z", "a", "-t7z", "-ms=on", "a.7z", "d"),
        Row("7z-not-solid", "a.7z", "7z", "a", "-t7z", "-ms=off", "a.7z", "d"),
        Row("7z-aes", "a.7z", "7z", "a", "-t7z", "-ms=off", "-p$PASSWORD", "a.7z", "d"),
        Row("7z-lzma", "a.7z", "7z", "a", "-t7z", "-ms=off", "-m0=LZMA", "a.7z", "d"),
        Row("7z-copy", "a.7z", "7z", "a", "-t7z", "-ms=off", "-m0=Copy", "a.7z", "d"),
        Row("7z-bcj", "a.7z", "7z", "a", "-t7z", "-ms=off", "-mf=BCJ", "a.7z", "d"),
        Row("squashfs-gzip", "a.sqfs", "mksquashfs", "d", "a.sqfs", "-comp", "gzip", "-noappend", "-quiet", "-b", "131072"),
        Row("squashfs-xz", "a.sqfs", "mksquashfs", "d", "a.sqfs", "-comp", "xz", "-noappend", "-quiet"),
        Row("wim-xpress", "a.wim", "wimcapture", "d", "a.wim", "--compress=xpress"),
        Row("wim-lzx", "a.wim", "wimcapture", "d", "a.wim", "--compress=lzx"),
        Row("cab-mszip", "a.cab", "gcab", "-c", "-z", "--nopath", "a.cab", "d/big.bin", "d/small.txt", "d/empty"),
    )

    @Test
    fun aReadToASinkWritesWhatAReadReturns() {
        val dir = Files.createTempDirectory("archivekodec-parity").toFile()
        val failures = mutableListOf<String>()
        try {
            val tree = File(dir, "d").apply { mkdirs() }
            build(tree)
            for (row in rows) {
                if (!onPath(row.command[0]) || (row.command[0] == "sh" && !onPath(row.command[2].substringAfter("| ").substringBefore(' ')))) continue
                val archive = runCatching { run(dir, row) }.getOrElse { println("Skipped ${row.name}: ${it.message}"); continue }
                runCatching { compare(archive.readBytes()) }.onFailure { failures += "${row.name}: $it" }
                if (row.name.endsWith("aes") || row.name.endsWith("zipcrypto")) {
                    runCatching { compare(archive.readBytes(), "wrong", 0) }.onFailure { failures += "${row.name}, wrong password: $it" }
                }
                archive.delete()
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    /** A CAB folder above 8 MiB streams to a sink; files that start inside it read their range only. */
    @Test
    fun aLargeCabinetFolderStreamsEachFile() {
        if (!onPath("gcab")) return
        val dir = Files.createTempDirectory("archivekodec-parity").toFile()
        try {
            val tree = File(dir, "d").apply { mkdirs() }
            val random = Random(8)
            for (name in listOf("one.bin", "two.bin", "three.bin")) {
                File(tree, name).writeBytes(ByteArray(4 * (1 shl 20) + random.nextInt(50_000)) { i -> if (i % 5 == 0) random.nextInt().toByte() else (i / 300).toByte() })
            }
            File(tree, "tail.txt").writeText("tail\n".repeat(100))
            for (compress in listOf(true, false)) {
                val command = listOfNotNull("gcab", "-c", if (compress) "-z" else null, "--nopath", "a.cab", "d/one.bin", "d/two.bin", "d/three.bin", "d/tail.txt")
                compare(run(dir, Row("cab", "a.cab", *command.toTypedArray())).readBytes())
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    /**
     * A CAB LZX folder above 8 MiB streams: a file read alone writes what the whole route gives,
     * readEach decodes the folder once, and cabextract, when installed, agrees on every byte.
     */
    @Test
    fun aLargeLzxFolderStreams() {
        val files = listOf("one.txt" to LzxCabinet.sample(3_000_000, 7), "two.txt" to LzxCabinet.sample(6_500_003, 8), "three.txt" to LzxCabinet.sample(40_000, 9))
        val bytes = LzxCabinet.build(files, windowBits = 17)
        val reader = ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)) as io.github.yuroyami.archivekodec.archive.cab.CabReader
        reader.use { cab ->
            val entries = cab.entries()
            for ((k, file) in files.withIndex()) {
                val out = ByteArrayOutputStream()
                assertEquals(file.second.size.toLong(), cab.read(entries[k], ByteSink { b, o, n -> out.write(b, o, n) }))
                assertContentEquals(file.second, out.toByteArray(), file.first)
            }
            assertEquals(3, cab.folderDecodes)
            val got = HashMap<String, ByteArrayOutputStream>()
            val order = ArrayList<String>()
            cab.readEach(entries.reversed(), ArchiveLimits.DEFAULT, object : EntrySinks {
                override fun open(entry: ArchiveEntry) = ByteArrayOutputStream().also { got[entry.name] = it }.let { out -> ByteSink { b, o, n -> out.write(b, o, n) } }
                override fun done(entry: ArchiveEntry, written: Long) { order += entry.name }
            })
            assertEquals(4, cab.folderDecodes)
            assertEquals(files.map { it.first }, order)
            for ((name, data) in files) assertContentEquals(data, got.getValue(name).toByteArray(), name)
        }
        if (!onPath("cabextract")) return println("Skipped the cabextract check: not installed")
        val dir = Files.createTempDirectory("archivekodec-lzx").toFile()
        try {
            File(dir, "a.cab").writeBytes(bytes)
            val process = ProcessBuilder("cabextract", "-q", "-d", "out", "a.cab").directory(dir).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), log)
            for ((name, data) in files) assertContentEquals(data, File(dir, "out/$name").readBytes(), "cabextract: $name")
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    /**
     * The test RAR5 compressor writes what 7-Zip reads, filters and solid streams included, so the
     * streaming tests that use it test the format and not only this decoder's view of it.
     */
    @Test
    fun theTestRar5CompressorAgreesWith7Zip() {
        if (!onPath("7z")) return println("Skipped: no 7z")
        val text = LzxCabinet.sample(400_000, 11)
        val files = listOf(
            Triple("a.bin", text, listOf(Rar5Compressed.Filter(1_000, 30_000, 0, 2), Rar5Compressed.Filter(40_000, 50_000, 1), Rar5Compressed.Filter(300_000, 8_000, 3))),
            Triple("b.bin", text.copyOfRange(1000, 200_000), listOf(Rar5Compressed.Filter(150_000, 9_000, 2))),
        )
        for (solid in listOf(false, true)) {
            val dir = Files.createTempDirectory("archivekodec-rar5").toFile()
            try {
                File(dir, "a.rar").writeBytes(Rar5Compressed.build(files, solid = solid))
                val process = ProcessBuilder("7z", "x", "-y", "-oout", "a.rar").directory(dir).redirectErrorStream(true).start()
                val log = process.inputStream.bufferedReader().readText()
                if (log.contains("Unsupported Method")) return println("Skipped: this 7z has no RAR codec")
                assertEquals(0, process.waitFor(), log)
                for ((name, data) in files) assertContentEquals(data, File(dir, "out/$name").readBytes(), "7z: $name, solid $solid")
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }

    /** readEach decodes a solid 7z folder once for all of its files, with and without a filter. */
    @Test
    fun readEachDecodesASolidFolderOnce() {
        if (!onPath("7z")) return
        val dir = Files.createTempDirectory("archivekodec-parity").toFile()
        try {
            build(File(dir, "d").apply { mkdirs() })
            for (filter in listOf(null, "-mf=BCJ", "-mf=Delta:4")) {
                val command = listOfNotNull("7z", "a", "-t7z", "-ms=on", filter, "a.7z", "d/big.bin", "d/small.txt", "d/holes.bin", "d/sub/inner.txt")
                val bytes = run(dir, Row("7z", "a.7z", *command.toTypedArray())).readBytes()
                val wholes = ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)).let { r -> r.entries().filter { !it.isDirectory }.map { r.read(it) } }
                // A fresh reader, so no folder is cached from the whole reads.
                val reader = ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)) as io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
                val files = reader.entries().filter { !it.isDirectory }
                val got = HashMap<ArchiveEntry, ByteArrayOutputStream>()
                reader.readEach(files) { entry -> ByteArrayOutputStream().also { got[entry] = it }.let { out -> ByteSink { b, o, n -> out.write(b, o, n) } } }
                assertEquals(1, reader.folderDecodes, "folder decodes with $filter")
                for ((i, file) in files.withIndex()) assertContentEquals(wholes[i], got.getValue(file).toByteArray(), "${file.name} with $filter")
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Test
    fun aCpioSumMismatchFailsBeforeTheSinkSeesAByte() {
        if (!onPath("cpio")) return
        val dir = Files.createTempDirectory("archivekodec-parity").toFile()
        try {
            build(File(dir, "d").apply { mkdirs() })
            val bytes = run(dir, Row("cpio-crc", "a.cpio", "sh", "-c", "find d | cpio -o -H crc > a.cpio 2>/dev/null")).readBytes()
            val reader = ArchiveKodec.open(ByteArrayRandomAccessSource(bytes.copyOf()))
            val big = reader.entries().first { it.name.endsWith("big.bin") }
            bytes[(big.dataOffset + big.size / 2).toInt()] = (bytes[(big.dataOffset + big.size / 2).toInt()].toInt() xor 1).toByte()
            val damaged = ArchiveKodec.open(ByteArrayRandomAccessSource(bytes))
            val entry = damaged.entries().first { it.name.endsWith("big.bin") }
            var written = 0L
            assertFailsWith<ArchiveFormatException> { damaged.read(entry, ByteSink { _, _, n -> written += n }) }
            assertEquals(0L, written)
            assertFailsWith<ArchiveFormatException> { damaged.read(entry) }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    private fun compare(bytes: ByteArray, secret: String = PASSWORD, least: Int = 3) {
        val options = ArchiveOpenOptions { password = ArchivePasswordProvider { secret.toCharArray() } }
        val reader = ArchiveKodec.open(ByteArrayRandomAccessSource(bytes), options)
        var compared = 0
        for (entry in reader.entries()) {
            val whole = runCatching { reader.read(entry) }
            val out = ByteArrayOutputStream()
            val streamed = runCatching { reader.read(entry, ByteSink { b, o, n -> out.write(b, o, n) }) }
            if (whole.isFailure) {
                val failure = whole.exceptionOrNull()!!
                check(failure is ArchiveException) { "${entry.name}: read threw $failure" }
                check(streamed.isFailure) { "${entry.name}: read threw $failure, the sink read did not" }
                check(streamed.exceptionOrNull()!!::class == failure::class) { "${entry.name}: read threw $failure, the sink read ${streamed.exceptionOrNull()}" }
                continue
            }
            val count = streamed.getOrElse { throw AssertionError("${entry.name}: the sink read threw $it", it) }
            assertContentEquals(whole.getOrThrow(), out.toByteArray(), entry.name)
            assertEquals(whole.getOrThrow().size.toLong(), count, entry.name)
            compared++
        }
        // readEach over every entry, every other one skipped, writes what read returns, in order.
        val listing = reader.entries()
        val wholes = listing.map { runCatching { reader.read(it) }.getOrNull() }
        if (wholes.all { it != null }) {
            val got = HashMap<Int, ByteArrayOutputStream>()
            val order = ArrayList<Int>()
            reader.readEach(listing.asReversed()) { entry ->
                val slot = listing.indexOfFirst { it === entry }
                order += slot
                if (slot % 2 == 1) null else ByteArrayOutputStream().also { got[slot] = it }.let { out -> ByteSink { b, o, n -> out.write(b, o, n) } }
            }
            assertEquals(listing.indices.toList(), order, "readEach visits in archive order")
            for ((slot, out) in got) assertContentEquals(wholes[slot], out.toByteArray(), "readEach: ${listing[slot].name}")
        }
        reader.close()
        assertTrue(compared >= least, "compared $compared entries")
    }

    private fun build(tree: File) {
        val random = Random(154)
        File(tree, "big.bin").writeBytes(ByteArray(3 * (1 shl 20) + 12_345) { i -> if (i % 7 == 0) random.nextInt().toByte() else (i / 97).toByte() })
        File(tree, "small.txt").writeText("small text\n".repeat(40))
        File(tree, "empty").writeBytes(ByteArray(0))
        // Holes of 2 MiB around 70 KiB stretches of data, for the sparse TAR rows.
        java.io.RandomAccessFile(File(tree, "holes.bin"), "rw").use { file ->
            for (at in longArrayOf(2L shl 20, 5L shl 20)) {
                file.seek(at)
                file.write(ByteArray(70_000) { (it * 31 + at.toInt()).toByte() })
            }
            file.setLength(9L shl 20)
        }
        File(tree, "sub").mkdirs()
        File(tree, "sub/inner.txt").writeText("inner\n")
        runCatching {
            Files.createSymbolicLink(File(tree, "link").toPath(), File("small.txt").toPath())
            Files.createLink(File(tree, "hard.txt").toPath(), File(tree, "small.txt").toPath())
        }
    }

    private fun run(dir: File, row: Row): File {
        val out = File(dir, row.output).apply { delete() }
        val process = ProcessBuilder(*row.command).directory(dir).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0 && out.length() > 0) { "${row.command.joinToString(" ")} failed: ${log.takeLast(300)}" }
        return out
    }

    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private companion object {
        const val PASSWORD = "parity"
    }
}
