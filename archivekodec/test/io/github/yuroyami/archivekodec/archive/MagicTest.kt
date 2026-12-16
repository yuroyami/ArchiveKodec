package io.github.yuroyami.archivekodec.archive

import kotlin.test.Test
import kotlin.test.assertEquals
import io.github.yuroyami.archivekodec.Magic
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.codec.CodecId

class MagicTest {

    @Test fun gzip() =
        assertFormat(ArchiveFormat.GZIP, byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00))

    @Test fun zip() =
        assertFormat(ArchiveFormat.ZIP, byteArrayOf(0x50, 0x4b, 0x03, 0x04))

    @Test fun xz() =
        assertFormat(ArchiveFormat.XZ, byteArrayOf(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0x00))

    @Test fun zstd() =
        assertFormat(ArchiveFormat.ZSTD, byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte()))

    @Test fun bzip2() =
        assertFormat(ArchiveFormat.BZIP2, byteArrayOf(0x42, 0x5a, 0x68, 0x39, 0x17, 0x72, 0x45, 0x38, 0x50, 0x90.toByte()))

    @Test fun lz4() =
        assertFormat(ArchiveFormat.LZ4, byteArrayOf(0x04, 0x22, 0x4d, 0x18))

    @Test fun sevenZip() =
        assertFormat(
            ArchiveFormat.SEVEN_ZIP,
            byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c),
        )

    @Test fun zlib() =
        assertFormat(ArchiveFormat.ZLIB, byteArrayOf(0x78, 0x9c.toByte()))

    @Test fun ar() = assertFormat(ArchiveFormat.AR, "!<arch>\n".encodeToByteArray())

    @Test fun cpio() {
        for (magic in listOf("070701", "070702", "070707")) {
            assertFormat(ArchiveFormat.CPIO, magic.encodeToByteArray())
        }
    }

    @Test fun rar() {
        val prefix = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07)
        assertFormat(ArchiveFormat.RAR, prefix + byteArrayOf(0))
        assertFormat(ArchiveFormat.RAR, prefix + byteArrayOf(1, 0))
    }

    @Test fun tar() {
        val b = ByteArray(512)
        "a.txt".encodeToByteArray().copyInto(b)
        b[156] = '0'.code.toByte()
        "ustar".encodeToByteArray().copyInto(b, 257)
        b.fill(32, 148, 156)
        b.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0').encodeToByteArray().copyInto(b, 148)
        b[154] = 0
        assertFormat(ArchiveFormat.TAR, b)
    }

    @Test fun unknown() =
        assertFormat(ArchiveFormat.UNKNOWN, byteArrayOf(0x00, 0x01, 0x02, 0x03))

    @Feature("sniff", "no-signature")
    @Test
    fun streamsWithoutASignatureAreNeverNamed() {
        // Each codec's own output: raw brotli, .lzma and raw Snappy carry no reliable signature.
        val text = "neither brotli nor lzma nor snappy has a signature\n".repeat(20).encodeToByteArray()
        for (id in listOf("brotli", "lzma", "snappy")) {
            val stream = Codecs.REGISTRY.encoder(CodecId(id))!!.compress(text)
            assertFormat(ArchiveFormat.UNKNOWN, stream)
        }
    }

    private fun assertFormat(expected: ArchiveFormat, bytes: ByteArray) {
        assertEquals(expected, Magic.sniff(bytes))
        assertEquals(expected, Magic.sniff(ByteArrayRandomAccessSource(bytes)))
    }
}
