package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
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
 * Stage 2's acceptance check for readers, run with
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

    /** An archive [write] writes, compressed with [codec]'s streaming encoder. */
    private fun layered(name: String, codec: io.github.yuroyami.archivekodec.codec.Codec, write: (ByteSink, ByteSource) -> Unit) =
        writer(name) { sink, data ->
            val session = codec.encoder(sink)
            write(ByteSink { b, o, n -> session.write(b, o, n) }, data)
            session.finish()
        }

    /** Run [command] in a work directory whose `d/` holds the input as `big.bin`, and return [output] there. */
    private fun tool(name: String, output: String, vararg command: String) = Row(name, command[0]) { input, dir ->
        val work = File(dir, name).apply { deleteTreeNoFollow(); mkdirs() }
        val folder = File(work, "d").apply { mkdirs() }
        input.copyTo(File(folder, ENTRY))
        try {
            val process = ProcessBuilder(*command).directory(work).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "${command.joinToString(" ")} failed: ${log.takeLast(400)}" }
        } finally {
            folder.deleteTreeNoFollow()
        }
        File(work, output)
    }

    private val rows = listOf(
        writer("tar") { sink, data -> TarStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        writer("ar") { sink, data -> ArStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        writer("cpio") { sink, data -> CpioStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        // The ZIP sequential profile (stage 2 step 11): a DEFLATE entry sized by its descriptor, read forward.
        writer("zip-stream") { sink, data -> io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter(sink).apply { putFile(ENTRY, data); finish() } },
        // Through a compression layer: ArchiveKodec.open reads these forward (stage 2 step 9).
        layered("open-tar-gz", Codecs.GZIP) { sink, data -> TarStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        layered("open-tar-xz", Codecs.XZ) { sink, data -> TarStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        layered("open-tar-zst", Codecs.ZSTD) { sink, data -> TarStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        layered("open-cpio-bz2", Codecs.BZIP2) { sink, data -> CpioStreamWriter(sink).apply { putFile(ENTRY, SIZE, data); finish() } },
        writer("zip-deflate") { sink, data -> ZipStreamWriter(sink).apply { putFile(ENTRY, data); finish() } },
        writer("zip-store") { sink, data -> ZipStreamWriter(sink).apply { putFile(ENTRY, data, ZipMethod.STORED); finish() } },
        tool("zip-bzip2", "a.zip", "7z", "a", "-tzip", "-mm=BZip2", "a.zip", "d/$ENTRY"),
        tool("zip-lzma", "a.zip", "7z", "a", "-tzip", "-mm=LZMA", "-md=4m", "a.zip", "d/$ENTRY"),
        tool("zip-ppmd", "a.zip", "7z", "a", "-tzip", "-mm=PPMd", "-mmem=16m", "a.zip", "d/$ENTRY"),
        tool("zip-zipcrypto", "a.zip", "7z", "a", "-tzip", "-mem=ZipCrypto", "-p$PASSWORD", "a.zip", "d/$ENTRY"),
        tool("zip-aes", "a.zip", "7z", "a", "-tzip", "-mem=AES256", "-p$PASSWORD", "a.zip", "d/$ENTRY"),
        tool("7z-copy", "a.7z", "7z", "a", "-t7z", "-m0=Copy", "a.7z", "d/$ENTRY"),
        tool("7z-lzma2", "a.7z", "7z", "a", "-t7z", "-m0=LZMA2:d=4m", "-ms=off", "a.7z", "d/$ENTRY"),
        tool("7z-bcj", "a.7z", "7z", "a", "-t7z", "-mf=BCJ", "-m0=LZMA2:d=4m", "-ms=off", "a.7z", "d/$ENTRY"),
        tool("7z-solid", "a.7z", "sh", "-c", "for i in 1 2 3; do head -c 3000000 d/$ENTRY > d/small\$i.txt; done; " +
            "7z a -t7z -m0=LZMA2:d=4m -ms=on a.7z d/small1.txt d/small2.txt d/small3.txt d/$ENTRY"),
        tool("iso", "a.iso", "xorriso", "-as", "mkisofs", "-quiet", "-o", "a.iso", "d"),
        tool("squashfs-gzip", "a.sqfs", "mksquashfs", "d", "a.sqfs", "-comp", "gzip", "-noappend", "-quiet"),
        tool("squashfs-xz", "a.sqfs", "mksquashfs", "d", "a.sqfs", "-comp", "xz", "-noappend", "-quiet"),
        tool("squashfs-zstd", "a.sqfs", "mksquashfs", "d", "a.sqfs", "-comp", "zstd", "-noappend", "-quiet"),
        tool("wim-xpress", "a.wim", "wimcapture", "d", "a.wim", "--compress=xpress"),
        tool("wim-lzx", "a.wim", "wimcapture", "d", "a.wim", "--compress=lzx"),
        tool("wim-lzms", "a.wim", "wimcapture", "d", "a.wim", "--compress=lzms"),
        tool("wim-solid", "a.wim", "wimcapture", "d", "a.wim", "--solid", "--solid-chunk-size=4194304"),
        Row("rar5-stored", null) { input, dir -> rar5Stored(input, File(dir, "a.rar")) },
        Row("rar5-lzss", null) { input, dir -> rar5Compressed(input, dir) },
        tool("cab-mszip", "a.cab", "gcab", "-c", "-z", "--nopath", "a.cab", "d/$ENTRY"),
        Row("cab-lzx", null) { input, dir ->
            File(dir, "a.cab").also { out ->
                input.inputStream().use { data ->
                    out.outputStream().buffered().use { cab ->
                        LzxCabinet.write(listOf(ENTRY to input.length()), 21, LzxCabinet.E8_SIZE, { into, n -> data.readNBytes(into, 0, n) }) { cab.write(it) }
                    }
                }
            }
        },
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
            dir.deleteTreeNoFollow()
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    /**
     * A RAR5 archive holding [input] stored, written here since no RAR writer is free to ship:
     * the signature, a main header, one file header with the data's CRC-32, the data, the end.
     */
    private fun rar5Stored(input: File, out: File): File {
        fun vint(value: Long): ByteArray {
            val bytes = java.io.ByteArrayOutputStream()
            var v = value
            while (true) {
                val b = (v and 0x7F).toInt()
                v = v ushr 7
                if (v == 0L) { bytes.write(b); return bytes.toByteArray() }
                bytes.write(b or 0x80)
            }
        }
        fun le32(value: Long) = ByteArray(4) { (value ushr (8 * it)).toByte() }
        fun block(body: ByteArray): ByteArray {
            val sized = vint(body.size.toLong()) + body
            return le32(CRC32().apply { update(sized) }.value) + sized
        }
        val crc = CRC32()
        FileInputStream(input).use { data -> val chunk = ByteArray(1 shl 16); while (true) { val n = data.read(chunk); if (n < 0) break; crc.update(chunk, 0, n) } }
        val size = input.length()
        val name = ENTRY.encodeToByteArray()
        // Type 2 (file) with a data area; file flags: CRC-32 present; method 0 (store); host Unix.
        val file = vint(2) + vint(2) + vint(size) + vint(4) + vint(size) + vint(0x1A4) + le32(crc.value) + vint(0) + vint(1) +
            vint(name.size.toLong()) + name
        FileOutputStream(out).buffered(1 shl 16).use { stream ->
            stream.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00))
            stream.write(block(vint(1) + vint(0) + vint(0)))
            stream.write(block(file))
            FileInputStream(input).use { it.copyTo(stream, 1 shl 16) }
            stream.write(block(vint(5) + vint(0) + vint(0)))
        }
        return out
    }

    /**
     * A RAR5 archive holding [input] compressed by the test compressor with a 4 MiB dictionary,
     * and a filter of each kind every 16 MiB, so the read holds back filtered output in its window.
     */
    private fun rar5Compressed(input: File, dir: File): File {
        val chunk = Rar5Compressed.CHUNK.toLong()
        val filters = (0 until (input.length() / (16L shl 20)).toInt()).map { k ->
            Rar5Compressed.Filter(k * (16L shl 20) + 64 * chunk + 1000, 200_000, k % 4, 3)
        }
        val packed = File(dir, "a.rar.data")
        val crc = CRC32()
        FileInputStream(input).use { data ->
            packed.outputStream().buffered(1 shl 16).use { out ->
                Rar5Compressed(dictionaryBits = 5).file(input.length(), filters, { into, n ->
                    var at = 0
                    while (at < n) at += data.read(into, at, n - at).also { check(it > 0) }
                    crc.update(into, 0, n)
                }) { out.write(it) }
            }
        }
        val out = File(dir, "a.rar")
        FileOutputStream(out).buffered(1 shl 16).use { stream ->
            stream.write(Rar5Compressed.start(solid = false))
            stream.write(Rar5Compressed.fileHeader(ENTRY, input.length(), crc.value, packed.length(), 5, solid = false))
            packed.inputStream().use { it.copyTo(stream, 1 shl 16) }
            stream.write(Rar5Compressed.end())
        }
        packed.delete()
        return out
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
        val KNOWN: Map<String, String> = emptyMap()
    }
}

/**
 * Runs in the child JVM: open the archive from a file, read the big entry into a CRC-32, print it.
 * Optional arguments name another entry, its size and the decoder memory limit, for a fixture
 * read the same way.
 */
object ArchiveSmallHeapMain {
    @JvmStatic
    fun main(args: Array<String>) {
        if (File(args[0]).name.startsWith("zip-stream")) return forward(File(args[0]))
        val file = RandomAccessFile(args[0], "r")
        val source = object : RandomAccessSource {
            override val size: Long = file.length()
            override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
                file.seek(offset)
                return file.read(into, intoOffset, length)
            }
            override fun close() = file.close()
        }
        val limits = ArchiveLimits { maxDecoderMemory = args.getOrNull(3)?.toLong() ?: (16L shl 20) }
        val options = ArchiveOpenOptions {
            this.limits = limits
            password = ArchivePasswordProvider { ArchiveSmallHeapTest.PASSWORD.toCharArray() }
        }
        val reader = ArchiveKodec.open(source, options)
        val name = args.getOrNull(1) ?: ArchiveSmallHeapTest.ENTRY
        val size = args.getOrNull(2)?.toLong() ?: ArchiveSmallHeapTest.SIZE
        val entry = reader.entries().first { !it.isDirectory && it.name.endsWith(name) }
        val crc = CRC32()
        val count = reader.read(entry, ByteSink { b, o, n -> crc.update(b, o, n) }, limits)
        check(count == size) { "read $count bytes" }
        // readEach over every entry must write the same bytes, with the others read and dropped.
        val again = CRC32()
        var seen = 0L
        reader.readEach(reader.entries(), limits) { e ->
            if (e === entry) ByteSink { b, o, n -> again.update(b, o, n); seen += n } else ByteSink { _, _, _ -> }
        }
        check(seen == size && again.value == crc.value) { "readEach wrote $seen bytes, CRC ${again.value.toString(16)}" }
        reader.close()
        println(crc.value.toString(16))
    }

    /** The ZIP sequential profile: read the archive forward from a stream, as from a pipe. */
    private fun forward(file: File) {
        FileInputStream(file).use { stream ->
            val reader = io.github.yuroyami.archivekodec.archive.zip.ZipStreamReader(ByteSource { b, o, n -> stream.read(b, o, n) })
            val entry = reader.next() ?: error("no entry")
            check(entry.name == ArchiveSmallHeapTest.ENTRY)
            val crc = CRC32()
            val count = reader.read(ByteSink { b, o, n -> crc.update(b, o, n) })
            check(count == ArchiveSmallHeapTest.SIZE) { "read $count bytes" }
            check(reader.next() == null)
            println(crc.value.toString(16))
        }
    }
}
