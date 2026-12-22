package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.archive.cpio.InitramfsReader
import io.github.yuroyami.archivekodec.archive.rar.RarReader
import io.github.yuroyami.archivekodec.archive.rpm.RpmReader
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipCoder
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Files that share one compressed stream cost one decode when they are read together. The
 * archives hold random data, so the bytes read from the source count the decodes.
 */
class DecodeOnceTest {
    private class CountingSource(private val bytes: ByteArray) : RandomAccessSource {
        var read = 0L
        override val size: Long get() = bytes.size.toLong()
        override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
            if (offset >= bytes.size) return -1
            val n = minOf(length, (bytes.size - offset).toInt())
            bytes.copyInto(into, intoOffset, offset.toInt(), offset.toInt() + n)
            read += n
            return n
        }
        override fun close() = Unit
    }

    private val files = (0 until 30).map { "file$it.bin" to Random(it).nextBytes(40_000) }
    private val specs = files.map { (name, data) -> EntrySpec.file(name, data) }

    /** Read every file of [archive] at once and compare; returns how often the source was read, listing left out. */
    private fun passes(archive: ByteArray, expected: List<Pair<String, ByteArray>>, open: (RandomAccessSource) -> ArchiveReader): Double {
        val source = CountingSource(archive)
        return open(source).use { reader ->
            val entries = reader.entries()
            source.read = 0
            val got = LinkedHashMap<String, ByteArrayBuilder>()
            reader.readEach(entries.filter { !it.isDirectory }) { entry ->
                val out = got.getOrPut(entry.name.removePrefix("/")) { ByteArrayBuilder() }
                ByteSink { bytes, offset, length -> out.append(bytes, offset, length) }
            }
            for ((name, data) in expected) assertContentEquals(data, got.getValue(name).takeByteArray(), name)
            source.read.toDouble() / archive.size
        }
    }

    /** Every codec, for the readers that decode only their own methods by default. */
    private val all = ArchiveOpenOptions { codecs = Codecs.REGISTRY }

    private fun assertOnce(passes: Double) = assertTrue(passes < 1.5, "read the archive $passes times")

    @Test
    fun aCompressedInitramfsSegment() = assertOnce(passes(Codecs.GZIP.compress(CpioWriter.write(specs)), files) { InitramfsReader(it, all) })

    @Test
    fun aCabinetFolder() = assertOnce(passes(CabWriter.write(specs), files) { CabReader(it) })

    @Test
    fun hardLinksInAnRpm() {
        val data = Random(1).nextBytes(300_000)
        val names = listOf("a.bin") + (0 until 20).map { "link$it" }
        val entries = listOf(EntrySpec.file("a.bin", data)) + names.drop(1).map { EntrySpec.hardLink(it, "a.bin") }
        val rpm = RpmWriter.write(RpmWriter.Package("links", "1", "1"), entries)
        assertOnce(passes(rpm, names.map { it to data }) { RpmReader(it) })
    }

    @Test
    fun aSolidEncryptedSevenZipFolderAsksForItsPasswordOnce() {
        val archive = SevenZipWriter.write(specs, SevenZipWriteOptions { password = "secret".toCharArray(); keyDerivationPower = 6 })
        var asked = 0
        val options = ArchiveOpenOptions { password = ArchivePasswordProvider { asked++; "secret".toCharArray() } }
        assertOnce(passes(archive, files) { SevenZipReader(it, options) })
        assertEquals(1, asked)
    }

    @Test
    fun aSolidRar() {
        val rar = Rar5Compressed.build(files.map { (name, data) -> Triple(name, data, emptyList()) }, solid = true)
        assertOnce(passes(rar, files) { RarReader(it) })
        RarReader(ByteArrayRandomAccessSource(rar)).use { reader ->
            val groups = reader.entries().map { (reader as DecodeGroups).decodeGroup(it) }.toSet()
            assertEquals(1, groups.size)
            assertTrue(groups.single() >= 0)
        }
    }

    /** A read stops at the end of its file, so the first file of a large folder needs little of the archive. */
    @Test
    fun aSmallFileAtTheStartOfALargeFolder() {
        val small = Random(99).nextBytes(1000)
        val entries = listOf(EntrySpec.file("small.bin", small)) + (0 until 30).map { EntrySpec.file("large$it", Random(it).nextBytes(100_000)) }
        val coders = listOf(SevenZipCoder.lzma2(), SevenZipCoder.ppmd(), SevenZipCoder.bzip2(), SevenZipCoder.deflate())
        val archives = coders.map { coder ->
            Triple("7z $coder", SevenZipWriter.write(entries, SevenZipWriteOptions { methods = listOf(coder); codecs = Codecs.REGISTRY })) { source: RandomAccessSource -> SevenZipReader(source, all) as ArchiveReader }
        } + Triple("cab", CabWriter.write(entries)) { source: RandomAccessSource -> CabReader(source) as ArchiveReader }
        val tight = ArchiveLimits { maxUncompressedBytes = 1000 }
        for ((name, archive, open) in archives) {
            val source = CountingSource(archive)
            open(source).use { reader ->
                val entry = reader.entries().first { it.name == "small.bin" }
                source.read = 0
                // A folder within the limit may be decoded whole and kept for the next read; this one is above it.
                assertContentEquals(small, reader.read(entry, tight), name)
                assertTrue(source.read < archive.size / 2, "$name read ${source.read} bytes of ${archive.size}")
            }
        }
    }
}
