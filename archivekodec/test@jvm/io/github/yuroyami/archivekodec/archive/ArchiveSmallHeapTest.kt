package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.ar.ArStreamWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamWriter
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.fail

/**
 * Stage 2's acceptance check for readers (design/stage-2-bounded-memory.md, step 7), run with
 * ARCHIVEKODEC_SMALL_HEAP=1 (ARCHIVEKODEC_SMALL_HEAP_ONLY=row,row for some): each row builds an
 * archive holding one [SIZE]-byte entry, with this library's streaming writer or a reference
 * tool, and a child JVM with a [HEAP_MIB] MiB heap reads the entry into a CRC-32 sink through a
 * file-backed source. Rows in [KNOWN] are gaps with their reason: they must still fail. A row
 * whose tool is missing is skipped, unless ARCHIVEKODEC_SMALL_HEAP_TOOLS=1 says it must be there.
 */
class ArchiveSmallHeapTest {
    private class Row(val name: String, val tool: String?, val build: (input: File, dir: File) -> File)

    private fun writer(name: String, write: (ByteSink, ByteSource) -> Unit) = Row(name, null) { input, dir ->
        val out = File(dir, "$name.archive")
        FileOutputStream(out).buffered(1 shl 16).use { stream ->
            FileInputStream(input).buffered(1 shl 16).use { data ->
                write(ByteSink { b, o, n -> stream.write(b, o, n) }, ByteSource { b, o, n -> data.read(b, o, n) })
            }
        }
        out
    }

    /** Run [command] in a work directory whose `d/` holds the input as `big.bin`, and return [output] there. */
    private fun tool(name: String, output: String, vararg command: String) = Row(name, command[0]) { input, dir ->
        val work = File(dir, name).apply { deleteRecursively(); mkdirs() }
        val folder = File(work, "d").apply { mkdirs() }
        input.copyTo(File(folder, ENTRY))
        try {
            val process = ProcessBuilder(*command).directory(work).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "${command.joinToString(" ")} failed: ${log.takeLast(400)}" }
        } finally {
            folder.deleteRecursively()
        }
        File(work, output)
    }

    private val rows = listOf(
        writer("tar") { sink, data -> TarStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        writer("ar") { sink, data -> ArStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        writer("cpio") { sink, data -> CpioStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        writer("zip-deflate") { sink, data -> ZipStreamWriter(sink).apply { putFile(ENTRY, data); finish() } },
        writer("zip-store") { sink, data -> ZipStreamWriter(sink).apply { putFile(ENTRY, data, ZipMethod.STORED); finish() } },
        tool("zip-bzip2", "a.zip", "7z", "a", "-tzip", "-mm=BZip2", "a.zip", "d/$ENTRY"),
        tool("zip-lzma", "a.zip", "7z", "a", "-tzip", "-mm=LZMA", "-md=4m", "a.zip", "d/$ENTRY"),
        tool("zip-ppmd", "a.zip", "7z", "a", "-tzip", "-mm=PPMd", "-mmem=16m", "a.zip", "d/$ENTRY"),
        tool("zip-zipcrypto", "a.zip", "7z", "a", "-tzip", "-mem=ZipCrypto", "-p$PASSWORD", "a.zip", "d/$ENTRY"),
        tool("zip-aes", "a.zip", "7z", "a", "-tzip", "-mem=AES256", "-p$PASSWORD", "a.zip", "d/$ENTRY"),
        tool("7z-copy", "a.7z", "7z", "a", "-t7z", "-m0=Copy", "a.7z", "d/$ENTRY"),
        tool("7z-lzma2", "a.7z", "7z", "a", "-t7z", "-m0=LZMA2:d=4m", "-ms=off", "a.7z", "d/$ENTRY"),
        tool("iso", "a.iso", "xorriso", "-as", "mkisofs", "-quiet", "-o", "a.iso", "d"),
        tool("squashfs-gzip", "a.sqfs", "mksquashfs", "d", "a.sqfs", "-comp", "gzip", "-noappend", "-quiet"),
        tool("squashfs-xz", "a.sqfs", "mksquashfs", "d", "a.sqfs", "-comp", "xz", "-noappend", "-quiet"),
        tool("squashfs-zstd", "a.sqfs", "mksquashfs", "d", "a.sqfs", "-comp", "zstd", "-noappend", "-quiet"),
        tool("wim-xpress", "a.wim", "wimcapture", "d", "a.wim", "--compress=xpress"),
        tool("wim-lzx", "a.wim", "wimcapture", "d", "a.wim", "--compress=lzx"),
        tool("wim-lzms", "a.wim", "wimcapture", "d", "a.wim", "--compress=lzms"),
        tool("cab-mszip", "a.cab", "gcab", "-c", "-z", "--nopath", "a.cab", "d/$ENTRY"),
    )

    @Test
    fun everyReaderReadsAnEntryLargerThanTheHeap() {
        if (System.getenv("ARCHIVEKODEC_SMALL_HEAP") != "1") return
        val only = System.getenv("ARCHIVEKODEC_SMALL_HEAP_ONLY")?.split(',')?.toSet()
        val toolsRequired = System.getenv("ARCHIVEKODEC_SMALL_HEAP_TOOLS") == "1"
        val dir = kotlin.io.path.createTempDirectory("archivekodec-archive-heap").toFile()
        val failures = mutableListOf<String>()
        try {
            val input = File(dir, ENTRY)
            val expected = generate(input)
            for (row in rows) {
                if (only != null && row.name !in only) continue
                if (row.tool != null && !onPath(row.tool)) {
                    if (toolsRequired) failures += "${row.name}: ${row.tool} is not installed" else println("Skipped ${row.name}: no ${row.tool}")
                    continue
                }
                val archive = runCatching { row.build(input, dir) }.getOrElse {
                    failures += "${row.name}: the archive could not be built: ${it.message}"
                    continue
                }
                val result = runCatching { child(archive).also { check(it == expected) { "read CRC $it, expected $expected" } } }
                archive.delete()
                val known = KNOWN[row.name]
                when {
                    result.isSuccess && known != null -> failures += "${row.name}: streams now; remove its known gap ($known)"
                    result.isFailure && known == null -> failures += "${row.name}: ${result.exceptionOrNull()?.message}"
                    result.isFailure -> println("Known gap, ${row.name}: $known")
                    else -> println("${row.name} reads ${SIZE shr 20} MiB in a $HEAP_MIB MiB heap")
                }
            }
        } finally {
            dir.deleteRecursively()
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private fun child(archive: File): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-Xmx${HEAP_MIB}m", "-cp", System.getProperty("java.class.path"),
            ArchiveSmallHeapMain::class.java.name, archive.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("Picked up") }
        val status = process.waitFor()
        check(status == 0) { "exited with $status: ${output.take(2).joinToString(" | ")}" }
        return output.last()
    }

    /** Write [SIZE] bytes of words, with a stretch of noise every 4 MiB, and return their CRC-32. */
    private fun generate(file: File): String {
        val crc = CRC32()
        val chunk = ByteArray(1 shl 16)
        var state = 0x2545F491
        val words = "the of and to in archive stream window block match literal entry header ".split(' ')
        var word = ""
        var at = 0
        var written = 0L
        FileOutputStream(file).use { out ->
            while (written < SIZE) {
                for (i in chunk.indices) {
                    state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
                    if ((written + i) % (4L shl 20) < 65_536) { chunk[i] = state.toByte(); continue }
                    if (at >= word.length) {
                        word = words[(state ushr 1) % words.size] + if (state and 7 == 0) "\n" else " "
                        at = 0
                    }
                    chunk[i] = word[at++].code.toByte()
                }
                out.write(chunk)
                crc.update(chunk)
                written += chunk.size
            }
        }
        return crc.value.toString(16)
    }

    companion object {
        const val SIZE: Long = 128L shl 20
        const val HEAP_MIB = 40
        const val ENTRY = "big.bin"
        const val PASSWORD = "small-heap"

        /** Stage 2's work list for readers. */
        val KNOWN: Map<String, String> = mapOf(
            "tar" to "reads the member whole",
            "ar" to "reads the member whole",
            "cpio" to "reads the member whole",
            "iso" to "reads the extents whole",
            "zip-lzma" to "the LZMA method binding decodes in memory",
            "zip-ppmd" to "the PPMd method binding decodes in memory",
            "zip-zipcrypto" to "decrypts the member whole",
            "zip-aes" to "decrypts the member whole",
            "7z-copy" to "reads the folder whole",
            "7z-lzma2" to "decodes the folder whole",
            "squashfs-gzip" to "decodes the file whole",
            "squashfs-xz" to "decodes the file whole",
            "squashfs-zstd" to "decodes the file whole",
            "wim-xpress" to "decodes the resource whole",
            "wim-lzx" to "decodes the resource whole",
            "wim-lzms" to "LZMS is not implemented, which is not Stage 2 work",
            "cab-mszip" to "decodes the folder whole",
        )
    }
}

/** Runs in the child JVM: open the archive from a file, read the big entry into a CRC-32, print it. */
object ArchiveSmallHeapMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val file = RandomAccessFile(args[0], "r")
        val source = object : RandomAccessSource {
            override val size: Long = file.length()
            override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
                file.seek(offset)
                return file.read(into, intoOffset, length)
            }
            override fun close() = file.close()
        }
        val limits = ArchiveLimits { maxDecoderMemory = 16L shl 20 }
        val options = ArchiveOpenOptions {
            this.limits = limits
            password = ArchivePasswordProvider { ArchiveSmallHeapTest.PASSWORD.toCharArray() }
        }
        val reader = ArchiveKodec.open(source, null, options)
        val entry = reader.entries().first { !it.isDirectory && it.name.endsWith(ArchiveSmallHeapTest.ENTRY) }
        val crc = CRC32()
        val count = reader.read(entry, ByteSink { b, o, n -> crc.update(b, o, n) }, limits)
        check(count == ArchiveSmallHeapTest.SIZE) { "read $count bytes" }
        reader.close()
        println(crc.value.toString(16))
    }
}
