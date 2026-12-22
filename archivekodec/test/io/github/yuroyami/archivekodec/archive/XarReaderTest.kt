package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.Magic
import io.github.yuroyami.archivekodec.archive.xar.XarReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * XAR archives that libarchive 3.7's `bsdtar --format xar` wrote, with `--options
 * xar:compression=` gzip, bzip2, lzma and xz (the xz one with `xar:checksum=md5`), of one tree:
 * hello.txt ("hello, xar\n"), dir/hard (a hard link to it), dir/text.txt (7740 bytes of words),
 * link -> hello.txt and dir/, all modified 2020-01-02T03:04:05Z. bsdtar writes no LZFSE, so the
 * LZFSE archive is the stored one with every member re-encoded by `lzfse -encode` and its
 * checksums recomputed. The SHA-256 archive is laid out as Apple's xar writes one with
 * `--toc-cksum sha256 --file-chksum sha256` (header checksum 3): one member, a.txt, with an
 * extended attribute.
 */
@OptIn(ExperimentalEncodingApi::class)
class XarReaderTest {
    private val GZIP = Base64.decode(
        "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" +
        "y27jIBSG9/MUlveuwQZsIg==",
    )

    private val BZIP2 = Base64.decode(
        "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",
    )

    private val LZMA = Base64.decode(
        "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",
    )

    private val XZ_MD5 = Base64.decode(
        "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" +
        "Wnic7ZbLcpswFIb3eQqGPUE=",
    )

    private val LZFSE = Base64.decode(
        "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",
    )

    private val SHA256 = Base64.decode(
        "eGFyIQAcAAEAAAAAAAACIgAAAAAAAARkAAAAA3jatZTPctsgEMbveQqP7jbLX4kMUW59gvTS2wKLralleSSccfL0RbKdmTRJe8pFfIhF3/JbLe7x3O9XzzRO" +
        "3XB4qPgGqhUdwhC7w/ah+vn0Y91Uj+2dO+PY3q1cHkIZVi7sKPyeTv1qyi97eqimHQptqtYNKU2UW3DsqtzUvVIrhWOLcOy29fKdkTAX53XuemoFCFgDX4N4" +
        "AnkP6h50iX8XMm9K3Z5WXSzZVvN85QiXKRT/A5agMPQbOmN/3NPmMGRybHl9S86Yv7Lj+pbdng7bvGuFdOwqZ4PicEVyOy8ej/suLHmx83r72h0rdgs95xFD" +
        "prj+ChKvrQwJVRQGrAT0PgmrkRoB0QqLTVDeSB8V2RqUCoiJvAlNHbQ3iZfsP3q0Dsew657/YSvIA4eYCBtFKpLlqHgUyBXJWgkjVeQIXkqhEqKJYD1ClIrA" +
        "C0MqOPbBopST8FKDiBnf+En1xu8Gff4D3kE39gr9GwjXRhihfS0apSxg9AKNkYhakAzASWtMIXre+MaiL9BB2AA1ai2ElQ18Svhi/l/MViZfatog96gV8JA8" +
        "+uIdEukEigvJlaghgrQxpSZ6CU2wkTfkqS7l+BzzgncB3X/VKr8cu6y5fojUglHlHIt0py62Grhjs3Db8hBlbR7daaKx7UuLLMJtx+F0bKeMKZWAZbK45pcj" +
        "tXPjObbIS6PhJp/ztbvmzmRzxHxPsOWicGy5Nv4A1/RhJxGU5v4pCgaMM2KoKVOUwLT+7bi+sCVsqqdzPe1TyIl5eNorzkjUNTI1U0jOSE3OTk1RyE3NTUot" +
        "4iomSRgAFZkWrnjaSywpKcpMKi1JVShLzClNBQAxTgYS",
    )
    private val bsdtar = listOf(GZIP to "zlib", BZIP2 to "bzip2", LZMA to "lzma", XZ_MD5 to "xz", LZFSE to "lzfse")
    private val hello = "hello, xar\n".encodeToByteArray()

    private fun read(reader: ArchiveReader, entry: ArchiveEntry): ByteArray {
        val whole = reader.read(entry)
        val out = ByteArrayBuilder(64)
        assertEquals(whole.size.toLong(), reader.read(entry, { b, o, n -> out.append(b, o, n) }, reader.limits))
        assertContentEquals(whole, out.takeByteArray(), "streamed ${entry.name}")
        return whole
    }

    @Feature("xar", "encodings")
    @Feature("xar", "toc")
    @Feature("xar", "checksums")
    @Feature("xar", "links")
    @Test
    fun everyEncodingReadsTheSameTree() {
        for ((bytes, codec) in bsdtar) {
            XarReader(ByteArrayRandomAccessSource(bytes)).use { xar ->
                val entries = xar.entries().associateBy { it.name }
                assertEquals(setOf("dir/", "dir/text.txt", "dir/hard", "link", "hello.txt"), entries.keys, codec)
                val text = entries.getValue("dir/text.txt")
                assertEquals(CodecId(codec), text.codec)
                assertEquals(7740L, text.size)
                assertEquals(0x118255dcL, Crc32.of(read(xar, text)), codec)
                assertContentEquals(hello, read(xar, entries.getValue("dir/hard")))
                // The other name of the hard link points to the one listed first.
                val hard = entries.getValue("hello.txt")
                assertTrue(hard.isHardLink)
                assertEquals("dir/hard", hard.linkTarget)
                assertContentEquals(hello, read(xar, hard))
                val link = entries.getValue("link")
                assertTrue(link.isSymbolicLink)
                assertEquals("hello.txt", link.linkTarget)
                assertContentEquals("hello.txt".encodeToByteArray(), xar.read(link))
                assertTrue(entries.getValue("dir/").isDirectory)
                assertEquals(0x41ED, entries.getValue("dir/").unixMode)
                assertEquals(0x81A4, text.unixMode)
                assertEquals(1_577_934_245L, text.lastModifiedEpochSeconds)
                assertEquals("root", text.ownerName)
                assertEquals(0L, text.uid)
            }
        }
    }

    @Feature("xar", "toc")
    @Feature("xar", "checksums")
    @Feature("xar", "xattrs")
    @Test
    fun sha256ChecksumsAndExtendedAttributes() {
        XarReader(ByteArrayRandomAccessSource(SHA256)).use { xar ->
            val entry = xar.entries().single()
            assertEquals("a.txt", entry.name)
            assertEquals("sha-256 checked member\n".repeat(3), read(xar, entry).decodeToString())
            assertEquals("attribute value", entry.xattrs.getValue("com.example.note").decodeToString())
            assertEquals(0x81A0, entry.unixMode)
            assertEquals(501L, entry.uid)
            assertEquals(20L, entry.gid)
            assertEquals("me", entry.ownerName)
            assertEquals("staff", entry.groupName)
        }
    }

    @Feature("sniff", "signatures")
    @Test
    fun sniffsAndOpens() {
        for (bytes in bsdtar.map { it.first } + SHA256) {
            assertEquals(ArchiveFormat.XAR, Magic.sniff(bytes))
            ArchiveKodec.open(bytes).use { assertEquals(ArchiveFormat.XAR, it.format) }
        }
    }

    @Test
    fun damageFailsAChecksum() {
        for ((bytes, codec) in bsdtar + (SHA256 to "sha256")) {
            val at = XarReader(ByteArrayRandomAccessSource(bytes)).use { xar -> xar.entries().maxBy { it.size }.dataOffset }
            val data = bytes.copyOf()
            data[at.toInt() + 5] = (data[at.toInt() + 5] + 1).toByte()
            XarReader(ByteArrayRandomAccessSource(data)).use { xar ->
                assertFailsWith<ArchiveException>(codec) { for (entry in xar.entries()) xar.read(entry) }
            }
            // A changed table of contents fails its own checksum.
            val toc = bytes.copyOf()
            toc[40] = (toc[40] + 1).toByte()
            assertFailsWith<ArchiveException>(codec) { XarReader(ByteArrayRandomAccessSource(toc)).use { it.entries() } }
        }
        assertFailsWith<ArchiveFormatException> { XarReader(ByteArrayRandomAccessSource(GZIP.copyOf(27))).entries() }
    }

    @Test
    fun anyDamageFailsAsAnArchiveException() {
        val random = Random(41)
        for ((bytes, _) in bsdtar + (SHA256 to "sha256")) {
            for (length in listOf(0, 4, 27, 28, 100, bytes.size / 2)) {
                assertFailsWith<ArchiveException>("prefix $length") {
                    XarReader(ByteArrayRandomAccessSource(bytes.copyOf(length))).use { xar -> xar.entries().forEach { xar.read(it) } }
                }
            }
            repeat(200) {
                val broken = bytes.copyOf()
                repeat(1 + random.nextInt(4)) { broken[random.nextInt(broken.size)] = random.nextInt(256).toByte() }
                try {
                    XarReader(ByteArrayRandomAccessSource(broken)).use { xar -> xar.entries().forEach { xar.read(it) } }
                } catch (_: ArchiveException) {
                }
            }
        }
    }

    @Test
    fun limitsAreChecked() {
        XarReader(ByteArrayRandomAccessSource(XZ_MD5), ArchiveLimits { maxUncompressedBytes = 7739 }).use { xar ->
            val text = xar.entries().first { it.name == "dir/text.txt" }
            assertFailsWith<DecompressionBombException> { xar.read(text) }
        }
        // The table of contents is held whole, so its declared size counts against the limits.
        assertFailsWith<DecompressionBombException> {
            XarReader(ByteArrayRandomAccessSource(GZIP), ArchiveLimits { maxUncompressedBytes = 100 }).entries()
        }
    }

}
