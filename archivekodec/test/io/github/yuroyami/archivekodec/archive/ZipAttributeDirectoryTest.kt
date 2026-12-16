package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.test.Test
import kotlin.test.assertEquals

/** MS-DOS archivers mark directories by attribute and do not always end the name with "/" (libarchive test_read_format_zip_msdos). */
class ZipAttributeDirectoryTest {
    private fun zip(host: Int, attributes: Long, data: ByteArray = ByteArray(0)): ByteArray {
        val bytes = ZipWriter.write(listOf(ZipWriter.FileSpec("def", data, ZipMethod.STORED)))
        val central = readU32Le(bytes, bytes.size - 6).toInt()
        bytes[central + 5] = host.toByte()
        for (i in 0 until 4) bytes[central + 38 + i] = (attributes ushr (8 * i)).toByte()
        return bytes
    }

    private fun isDirectory(bytes: ByteArray): Boolean = ZipReader(ByteArrayRandomAccessSource(bytes)).use { it.entries().single().isDirectory }

    @Test
    fun anEmptyEntryWithTheDirectoryAttributeIsADirectory() {
        assertEquals(true, isDirectory(zip(host = 0, attributes = 0x10)))
        assertEquals(true, isDirectory(zip(host = 10, attributes = 0x10)))
        assertEquals(true, isDirectory(zip(host = 3, attributes = 0x41ED_0000L)))
    }

    @Test
    fun otherwiseItStaysAFile() {
        assertEquals(false, isDirectory(zip(host = 0, attributes = 0x20)))
        assertEquals(false, isDirectory(zip(host = 3, attributes = 0x81A4_0010L)))
        // Data makes it a file whatever the attributes say.
        assertEquals(false, isDirectory(zip(host = 0, attributes = 0x10, data = byteArrayOf(1))))
    }
}
