package io.github.yuroyami.archivekodec.parallel

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSource
import io.github.yuroyami.archivekodec.archive.DecodeGroups
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.FormatSpec
import io.github.yuroyami.archivekodec.archive.HeaderMatcher
import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.archive.cab.CabWriteOptions
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.security.ExtractionBudget
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ParallelArchivesTest {
    private fun content(index: Int): ByteArray {
        val random = Random(index)
        return ByteArray(20_000 + random.nextInt(60_000)) { if (random.nextInt(8) == 0) random.nextInt(256).toByte() else (97 + it % 7).toByte() }
    }

    private val specs: List<EntrySpec> = buildList {
        add(EntrySpec.directory("dir"))
        for (i in 0 until 24) add(EntrySpec.file("dir/file-$i.txt", content(i)))
        add(EntrySpec.file("empty", ByteArray(0)))
    }

    /** What a loop of reads on one reader gives for the same files. */
    private fun oneThread(format: FormatSpec, archive: ByteArray, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT): List<Pair<String, ByteArray>> {
        val reader = format.open(ByteArrayRandomAccessSource(archive), options)
        try {
            return reader.entries().filter { it.type == io.github.yuroyami.archivekodec.archive.EntryType.FILE }.map { it.name to reader.read(it) }
        } finally {
            reader.close()
        }
    }

    private fun check(format: FormatSpec, archive: ByteArray, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT) = runBlocking {
        val expected = oneThread(format, archive, options)
        assertEquals(25, expected.size)
        for (parallelism in listOf(1, 3, 8)) {
            val actual = ParallelArchives.read(format, archive, options, parallelism = parallelism)
            assertEquals(expected.map { it.first }, actual.map { it.entry.name })
            for ((e, a) in expected.zip(actual)) assertContentEquals(e.second, a.data, a.entry.name)
        }
    }

    private fun groups(archive: ByteArray, options: ArchiveOpenOptions = ArchiveOpenOptions.DEFAULT): Set<Int> {
        val reader = SevenZipReader(ByteArrayRandomAccessSource(archive), options)
        try {
            return reader.entries().map { (reader as DecodeGroups).decodeGroup(it) }.toSet()
        } finally {
            reader.close()
        }
    }

    @Test
    fun zipEntries() = check(ZipReader.FORMAT, ZipWriter.write(specs))

    @Test
    fun sevenZipFoldersAndUnsolid() {
        val solid = SevenZipWriter.write(specs, SevenZipWriteOptions { solidBlockFiles = 5 })
        // Five folders of files, and -1 for the directory and the empty file.
        assertEquals(setOf(-1, 0, 1, 2, 3, 4), groups(solid))
        check(SevenZipReader.FORMAT, solid)
        check(SevenZipReader.FORMAT, SevenZipWriter.write(specs, SevenZipWriteOptions { this.solid = false }))
        check(SevenZipReader.FORMAT, SevenZipWriter.write(specs, SevenZipWriteOptions { }))
    }

    @Test
    fun encryptedSevenZip() {
        val password = "parallel"
        val archive = SevenZipWriter.write(specs, SevenZipWriteOptions {
            solidBlockFiles = 6
            this.password = password.toCharArray()
            keyDerivationPower = 4
        })
        check(SevenZipReader.FORMAT, archive, ArchiveOpenOptions { this.password = io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider { password.toCharArray() } })
    }

    @Test
    fun theBudgetCapsTheTotal() = runBlocking {
        val archive = ZipWriter.write(specs)
        val total = specs.sumOf { it.data?.size?.toLong() ?: 0L }
        val budget = ExtractionBudget(total)
        ParallelArchives.read(ZipReader.FORMAT, archive, budget = budget)
        assertEquals(total, budget.usedBytes)
        val short = ExtractionBudget(total - 1)
        assertFailsWith<DecompressionBombException> { ParallelArchives.read(ZipReader.FORMAT, archive, budget = short) }
        assertEquals(oneThreadCharge(archive, total - 1), short.usedBytes)
    }

    /** What the one-thread loop charges a budget of [max] before it fails. */
    private fun oneThreadCharge(archive: ByteArray, max: Long): Long {
        val budget = ExtractionBudget(max)
        val reader = ZipReader.FORMAT.open(ByteArrayRandomAccessSource(archive), ArchiveOpenOptions.DEFAULT)
        try {
            runCatching { reader.entries().filter { it.type == io.github.yuroyami.archivekodec.archive.EntryType.FILE }.forEach { reader.read(it, budget = budget) } }
        } finally {
            reader.close()
        }
        return budget.usedBytes
    }

    @Test
    fun aDamagedEntryFailsAsOnOneReader() = runBlocking {
        val archive = ZipWriter.write(specs)
        val reader = ZipReader(ByteArrayRandomAccessSource(archive))
        val victim: ArchiveEntry = reader.entries().first { it.name == "dir/file-17.txt" }
        val at = (victim.dataOffset + 200).toInt()
        reader.close()
        val damaged = archive.copyOf().also { it[at] = (it[at].toInt() xor 0x20).toByte() }
        val expected = runCatching { oneThread(ZipReader.FORMAT, damaged) }.exceptionOrNull()
        val actual = runCatching { ParallelArchives.read(ZipReader.FORMAT, damaged) }.exceptionOrNull()
        assertTrue(expected != null && actual != null)
        assertEquals(expected::class, actual::class)
        assertEquals(expected.message, actual.message)
    }

    @Test
    fun selectedEntriesOnly() = runBlocking {
        val archive = ZipWriter.write(specs)
        val odd = ParallelArchives.read(ZipReader.FORMAT, archive) { it.name.removeSuffix(".txt").substringAfterLast('-').toIntOrNull()?.rem(2) == 1 }
        assertEquals((0 until 24).filter { it % 2 == 1 }.map { "dir/file-$it.txt" }, odd.map { it.entry.name })
        for (read in odd) assertContentEquals(content(read.entry.name.removeSuffix(".txt").substringAfterLast('-').toInt()), read.data)
    }

    @Test
    fun cancellingStopsBeforeTheNextEntry() = runBlocking {
        val archive = ZipWriter.write(specs)
        for (parallelism in listOf(1, 3)) {
            val job = kotlinx.coroutines.Job()
            job.cancel()
            assertFailsWith<kotlin.coroutines.cancellation.CancellationException> {
                kotlinx.coroutines.withContext(job) { ParallelArchives.read(ZipReader.FORMAT, archive, parallelism = parallelism) }
            }
        }
    }

    /** [bytes], counting what is read from it. */
    private class CountingSource(private val bytes: ByteArray, private val count: AtomicLong) : RandomAccessSource {
        override val size: Long get() = bytes.size.toLong()
        override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
            if (offset >= bytes.size) return -1
            val n = minOf(length, (bytes.size - offset).toInt())
            bytes.copyInto(into, intoOffset, offset.toInt(), offset.toInt() + n)
            count.addAndGet(n.toLong())
            return n
        }
        override fun close() = Unit
    }

    @Test
    fun workersDoNotDecodeTheSameCabinetFolderTwice() = runBlocking {
        val files = (0 until 40).map { EntrySpec.file("f$it", Random(it).nextBytes(30_000)) }
        // Random data, so the bytes read count the decodes: one pass for all four folders, plus the listings.
        val archive = CabWriter.write(files, CabWriteOptions { folderSize = 300_000 })
        val read = AtomicLong()
        val format = FormatSpec.byHeader(ArchiveFormat.CAB, HeaderMatcher { _, _ -> true }) { source, options ->
            CabReader(CountingSource(archive, read), options).also { source.close() }
        }
        val actual = ParallelArchives.read(format, archive, parallelism = 4)
        for ((index, entry) in actual.withIndex()) assertContentEquals(Random(index).nextBytes(30_000), entry.data)
        assertTrue(read.get() < archive.size * 3L / 2, "read ${read.get()} bytes of ${archive.size}")
    }
}
