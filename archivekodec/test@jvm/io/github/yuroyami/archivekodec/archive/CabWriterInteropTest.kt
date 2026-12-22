package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.cab.CabWriteOptions
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * What [CabWriter] writes, extracted by cabextract and gcab (each skipped when not installed):
 * stored, MSZIP and LZX folders at each window, with and without E8 translation, folders of
 * mixed methods, and cabinet sets, which cabextract follows from the first cabinet (gcab reads
 * no sets). Also lzop reading [Codecs.LZOP] at each level.
 */
class CabWriterInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private val files = listOf(
        "a.txt" to LzxCabinet.sample(60_000, 1),
        "sub/b.bin" to Random(2).nextBytes(25_000),
        "sub/deeper/c.txt" to LzxCabinet.sample(150_000, 3),
        "code.bin" to x86(80_000),
        "empty.txt" to ByteArray(0),
    )

    private fun entries(method: (Int) -> CodecId? = { null }) = files.mapIndexed { i, (name, data) ->
        EntrySpec.file(name, data) { lastModified = ArchiveTime(1_650_000_000L + 2L * i); this.method = method(i) }
    }

    private fun run(dir: File, vararg command: String): String {
        val process = ProcessBuilder(*command).directory(dir).redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "${command.joinToString(" ")}: $log")
        return log
    }

    private fun extracted(dir: File, label: String) {
        for ((name, data) in files) assertContentEquals(data, File(dir, name).readBytes(), "$label: $name")
    }

    private val variants = mapOf(
        "stored" to CabWriteOptions { method = CodecId.STORE },
        "mszip" to CabWriteOptions.DEFAULT,
        "mszip level 1" to CabWriteOptions { methodOptions = LevelOptions(1) },
        "lzx 2^15 level 1" to CabWriteOptions { method = CodecId.LZX; methodOptions = LzxOptions { windowBits = 15; level = 1 } },
        "lzx 2^16 e8" to CabWriteOptions { method = CodecId.LZX; methodOptions = LzxOptions { windowBits = 16; e8Translation = true } },
        "lzx 2^21 level 100" to CabWriteOptions { method = CodecId.LZX; methodOptions = LzxOptions { level = 100; e8Translation = true } },
        "small folders" to CabWriteOptions { folderSize = 70_000 },
    )

    @Feature("cab", "write")
    @Test
    fun cabextractAndGcabExtractEachMethod() {
        val tools = listOf("cabextract", "gcab").filter(::onPath)
        if (tools.isEmpty()) return println("Skipped the CAB writer check: neither cabextract nor gcab is installed")
        val cabinets = variants.mapValues { CabWriter.write(entries(), it.value) } +
            ("mixed methods" to CabWriter.write(entries { listOf(CodecId.LZX, CodecId.STORE, CodecId.DEFLATE, CodecId.LZX, CodecId.STORE)[it] }))
        for ((label, cab) in cabinets) {
            val dir = Files.createTempDirectory("archivekodec-cabwrite").toFile()
            try {
                File(dir, "in.cab").writeBytes(cab)
                if ("cabextract" in tools) {
                    run(dir, "cabextract", "-q", "-d", "cabextract", "in.cab")
                    extracted(File(dir, "cabextract"), "$label by cabextract")
                    run(dir, "cabextract", "-t", "in.cab")
                }
                if ("gcab" in tools) {
                    File(dir, "gcab").mkdirs()
                    run(dir, "gcab", "-x", "-C", "gcab", "in.cab")
                    extracted(File(dir, "gcab"), "$label by gcab")
                }
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }

    @Feature("cab", "write-spanning")
    @Test
    fun cabextractFollowsEachSet() {
        if (!onPath("cabextract")) return println("Skipped the CAB set check: cabextract is not installed")
        for ((label, options) in listOf(
            "stored" to CabWriteOptions { method = CodecId.STORE; cabinetSize = 40_000 },
            "mszip" to CabWriteOptions { cabinetSize = 25_000 },
            "lzx" to CabWriteOptions { method = CodecId.LZX; cabinetSize = 30_000 },
            "lzx tiny" to CabWriteOptions { method = CodecId.LZX; methodOptions = LzxOptions { e8Translation = true }; cabinetSize = 1500 },
            "small folders" to CabWriteOptions { folderSize = 50_000; cabinetSize = 20_000 },
        )) {
            val dir = Files.createTempDirectory("archivekodec-cabset").toFile()
            try {
                val count = CabWriter.writeSet(entries(), { _, name -> FileSink(File(dir, name)) }, options)
                assertEquals(count, dir.listFiles()!!.size, label)
                run(dir, "cabextract", "-q", "-d", "out", "disk1.cab")
                extracted(File(dir, "out"), "$label set of $count")
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }

    @Feature("lzop", "encode-levels")
    @Test
    fun lzopReadsEachLevel() {
        if (!onPath("lzop")) return println("Skipped the lzop check: not installed")
        val data = files[2].second + files[3].second + files[1].second
        val dir = Files.createTempDirectory("archivekodec-lzop").toFile()
        try {
            for (level in 1..9) {
                File(dir, "in.lzo").writeBytes(Codecs.LZOP.compress(data, LevelOptions(level)))
                run(dir, "lzop", "-t", "in.lzo")
                run(dir, "lzop", "-d", "-f", "-o", "out", "in.lzo")
                assertContentEquals(data, File(dir, "out").readBytes(), "level $level")
                // And lzop's own output at the level.
                File(dir, "data").writeBytes(data)
                run(dir, "lzop", "-$level", "-f", "-o", "ref.lzo", "data")
                assertContentEquals(data, Codecs.LZOP.decompress(File(dir, "ref.lzo").readBytes()), "lzop -$level")
            }
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    /** Each cabinet straight to its file. */
    private class FileSink(file: File) : RandomAccessSink {
        private val handle = java.io.RandomAccessFile(file, "rw")
        override val size: Long get() = handle.length()
        override fun write(offset: Long, bytes: ByteArray, from: Int, length: Int) {
            handle.seek(offset)
            handle.write(bytes, from, length)
        }
        override fun close() = handle.close()
    }

    private fun x86(size: Int): ByteArray {
        val random = Random(9)
        val out = ByteArray(size)
        var i = 0
        while (i < size) {
            if (random.nextInt(4) == 0 && i + 5 <= size) {
                val relative = 4096 * random.nextInt(8) - (i + 5)
                out[i] = 0xE8.toByte()
                for (k in 0 until 4) out[i + 1 + k] = (relative ushr (8 * k)).toByte()
                i += 5
            } else {
                out[i++] = byteArrayOf(0x55, 0x48, 0x89.toByte(), 0xE5.toByte(), 0x5D, 0xC3.toByte())[random.nextInt(6)]
            }
        }
        return out
    }
}
