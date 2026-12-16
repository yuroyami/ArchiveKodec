package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.archive.rar.RarReader
import io.github.yuroyami.archivekodec.codec.rar.RarVmTesting
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.Feature

/**
 * RAR 2.9 decompression, which RAR 3.x and 4.x write, on libarchive's test archives. The reader
 * checks every member's CRC-32, so a read that returns is byte-exact.
 */
class Rar29Test {
    private val dir = javaClass.classLoader.getResource("rar4/README.md")!!.let { File(it.toURI()).parentFile }
    private val limits = ArchiveLimits { rejectUnsafeNames = false }

    /** The size of every file member, each read in full and checked against its CRC-32. */
    private fun readAll(bytes: ByteArray, budget: ArchiveLimits = limits): List<Int> {
        val reader = RarReader(ByteArrayRandomAccessSource(bytes), budget)
        try {
            return reader.entries().filter { !it.isDirectory }.map { reader.read(it, budget).size }
        } finally {
            reader.close()
        }
    }

    private fun fixture(name: String) = File(dir, "$name.rar").readBytes()

    @Feature("rar", "rar29")
    @Test
    fun lzssPpmdFiltersAndUnicodeNamesDecodeWithTheirCrc() {
        // An HTML page, a link to it, a test file and a nested one, at RAR's normal and best methods.
        assertEquals(listOf(20111, 20111, 25, 20), readAll(fixture("compress_normal")).sortedDescending())
        assertEquals(listOf(20111, 20111, 25, 20), readAll(fixture("compress_best")).sortedDescending())
        assertEquals(listOf(204288), readAll(fixture("filter")))
        for (name in listOf("multi_lzss_blocks", "filter_incomplete_block", "lowdist_reset", "noeof", "unicode", "windows")) {
            assertTrue(readAll(fixture(name)).isNotEmpty(), name)
        }
        // A PPMd block that turns into LZ77 blocks and back, expanding 176 KB to 241,647,978 bytes.
        val large = ArchiveLimits { rejectUnsafeNames = false; maxUncompressedBytes = 300_000_000 }
        assertEquals(listOf(241_647_978), readAll(fixture("ppmd_lzss_conversion"), large))
    }

    @Feature("rar", "rar29")
    @Test
    fun theVirtualMachineRunsRarsOwnFilterBytecode() {
        // The x86 filter normally runs natively once its bytecode is recognized; run that bytecode
        // in the machine instead, and the CRC-32 still has to match.
        RarVmTesting.interpretStandardFilters = true
        try {
            assertEquals(listOf(204288), readAll(fixture("filter")))
        } finally {
            RarVmTesting.interpretStandardFilters = false
        }
    }

    /** Every member read to a sink writes what a whole read returns, solid and filtered ones too. */
    @Feature("rar", "rar29")
    @Test
    fun everyMemberStreamsWhatAWholeReadReturns() {
        for (name in listOf("compress_normal", "compress_best", "filter", "multi_lzss_blocks", "filter_incomplete_block", "lowdist_reset", "noeof", "unicode", "windows")) {
            val bytes = fixture(name)
            val whole = RarReader(ByteArrayRandomAccessSource(bytes), limits).use { r -> r.entries().filter { !it.isDirectory }.map { r.read(it, limits) } }
            RarReader(ByteArrayRandomAccessSource(bytes), limits).use { r ->
                for ((k, entry) in r.entries().filter { !it.isDirectory }.withIndex()) {
                    val out = java.io.ByteArrayOutputStream()
                    assertEquals(entry.size, r.read(entry, io.github.yuroyami.archivekodec.codec.ByteSink { b, o, n -> out.write(b, o, n) }, limits))
                    kotlin.test.assertContentEquals(whole[k], out.toByteArray(), "$name: ${entry.name}")
                }
            }
        }
    }

    /**
     * The 241,647,978-byte PPMd and LZ77 member streams in a 64 MiB heap: the unpacker holds its
     * 4 MiB window and the archive's 25 MiB PPMd model, and the reader checks the CRC-32 at the end.
     */
    @Feature("rar", "rar29")
    @Test
    fun aMemberLargerThanTheHeapStreams() {
        val file = File(dir, "ppmd_lzss_conversion.rar")
        val entry = RarReader(ByteArrayRandomAccessSource(file.readBytes()), limits).use { r -> r.entries().first { !it.isDirectory } }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-Xmx64m", "-cp", System.getProperty("java.class.path"),
            ArchiveSmallHeapMain::class.java.name, file.path, entry.name, entry.size.toString(), (32L shl 20).toString()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
    }

    @Test
    fun malformedArchivesFailWithArchiveExceptions() {
        for (name in listOf("invalid1", "overflow", "unbound_staticdata")) {
            assertFailsWith<ArchiveException>(name) { readAll(fixture(name)) }
        }
    }

    @Test
    fun corruptedArchivesFailOnlyWithArchiveExceptions() {
        val random = Random(29)
        val bounded = ArchiveLimits { rejectUnsafeNames = false; maxUncompressedBytes = 64L shl 20 }
        for (name in listOf("compress_normal", "filter", "multi_lzss_blocks")) {
            val original = fixture(name)
            repeat(300) {
                val bytes = original.copyOf()
                repeat(1 + random.nextInt(4)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
                // Any other exception, a hang or running out of memory fails the test.
                try {
                    val reader = RarReader(ByteArrayRandomAccessSource(bytes), bounded)
                    try {
                        for (e in reader.entries()) if (!e.isDirectory) try { reader.read(e) } catch (_: ArchiveException) {}
                    } finally {
                        reader.close()
                    }
                } catch (_: ArchiveException) {
                }
            }
        }
    }
}
