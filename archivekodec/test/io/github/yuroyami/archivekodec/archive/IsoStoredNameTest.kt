package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.iso.IsoWriteOptions
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** ISO 9660 names as their image stores them, and data after extended attribute blocks. */
class IsoStoredNameTest {
    @Test
    fun rockRidgeNamesUseTheNameDecoderAndKeepTheirBytes() {
        val image = IsoWriter.write(listOf(EntrySpec.file("dir/x1.txt", byteArrayOf(1)), EntrySpec.symbolicLink("ln", "x1")))
        // Rewrite every stored "x1" as two CP437 bytes.
        for (i in 0 until image.size - 1) if (image[i] == 'x'.code.toByte() && image[i + 1] == '1'.code.toByte()) image[i] = 0x82.toByte()
        IsoReader(ByteArrayRandomAccessSource(image), ArchiveNameDecoder.CP437, ArchiveLimits.DEFAULT).use { reader ->
            val file = reader.entry("dir/é1.txt")!!
            assertContentEquals("dir/".encodeToByteArray() + 0x82.toByte() + "1.txt".encodeToByteArray(), file.nameBytes)
            assertEquals("é1", reader.entry("ln")!!.linkTarget)
        }
    }

    @Test
    fun dataStartsAfterTheExtendedAttributeBlocks() {
        val image = IsoWriter.write(listOf(EntrySpec.file("a.txt", "DATA".encodeToByteArray())), IsoWriteOptions { joliet = false })
        // The directory record of A.TXT;1: move its extent back one block and declare one attribute block.
        val id = "A.TXT;1".encodeToByteArray()
        val at = (0..image.size - id.size).first { i -> id.indices.all { image[i + it] == id[it] } } - 33
        putLe(image, at + 2, readU32Le(image, at + 2) - 1, 4)
        image[at + 1] = 1
        IsoReader(ByteArrayRandomAccessSource(image)).use { assertContentEquals("DATA".encodeToByteArray(), it.read(it.entries().single())) }
    }
}
