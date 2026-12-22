package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A folder may bind only so many streams, so a small header cannot ask for a slow search. */
class SevenZipStreamCountTest {
    @Test
    fun aFolderWithTooManyStreamsIsRefused() {
        val coder = byteArrayOf(0x11, 0x00, 30, 1) // the copy method with 30 inputs and 1 output
        val header = byteArrayOf(1, 4, 6, 0, 1, 9, 0, 0, 7, 0x0B, 1, 0, 3) + coder + coder + coder + ByteArray(200)
        val start = ByteArray(20)
        putLe(start, 8, header.size.toLong(), 8)
        putLe(start, 16, Crc32.of(header), 4)
        val signature = ByteArray(12)
        byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 4).copyInto(signature)
        putLe(signature, 8, Crc32.of(start), 4)
        val error = assertFailsWith<ArchiveFormatException> { SevenZipReader(ByteArrayRandomAccessSource(signature + start + header)).entries() }
        assertTrue("90 inputs" in error.message.orEmpty(), error.message)
    }
}
