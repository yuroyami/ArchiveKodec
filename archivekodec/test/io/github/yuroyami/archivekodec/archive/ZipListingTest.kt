package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a ZIP listing reads, and what it says of empty members sized by a descriptor. */
class ZipListingTest {
    @Test
    fun aListingReadsTheCentralDirectoryOnly() {
        val bytes = ZipWriter.write(List(2_000) { zipFile("f$it", byteArrayOf(1), ZipMethod.STORED) })
        val directory = readU32Le(bytes, bytes.size - 6)
        var reads = 0
        val source = object : RandomAccessSource {
            private val backing = ByteArrayRandomAccessSource(bytes)
            override val size get() = backing.size
            override fun read(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
                reads++
                return backing.read(offset, into, intoOffset, length)
            }
        }
        assertEquals(2_000, ZipReader(source).entries().size)
        assertTrue(reads < 20, "$reads reads for a directory at $directory")
    }

    /** Two stored members as a writer that cannot seek leaves them: no sizes in either header. */
    private fun streamed(first: ByteArray): ByteArray {
        fun member(name: String, data: ByteArray): ByteArray {
            val local = ByteArray(30 + name.length)
            putLe(local, 0, 0x04034b50, 4); putLe(local, 4, 20, 2); putLe(local, 6, 8, 2); putLe(local, 26, name.length.toLong(), 2)
            name.encodeToByteArray().copyInto(local, 30)
            val descriptor = ByteArray(16)
            putLe(descriptor, 0, 0x08074b50, 4)
            putLe(descriptor, 4, io.github.yuroyami.archivekodec.checksum.Crc32.of(data), 4)
            putLe(descriptor, 8, data.size.toLong(), 4); putLe(descriptor, 12, data.size.toLong(), 4)
            return local + data + descriptor
        }
        fun record(name: String, offset: Int): ByteArray {
            val central = ByteArray(46 + name.length)
            putLe(central, 0, 0x02014b50, 4); putLe(central, 4, 20, 2); putLe(central, 6, 20, 2); putLe(central, 8, 8, 2)
            putLe(central, 28, name.length.toLong(), 2); putLe(central, 42, offset.toLong(), 4)
            name.encodeToByteArray().copyInto(central, 46)
            return central
        }
        val a = member("a", first)
        val b = member("b", "abcd".encodeToByteArray())
        val records = record("a", 0) + record("b", a.size)
        val end = ByteArray(22)
        putLe(end, 0, 0x06054b50, 4); putLe(end, 8, 2, 2); putLe(end, 10, 2, 2)
        putLe(end, 12, records.size.toLong(), 4); putLe(end, 16, (a.size + b.size).toLong(), 4)
        return a + b + records + end
    }

    @Test
    fun anEmptyMemberWithADescriptorHasSizeZero() {
        val reader = ZipReader(ByteArrayRandomAccessSource(streamed(byteArrayOf())))
        assertEquals(listOf(0L, -1L), reader.entries().map { it.size })
        assertContentEquals(byteArrayOf(), reader.read(reader.entry("a")!!))
        assertContentEquals("abcd".encodeToByteArray(), reader.read(reader.entry("b")!!))
    }

    @Test
    fun aShortMemberWhoseSizesAreMissingStaysUnknown() {
        val reader = ZipReader(ByteArrayRandomAccessSource(streamed(byteArrayOf(7))))
        assertEquals(listOf(-1L, -1L), reader.entries().map { it.size })
        assertContentEquals(byteArrayOf(7), reader.read(reader.entries().first()))
    }

    @Test
    fun aBackslashSeparatesFoldersOnlyInNamesFromWindows() {
        val bytes = zipForeignStoredName("dir\\a.txt", byteArrayOf(1))
        fun names(bytes: ByteArray) = ArchiveKodec.open(bytes).use { reader -> reader.entries().map { it.name } }
        assertEquals(listOf("dir/a.txt"), names(bytes))
        val unix = bytes.copyOf()
        val central = unix.indices.first { it + 4 < unix.size && unix[it] == 'P'.code.toByte() && unix[it + 1] == 'K'.code.toByte() && unix[it + 2] == 1.toByte() && unix[it + 3] == 2.toByte() }
        unix[central + 5] = 3
        assertEquals(listOf("dir\\a.txt"), names(unix))
    }
}
