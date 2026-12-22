package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Quantum cabinets against cabextract, which decodes Quantum and is the reference here: no
 * installed tool writes Quantum, so [QuantumCabinet] writes the cabinets and cabextract must
 * give back the same bytes as this reader for every window size. Skipped when cabextract is
 * not installed.
 */
class CabQuantumInteropTest {
    private fun onPath(tool: String) = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, tool).canExecute() }

    private fun cabextract(bytes: ByteArray, files: List<Pair<String, ByteArray>>) {
        val dir = Files.createTempDirectory("archivekodec-quantum").toFile()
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

    @Feature("cab", "quantum")
    @Test
    fun everyWindowSizeMatchesCabextract() {
        if (!onPath("cabextract")) return println("Skipped the cabextract check: not installed")
        val noise = kotlin.random.Random(9).nextBytes(5000)
        val files = listOf("a.txt" to LzxCabinet.sample(90_000, 11), "noise.bin" to noise, "zeros.bin" to ByteArray(70_000), "b.txt" to LzxCabinet.sample(33_333, 12))
        for (bits in 10..21) {
            val bytes = QuantumCabinet.build(files, bits)
            cabextract(bytes, files)
            (ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)) as CabReader).use { cab ->
                for ((k, entry) in cab.entries().withIndex()) assertContentEquals(files[k].second, cab.read(entry), "${entry.name} in 2^$bits")
            }
        }
    }

    /**
     * A Quantum folder above 8 MiB streams: a file read alone writes what the whole route gives,
     * readEach decodes the folder once, and cabextract, when installed, agrees on every byte.
     */
    @Feature("cab", "quantum")
    @Test
    fun aLargeQuantumFolderStreams() {
        val files = listOf("one.txt" to LzxCabinet.sample(3_000_000, 7), "two.txt" to LzxCabinet.sample(6_000_003, 8), "three.txt" to LzxCabinet.sample(40_000, 9))
        val bytes = QuantumCabinet.build(files, windowBits = 21)
        (ArchiveKodec.open(ByteArrayRandomAccessSource(bytes)) as CabReader).use { cab ->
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
        cabextract(bytes, files)
    }
}
