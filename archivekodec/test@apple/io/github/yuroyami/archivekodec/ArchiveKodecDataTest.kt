package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.write
import io.github.yuroyami.archivekodec.archive.zipFile
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import platform.Foundation.NSData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.base.ArchiveException

class ArchiveKodecDataTest {
    private val hello = "hello".encodeToByteArray()

    @Test
    fun bytesRoundTripThroughNSData() {
        val data = ArchiveKodec.data(hello)
        assertEquals(5L, data.length.toLong())
        assertContentEquals(hello, ArchiveKodec.bytes(data))
        assertEquals(0L, ArchiveKodec.data(ByteArray(0)).length.toLong())
        assertContentEquals(ByteArray(0), ArchiveKodec.bytes(NSData()))
        val all = ByteArray(256) { it.toByte() }
        assertContentEquals(all, ArchiveKodec.bytes(ArchiveKodec.data(all)))
    }

    @Test
    fun codecsTakeAndReturnNSData() {
        val packed = ArchiveKodec.compress(Codecs.GZIP, ArchiveKodec.data(hello))
        assertContentEquals(hello, ArchiveKodec.bytes(ArchiveKodec.decompress(Codecs.GZIP, packed)))
        assertContentEquals(hello, ArchiveKodec.bytes(ArchiveKodec.decompress(packed)))
        val zeros = ArchiveKodec.compress(Codecs.ZLIB, ArchiveKodec.data(ByteArray(5000)))
        val small = ArchiveLimits { maxUncompressedBytes = 100 }
        assertFailsWith<DecompressionBombException> { ArchiveKodec.decompress(Codecs.ZLIB, zeros, small) }
        assertFailsWith<DecompressionBombException> { ArchiveKodec.decompress(zeros, small) }
    }

    @Test
    fun archivesOpenFromNSData() {
        val zip = ZipWriter.write(listOf(zipFile("a.txt", hello), zipFile("dir/", ByteArray(0))))
        val reader = ArchiveKodec.open(ArchiveKodec.data(zip))
        val entries = reader.entries()
        assertEquals(listOf("a.txt", "dir/"), entries.map { it.name })
        assertContentEquals(hello, ArchiveKodec.bytes(ArchiveKodec.read(reader, entries[0])))
        reader.close()
        val explicit = ArchiveKodec.open(ArchiveKodec.data(zip), ArchiveOpenOptions { format = ArchiveFormat.ZIP })
        assertTrue(explicit.entries().isNotEmpty())
        explicit.close()
        assertFailsWith<ArchiveException> { ArchiveKodec.open(ArchiveKodec.data(ByteArray(64)), ArchiveOpenOptions.DEFAULT) }
    }
}
