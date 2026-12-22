package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.options
import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.Magic
import io.github.yuroyami.archivekodec.archive.iso.IsoReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * zisofs and UDF in [IsoReader]. Every fixture is an xz-compressed image; each listing row is
 * `path|size|crc32|mode|link`, checked against `xorriso -osirrox on -extract` for zisofs and
 * against `7z x` (7-Zip 23.01) or udfclient 0.8.11 for UDF.
 *
 * - ZISOFS_1: xorriso 1.5.6 `-zisofs block_size=32k -set_filter_r --zisofs` (RRIP `ZF`, version 1).
 * - ZISOFS_2: xorriso 1.5.6 `-zisofs version_2=on:block_size_v2=1m:susp_z2=on` (zisofs2 in a `Z2` entry).
 * - LIBARCHIVE_ZISOFS: libarchive's test_read_format_iso_zisofs.iso (BSD-2-Clause), a
 *   12 345 684-byte zisofs file, a hard link to it and four symbolic links.
 * - UDF_102: mkudffs 2.3 `--udfrev=0x0102 --blocksize=512`, filled by udfclient: file entries,
 *   embedded data and long allocation descriptors.
 * - UDF_201: mkudffs 2.3 `--udfrev=0x0201`, filled by udfclient: extended file entries.
 * - BRIDGE: genisoimage 1.1.11 `-udf -J`: ISO 9660 with Joliet plus a UDF 1.02 tree.
 * - GEN_*: images from a test generator that follows ECMA-167 3rd edition and OSTA UDF 2.60:
 *   extended allocation descriptors (GEN_EXT), the 2.50 and 2.60 metadata partition (GEN_META_250,
 *   GEN_META_260), the 1.50 and 2.00 virtual allocation table (GEN_VAT_150, GEN_VAT_200) and a
 *   sparable partition with a remapped packet (GEN_SPARABLE). Each holds a hard link, a hidden
 *   file, a deleted identifier, an OSTA CS0 UTF-16 name, a file with an unrecorded (sparse)
 *   extent continued in an allocation extent descriptor, and three symbolic links.
 * - MKUDFFS_*: empty mkudffs 2.3 images of CD-R (1.50 VAT), BD-R (2.50 VAT and metadata
 *   partition, truncated after its last written block) and DVD-RW (2.01 sparable).
 */
@OptIn(ExperimentalEncodingApi::class)
class IsoUdfZisofsTest {
    private fun image(xz: String): ByteArray = Codecs.XZ.decompress(Base64.decode(xz), ArchiveLimits.UNBOUNDED)

    private fun open(image: ByteArray, udf: Boolean = true, limits: ArchiveLimits = ArchiveLimits.DEFAULT): IsoReader {
        val bytes = ByteArrayRandomAccessSource(image)
        return if (udf) IsoReader(bytes, options(limits)) else IsoReader.iso9660(bytes, options(limits))
    }

    /** List [xz] as `path|size|crc32|mode|link` rows, reading every file both as an array and as a stream. */
    private fun rows(xz: String, udf: Boolean = true): List<String> = rows(image(xz), udf)

    private fun rows(image: ByteArray, udf: Boolean = true): List<String> = open(image, udf).use { reader ->
        reader.entries().map { entry ->
            val crc = if (entry.isDirectory || entry.isSymbolicLink) "-" else {
                val bytes = reader.read(entry)
                val streamed = ByteArrayBuilder()
                assertEquals(entry.size, reader.read(entry, ByteSink { b, o, n -> streamed.append(b, o, n) }, ArchiveLimits.DEFAULT))
                assertContentEquals(bytes, streamed.takeByteArray(), entry.name)
                Crc32.of(bytes).toString(16).padStart(8, '0')
            }
            "${entry.name}|${entry.size}|$crc|${entry.unixMode?.toString(8)}|${entry.linkTarget ?: ""}"
        }
    }

    /** The offset of the first zisofs file header in [image]. */
    private fun zisofsHeader(image: ByteArray, magic: ByteArray): Int {
        for (at in 0..image.size - magic.size) if (magic.indices.all { image[at + it] == magic[it] }) return at
        fail("no zisofs header")
    }

    private val zisofs1Magic = byteArrayOf(0x37, 0xE4.toByte(), 0x53, 0x96.toByte(), 0xC9.toByte(), 0xDB.toByte(), 0xD6.toByte(), 0x07)

    private fun readAll(image: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT) = open(image, limits = limits).use { reader ->
        for (entry in reader.entries()) reader.read(entry)
    }

    @Feature("iso9660", "zisofs")
    @Test
    fun zisofsVersion1IsDecompressed() {
        assertEquals(ZISOFS_1_LISTING, rows(ZISOFS_1))
        assertEquals(LIBARCHIVE_ZISOFS_LISTING, rows(LIBARCHIVE_ZISOFS))
        open(image(ZISOFS_1)).use { reader ->
            val zeros = reader.entries().single { it.name == "zeros.bin" }
            assertEquals(CodecId.ZLIB, zeros.codec)
            assertTrue(zeros.compressedSize < 4096, "stored size ${zeros.compressedSize}")
            // Files xorriso leaves uncompressed are plain.
            assertEquals(CodecId.STORE, reader.entries().single { it.name == "small.txt" }.codec)
        }
        // The libarchive image's hard link shares the zisofs data of its file.
        open(image(LIBARCHIVE_ZISOFS)).use { reader ->
            val file = reader.entries().single { it.name == "file" }
            assertEquals(12345684L, file.size)
            assertContentEquals(reader.read(file), reader.read(reader.entries().single { it.name == "hardlink" }))
        }
    }

    @Feature("iso9660", "zisofs2")
    @Test
    fun zisofsVersion2IsDecompressed() {
        assertEquals(ZISOFS_2_LISTING, rows(ZISOFS_2))
    }

    @Feature("iso9660", "zisofs")
    @Test
    fun corruptZisofsFailsWithArchiveExceptions() {
        val original = image(ZISOFS_1)
        val header = zisofsHeader(original, zisofs1Magic)
        // A broken zlib stream in the first block.
        val first = header + (original[header + 16].toInt() and 0xFF) + ((original[header + 17].toInt() and 0xFF) shl 8)
        val badBlock = original.copyOf().also { it.fill(0xFF.toByte(), first, first + 8) }
        assertFailsWith<ArchiveException> { readAll(badBlock) }
        // A block pointer far past the file.
        val badPointer = original.copyOf().also { it.fill(0x7F, header + 20, header + 24) }
        assertFailsWith<ArchiveFormatException> { readAll(badPointer) }
        // A header that disagrees with the ZF entry.
        val badHeader = original.copyOf().also { it[header + 13] = 18 }
        assertFailsWith<ArchiveFormatException> { readAll(badHeader) }
        // Each block's working memory is declared before it is allocated.
        assertFailsWith<DecompressionBombException> { readAll(original, ArchiveLimits { maxDecoderMemory = 64L * 1024 }) }
        // The listed size is the decompressed size, so output limits apply to it.
        assertFailsWith<DecompressionBombException> { readAll(original, ArchiveLimits { maxUncompressedBytes = 100_000 }) }
    }

    @Feature("udf", "file-entries")
    @Feature("sniff", "udf")
    @Test
    fun udfOnlyImagesAreListedFromTheirFileEntries() {
        assertEquals(UDF_102_LISTING, rows(UDF_102))
        assertEquals(UDF_201_LISTING, rows(UDF_201))
        for (xz in listOf(UDF_102, UDF_201)) {
            val image = image(xz)
            assertEquals(ArchiveFormat.ISO9660, Magic.sniff(ByteArrayRandomAccessSource(image)))
            ArchiveKodec.open(image).use { reader ->
                assertEquals(ArchiveFormat.ISO9660, reader.format)
                val entries = reader.entries().associateBy { it.name }
                // udfclient gives its directories no owner (-1), which lists as unknown, and its files owner 0.
                assertNull(entries.getValue("dir/").uid)
                val file = entries.getValue("dir/big.bin")
                assertEquals(0L, file.uid)
                assertTrue(file.lastModified != null && file.lastAccessed != null && file.statusChanged != null, "times of $file")
            }
        }
    }

    @Feature("udf", "file-entries")
    @Feature("udf", "allocation-descriptors")
    @Feature("udf", "symbolic-links")
    @Test
    fun udfAllocationDescriptorsSparseExtentsLinksAndTimes() {
        assertEquals(GEN_EXT_LISTING, rows(GEN_EXT))
        open(image(GEN_EXT)).use { reader ->
            val entries = reader.entries().associateBy { it.name }
            val big = entries.getValue("data/big.bin")
            assertEquals(1714975690L, big.lastModifiedEpochSeconds, "07:08:10 at +01:00")
            assertEquals(123456000, big.lastModified?.nanoseconds)
            assertEquals(1000L to 1000L, big.uid to big.gid)
            // A sparse file's unrecorded extent reads as zeros and is not counted as stored.
            val sparse = entries.getValue("data/sparse.bin")
            assertTrue(sparse.compressedSize < sparse.size, "$sparse")
            assertEquals(EntryType.SYMBOLIC_LINK, entries.getValue("link").type)
            assertContentEquals("data/big.bin".encodeToByteArray(), reader.read(entries.getValue("link")))
            // Deleted identifiers are skipped; hidden ones are listed.
            assertTrue(".hidden" in entries)
            assertEquals(13, entries.size)
        }
    }

    @Feature("udf", "metadata-partition")
    @Test
    fun udfMetadataPartition() {
        assertEquals(GEN_META_250_LISTING, rows(GEN_META_250))
        assertEquals(GEN_META_260_LISTING, rows(GEN_META_260))
        assertEquals(listOf(), rows(MKUDFFS_VAT_250))
        open(image(GEN_META_250)).use { reader ->
            assertTrue(reader.entries().single { it.name == "hello.txt" }.created != null, "extended file entries record a creation time")
        }
    }

    @Feature("udf", "vat")
    @Test
    fun udfVirtualAllocationTable() {
        assertEquals(GEN_VAT_150_LISTING, rows(GEN_VAT_150))
        assertEquals(GEN_VAT_200_LISTING, rows(GEN_VAT_200))
        assertEquals(listOf(), rows(MKUDFFS_VAT_150))
    }

    @Feature("udf", "sparable")
    @Test
    fun udfSparablePartition() {
        assertEquals(GEN_SPARABLE_LISTING, rows(GEN_SPARABLE))
        assertEquals(listOf(), rows(MKUDFFS_SPARABLE))
    }

    @Feature("udf", "bridge")
    @Test
    fun bridgeImagesListTheirUdfTreeUnlessAskedForIso9660() {
        assertEquals(BRIDGE_LISTING, rows(BRIDGE))
        open(image(BRIDGE)).use { reader -> assertTrue(reader.entries().all { it.unixMode != null }, "UDF modes") }
        // The same files through Joliet, which has no modes.
        val joliet = rows(BRIDGE, udf = false)
        assertEquals(BRIDGE_LISTING.map { it.substringBeforeLast('|').substringBeforeLast('|') }, joliet.map { it.substringBeforeLast('|').substringBeforeLast('|') })
        open(image(BRIDGE), udf = false).use { reader -> assertTrue(reader.entries().all { it.unixMode == null }) }
    }

    @Feature("udf", "file-entries")
    @Test
    fun corruptUdfFailsWithArchiveExceptions() {
        val original = image(GEN_META_250)
        // The file set descriptor (tag 256) with a broken tag checksum.
        val fsd = (0 until original.size / 2048).map { it * 2048 }.first { original[it] == 0.toByte() && original[it + 1] == 1.toByte() && original[it + 2] == 3.toByte() }
        val badChecksum = original.copyOf().also { it[fsd + 4] = (it[fsd + 4] + 1).toByte() }
        assertFailsWith<ArchiveFormatException> { open(badChecksum).use { it.entries() } }
        // A directory larger than the decoder memory allows.
        assertFailsWith<DecompressionBombException> { open(original, limits = ArchiveLimits { maxDecoderMemory = 1024 }).use { it.entries() } }
        assertFailsWith<ArchiveException> { open(original, limits = ArchiveLimits { maxEntries = 3 }).use { it.entries() } }
    }

    /** Random damage to the written sectors of a few images fails only with [ArchiveException]. */
    @Test
    fun damagedImagesFailOnlyWithArchiveExceptions() {
        val random = Random(8)
        val limits = ArchiveLimits { maxUncompressedBytes = 16L shl 20; maxDecoderMemory = 32L shl 20 }
        for (xz in listOf(ZISOFS_2, GEN_VAT_200, GEN_SPARABLE, UDF_201)) {
            val original = image(xz)
            val written = (0 until original.size / 2048).filter { s -> (0 until 2048).any { original[s * 2048 + it] != 0.toByte() } }
            repeat(60) {
                val damaged = original.copyOf()
                repeat(1 + random.nextInt(3)) {
                    val at = written[random.nextInt(written.size)] * 2048 + random.nextInt(2048)
                    for (i in at until minOf(damaged.size, at + 1 + random.nextInt(8))) damaged[i] = random.nextInt(256).toByte()
                }
                try {
                    open(damaged, limits = limits).use { reader ->
                        for (entry in reader.entries()) try { reader.read(entry) } catch (_: ArchiveException) {}
                    }
                } catch (_: ArchiveException) {}
            }
        }
    }

    internal companion object {
        private const val ZISOFS_1 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM5v//GQpdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dE790OjkefKuUMHmqVToqTmeAP0yyskkj14Nxhhch3qCXvldjXDY9rmQFk7xaCiYZmM4DLGCeiv5f0Vowmsz8TcVzm6hsrc+6DMsIoCmhCm2CCN768ILo0" +
            "H7k3++EYl0zdxLz5rG176vCyikcLJ1i2yVRi5gN6hglUov3bZ3KsspSriNnV0X968FIBKqHd1aBahYytiQhTEUYYS6hywoBQJkiarWYxBGQr2woUMRhAK6Q3" +
            "8sQb8KGxTcJ3c1gSijSJG2PWVqZga3bC7ByhcnC3/Wu4cZ/n/7rQzrxcLpShGnLLkXaJyFgKHWqij4U0QXaTCp2VZsICIx59OvGww4E+p0IbnNxwqRdLUa0Q" +
            "8L6On5yNirucOYl/B25TZ+9mrVYeb0oIttMmw/ONa4yNWEiYj5QqwFeBxGS0QosYj5zRqFtMxmQND+pAAq1TK5z6yfz+BrwhOUMaFEDQA2JTM58o+xY0GWl1" +
            "jhleRi/F2yWcYveP3zVUMnqXELzKNiS30i1CakYcrHSxOFSSWXGOZDIKeOwNLFKjRZxszVXfKIfUddmDp+8X6id+mIrE8zSngScOxV08BryBFyYZNexg5ugz" +
            "c+DqZXhjIQ+9/WH1Gw30/HQaf4XhG8qDxCUfGyhI/H8+KpPPUIlJxje5k/V9j1gWYLei0q43Qev5dLJSQY+i/QzfdAinOogQYQzqjLwZl5AJhxeWpTokYcHK" +
            "17p++V56WC0L1gdDWCtDYCsYStYuon+tXFX7yosb30Aw8pofEXfrGONGV5pG+NohZ6Rs1X6ITF+PY8mEqN+HtXucZwWmUBO8fmfxSIzS33SypCagKoTEy1Z2" +
            "HcS11E9+1VsBM21/fCa/T+3TqgwAv8sWw33maHI8kK7w7ODI0mBajAd2OAxIK4mNuJ6sJDnr6i4lKlRL2c6bLiIK2BxjfBhdvMjPbucpAzPlgghDlZV5tVW2" +
            "4LGp6EEZOSHs92hmSS3MPbTrqd6h0Hq3UCtg98aWKtwGQG7y4bGDzvJ0BES/SR0goTQpVJAsXk9vYODmzgA+7ObvBjHy/H3ZXnIojgGC96+wgW2pKPG6PE9i" +
            "KAKDoTkHwhNKIQCCciiTzD/kS7Urc9KBIpcJCcHAonVajTvQYN+S1/vv6EY1ZzrRPbpbQCxe4ZJCAoaLeJjQ22lLt43CJ+9wN4slJ2tiiG5XPCIuozxSVw/m" +
            "1wq3gK/kMM59BiN8nw0hZK/XJdhZ9gUIA8Zq3lX2WL9//RUTtLugpuVhfPSMUeFhioRfvot8AxHieY/jMtc1i5NXtYKrOdfrn9gDxee6W5kr3dGVlcJ48s/+" +
            "UlDslxuAJVtrXXAak/aIhtH+Gzcu6V/eEjVBqEvN4vkMc6bL9lJnk/JXRKYYR1KGA85g0e/xMA0OobKrby3GrfQo7izAs/DbFN/65FcleX5KFMCtkgUk1bUZ" +
            "db53vG3zRJsNEbMZMuEV6UrZpGQeTJoq9W+9WEzJF/MsFvIpOXEp/VQg7kHPjLsS54kgZwMTEmY/sVrTHnZJBTsrd0Hkz3IbmwLPIK7e1Nl/C+CxvROKMGa5" +
            "Mu9Ooix8gwj7SsUe0nnGCrYDCmi9cee8eNin2xp9PDAkUCE2yT0dEfreDNXSDsLsXenm6x1PrujZFEDNYkuuSd7oPNaa2kPn0zWj1O4F8pHn/UkpALH4cGmk" +
            "H85ymNvDDcXb6Uhtk509gk4PGEc/Z1kg3eJTo6vnXvgQo81nGTdRQlM3djEkc8dwYWUUy78zOh3HovUU5T4VZEBJdWVIrkoBfPyDtp2dMsWg2No50z0hRaYQ" +
            "tWjudskJhuKYBC10zbZ9RAyhucKOKuUQekEmBMi2Mjt+lOqlyphMbiBGLbXTcX7+PXpX3Hdj7oS9gGmxf9vYdcE8oc2pyx/KyZ+czic6Btm357A7ZofDysM2" +
            "aiytJjPLeaWug5rJWH6V/YV7lxAY0HXDPbbkq4zuYhtR5w91M9BT/iJS4vlrfJ25c4xRBY4RXmWHo3gBTGQyiyEkKjhoQJGfuM/Rtx4XlkQE3VbBRv8A8SVq" +
            "9W2Gz82UsKIggGhQNl2QlMKVt+7I9c/Uvqz2p18UX/E6rDd8QjnaqL0fA8l3c4Vr4g8E9TYnD2VjWyGC45rjluQf8BMQNFMnD11BkNSukaykrur3+Y3zPVOH" +
            "wT1NJ0hbewY5mn6HNYy/zS3TSmgfhy4Eja8/bRRBG74kuojvzN4zS4B2Kp8nvF5ZNBK4JOS8nya9KNAHE8NAuRj4qDXdQYPz9KfiRXgPj74ZDAP9HaM+IPwt" +
            "+ga5RYbQLTNmkGQ+lMe33EyxZ6a1muxphRiTHl3VVm0zCKmv0izwy3AnmsgyUvJt4ZC1FrW2PmLwFY6Fy2iAfZu5zChaRSgFQ31RrfWY8x1w9Orp+eZuUYYf" +
            "DFja3F2V4TbUuxwJ2LdCmpZXZFWo/QyBTCNrLZy1hAfs6uIIlIkGacARDAe4WC6bdRSJBzQvc4e9rqV2pZOsQi9/1l99xfoFFoWYj4QKqRrqU0pmF0rfkBsr" +
            "4pLEIITgEABv8DoM6K2VcOQ+51BY0kLYz9ar/hetpX4nwNPoOEtkq8x83WWHXjvBFlBQuuaWwM2mnoZP1VKO4VHY7SxaRyv+WAaqfAOzJBVeaX68IhZDYlNv" +
            "qiv/dyHfYFoslUVdvv7RgTs/ArX8ZHCWe9IoQ80u5TRZq1f0Ie/KaL3LtmngDafWHdkVEuWf/iFRYBBq1fK+QqQjNWIVJZQK+awbTqUT4CLtPPmc6VsOhJ8g" +
            "UM53xgz0TKl55pqAbclkM5MEQunX7N+Ok3QZefTtB+5qEH/Mzn9TZVO3YKWfQevJnwK7s34sIvXkTdU9bD7sSTEf4CME/HoWMLUAQl17JVEUn6d+lHfZ02Wd" +
            "qJgrAuaQkl+5RqMK9/s4agLmPR92Vj9IT8SXgqLnodvmAd5KpUVsttv8VT/PDXclxcdi3DaJd77P1L3hSoLjpNciAYsts/hJbwzqcxof8REL9dgcV6UuoPdx" +
            "lIrbClVnWhKCbSGQVbDLysC9FJoqjxJBjpWjRpQwT9Cw2FiCU3G9SwK3uP5fiJffbaZQMyzqfJ1n9dXooQCcNveUH7dJ14hVJoSiwpADU3wgp/8vxdzDSsLj" +
            "SlibQHZ/YFkPtQ3jrIsFpJD1mS8h88Aqnx+V4GGpgb0miSDc+AfHEEFAU5Ang6Z9zbPqiNBcCo4cp9U/HSBEIPaI8+JkyNmdC/+VmWnv1Xh6v+Oy138SYnnd" +
            "apApTrlldJxcnBfyEa07GUFvwM9PdJu0zModhRt0kMio4nOPSS1mReLH9OUzFpSRVBt2WKNIrbPeIRTEqjJ6tQ9NOAdtQtHGn+n04MvykWSwM9pM8gVaj/i4" +
            "gBW+xjRPoWD7xEI2cSWOrFWPssw15tWyY4M3a+jukqMkEIp2ngVoMiXJCj+RdnKkJxGCv4WFEqcgcNmOoywpA0otDw+fZllWdR4eqbEgdYBHlXzphJrh2Y3C" +
            "5x0LTI7HEkAU1bLmRU0g+kn48EXauuN7XWK3ktV8sYy/eKY0sEX6pf1eKCFV3CLUVYPlfwEVwKubn0axp6ThVeRxG0Q5OkwArLYopMYUVMtC6YhrIxSNbfIZ" +
            "FcLlsx0gTrwb6H+55wBCpr1CRanz8mT9Q3BWU1XFKhE3hy9Z8q+Da/lfYbWqWykqm+VklN+JFCljtm2dvt7zKPzm6blkiBtHikxJLSAEeVW5+OaOA2p//d3d" +
            "849iSpMSxM8milPyiV5Q+WHZogWaWb0JQmPqRfUzkk8Cb2bI8mt3hnv/b9pknIYjJnZxU7iV9NSK7BKTfhyjVGyMbeSjypl4FOhW6mlJoZ8d1x+zV3q0Aqhr" +
            "95RNA1L5cfHpQgNHFGvdibJKrOpZ1VFBl9JrkKhPnMX5d7XCq8nt0/OvW8lOTtqoo2w8uJuu+FKgaO/PO3HaydYgVJDg8cDoxGviFFyAcjRvwnGIK66nm1LB" +
            "A0CgYioett4rGIT21CnaOF0ynUYbGjMV970IudPtHXZ+yIl2atLMdqyLRpEcCuUjcdIq1cDcs2tHkLMeoJVBfhfzkNwMV6xvBRjxSNGUVN/BPNOVZPq0jP4E" +
            "O4xQ3TNZrUJqScXiFRr3B4G8Ts8aIi/7cEgcbnDDwSxezEn+9NjB4nc2lm6ZLjbwl+Qn6dvzmFU2dHslyd687b+QXxvmaAh4aFAzqeotZpyigm0ijq4TJoHp" +
            "Rwjsz8Hgldb0WAYH1lhnjdnJKzLGAveToii5wdtZ7tQs2Fl0u8x94N+dq6NoQbGPhCPTJRzXToMFHaNNgZ4qYmer/IeMlN9ziWdQewL1YFki/jklImGDr1Pd" +
            "urU0ekRWM+ouB0cGw5tx9IRcOxmGMhASOCcmbEVrgXlZZp3hTyL7i91RXwjj1J7OVjHsXDYWu6nfHZNlbtMmokkfDmpcOgWM9psz+uEt9oJl+0fGpvI5fdEk" +
            "2olr0kCbyVwphR2l7G283d8Vh+6ytS7KHfvzYFq3+giEMhU9GMg0Y1o3jlpbWlduVW2lCjSQntwVZJNtNBYys1phM//jh77x3tuWVsZm5cYIabsnKv8v+SOC" +
            "U08WGHapEg1q0tHAL9l7SzEcWQI6omLLq5b3y3vKD9mi1//enXU1tgnq8ShZcjWOtsJKY09BbTueEU8FVxQqnGTrRJdMoVP+0RLs66iSQmbTKq16IwBw0+3x" +
            "tKbvYwRov1/vfT5en6RmXYQXbP1RjHlGr7jTuN9cDx7FMwtrmjJOLYBLyoK4qwk+Hqbixy/FMBayY2dCp3kN+LN4+CNgn+H2muTak+yr/IGrkNkJVxJVjQES" +
            "l4jSLW4C6WMdTP1ngX3Mhf53W8NlRLEbJHXNrWwMwllwu7uk0uLL79qjag/ZIodG1rKyy7CRCMWL4OkkyVc/lULOGvxH6BK9F+WNyrzhRsGmD5Oy2heIGiDb" +
            "9hmGTxUKBrgReFj7WVV6P3sr/FrqzX+jRdqk2Edrj/2uqCr9SNShq80p0eplQ0Xjcay2XutTcz65TFHrnGzn9fsGrvI1RwZLBzBoM3GgJQRXZOTKLTMc/foR" +
            "8RwsK4yhx0evd4oItHFbX5uv11lpopiSy7Yhs0AXLvkWalFwbv6pt6GSmBfyElWOUvsIDiO5EaGBNLPwqp4+nT3o2wUyu6RdDBoNugPCsNEexn653s4q9Gv9" +
            "8e1q4fO/bM1yu50rdoV1UJzf7lCHB3kD1qYraWQ3yxOZm3BaO8QCJchjizOzID3b9dPeiEC1PzQ5dvY0Yto06za+zCAWIxfZfFK6H78f0h5YB0Qxx5AxK4Bj" +
            "vkRpFh+hCFiUfcGtVOz2Akq3FlfffEx+ry03cPJFQGazEFvVMBXsFl+0SMV0SJ3StEnPEo9pskLyOtfaDaL25kOsK7C9sjN5MkTxex2AYsbT+m10YIu43hVm" +
            "9TlQkYdVCo1fe7H6W2Xb8kmaRUG4RlFonYkNqUmqOkafMD89jLpWCZP6YDhfOz7XGvKMOr6cEfiTGujoO7blGRUf9rID8Y9EHlbg8FKlQ2Tca3PjgQKW/ZOY" +
            "w6dHsvIafTfuIL6hyXMIbICwgdvjXtnV+y4s8YCZOOx+RW0FOGjg4rmfr0u3Tl34AbVaxcXfnBlxQNxk4bCjXdxV+NlBjwwLAw6LvLkMK8GQdN50QtbPDQ7g" +
            "q/c2DtlGvWQWADHxcnTGKtfqGpGON2rV9pNkySRrARjfE6pSeJ4EqQvPe1Qg2w6UJoOEEdq0OYD+yTHuljJIct4Cvx2pKdc3H27xYLhWXwWfjmdRLRKAfkrY" +
            "JJuiNL/NUK+Sbxa+3ffQ6k3OVjlbYz9aW6542LiorB0a5FyNz+zMOhIcIKmjrgbAlerZsKChsNzTyVLBsLXK22t4FE2SJzDm1HPn7h8NulkOO97iKMuFMI+f" +
            "aMpVQ4ZPGpITFbVlYO8qn5+8u+iigXs+w6RFLWD/dn/CSDimspCM9Mvvto7Lh2FGghh6M0goN+/0N6/h1DAUovhKfE3/vvGbT7sMe2LGjJLZnA4wCsFrQndp" +
            "L3IkU5hPj31i9c4ojMROPK9kx5j+x3S56STPMm7gc5NojWvyegfzRn/g0rTQCOR5Bm70Mf2yKJMBeBA7zcvHA6yu3SUDffUBevEf5Tl+2WiGoektF5Ph/rOo" +
            "Q5H6sSmkIWhxheAhcnHBMbOlVRwIJnesOrfDdUm+GnisP3aFUT8gsANzRiJCCZe5b2butGhCN1Mnygbi4Z2Il6GPO4zhU+Xr3XuRcjdvnVGw3XiwVWQ9/bhT" +
            "6k6iI8+teC8aN6FxZ2JjdYwsyggyieq0WiWSLjlkxlyjfVIwViQlgc8Rxeo532XJrYSXxiQRJRODGXWNY5qQ+2uC9y9d6eZf9R9sl5pSpkVDpNMY3mut46Bd" +
            "hnp1syXM+ATtqN8wGlkcHPEEbCyOA0JjbAS7dR4A3R9CKtO+GTiZ0WZR4POmngoQPxZaCcQXZQ1PMJnPjTIVsSMxemOuySxdTxrpMUCWMBXc0WgFyXnNYPAi" +
            "1UV2uVGRdqQwdbrESf4xzX/Z9l2Lp+J+2RwP8Hs524n1HvhnVaKVFUkci0gEGbqzpGq7M9H8QsSczzGewdGOQnuDnz80wq/zGvj30kTyTk7kVRDlhcOZaYNM" +
            "jBgRbi4NU+ZIlLISbbPT9xBom5DGGXKUEDJnobjhtI8wp0XDyO3VB+4zNV7/zD4zBgJbN/sNhwKWTcZVm7tS/nQLwKVtXOkANuosx9KREfJ0D8TPk6yxNoqC" +
            "WL0+lLtqDixRUIfDKVcY9UsnBKoehtN64pYnlEZftUrWr3C/iGg6UegFqIfag00sjiNotybmfVtJ6kKcQXyqCXOPoeoV6QxV8EPOXcX5HITp0f9moIZCLcg0" +
            "Ln1Xym1RFKS4ML88OOX7avcqwyZ47moiZi+fLH1uau+5d+vWIHZvQMIIGhqhw8y18aNppapKq5hTyVBuQX4r/wbbZLQH0MKOaB7z6F/mD7Fct/3JDMtjgm4+" +
            "eU+NIgkrOcZQLQ6y4vARgOZzKb+wmcsOG3X6DHEpL75MvjK4FQf3wqMvgZ0elnQhhUcbTebXjpUACC8AMAaWN7MIFfqXw5ypRlkfTu54b/vHkqmEST2U2cSv" +
            "WCJBlkkBrR2+jg5mosRJYO6Z3AtMhPNABdWZ+dDRH0DY8gWm2LH+0FRzYIXLsTKvmDYhXoLx7eU8GaBThvk7PPxvRyTpoVjrr53MtsgrV3U184QijuqanqZr" +
            "dPWw3iwA2y9+L4WAd7x7ww6cXA/gPVq9L8RSoBwdL2dBiHkeEGZydPcuUmp0lkwI8uduRJ7JKdpAqIvMN6zkMHlXP5YIkS291aMb418ItSGEeNkrcS+xhMT1" +
            "H58e/iDQiRy2WB6V/xD9nLIGepUTPhyjgHPqvmr6fNu4ncSVA+LqeTGULcHtXpZSBqlgyV2wZJEtkjQoio8WY3VzLxFt0UTSRNeu8fGxkycndT5WzpJ0Fy9o" +
            "rv2NZAL823L3C9TXQwn8S3/RZvbANtFFueWJHQ4lwf0BdRmLtqKa+mQVGU7fTnDuKKE2kqwzmB0GOeKhNiAkcKFqlQeY8AyZ2MUYMryCGppsITvAKxM/mX9v" +
            "ePO3Ze4DT4Lw0lBfJuPZIz+XpH6SqmzXiHuTfq06a3BqV96kP9cSVZRhOOc5VwuO65DX60dYoiOSvpK7tS4IsT7loQbf7Gn2RsMBrqpAqyoW4jxz+kn0qqZy" +
            "nJQMwFmuPCt8vMIqPQptczh1ARB4hwv2RSez70om2xzJNm2svJ2jtrV2RfjwxquWGqH6jUgy2clMoA8dkPls2r4DBUILeiFXGUAyONckpCKpNDSCS7b9EsVp" +
            "/tSNX+4T9UiXugpwSBqCCWGYehkQrq3V+AW2SyCGZDBilbNIyHYD7Tj0c8dEO0pEeIq24lag0txDnbEwNWG4l4aPIciCdbDPCP7xyA4m2apX1vVOwIXBINA+" +
            "kCq/NUSZGhuEYlunz8KMKIVLLUGkOSx2TbBmf2us2Z/d+bfnQWGCwypbnqHfWVM7jnKcnVLPT9cJ1zicgMxMBzwpfsx1yxcuwfo604OsHcXie3qlH99hNVTL" +
            "w/MhyoPHRZ19sjIEtA0QeAeUDHbcVTDs68WpyovL7YyZRvMjqFAGDcNUtKvt0QiZAAEWW5/4eJ0+vTPKdDMz59ESQ0ZUbh4J8S+1seDHlQe6oD5rl95EmEhR" +
            "sqapZBNfF1HOkQBsOjyFGVZKciPoAQzZoB2y2DaWOLpGVGqc8pfxd6mfV4qDhEmUCP2dNSlVg4BWWavdiqEagKGXXETsnZD1uzOzdM0tep+1oqLj/xvOeXaR" +
            "X9R1OnkYBlHyQ91EV6ic9mVSXbV4oq0YhlxCtjs+TNlzktVnk3s9u3tWtruSnAmLyHHlgK07sdd5fwmYFDafBkfAQcxZ7IiniSLTgLgebDsh0lw3E3d95+IS" +
            "cKZ9zaZ9Euwggv7d2LHxsARK4fxIEa0lbA2PYNKDaVmkTB9H//6tBWHNP1gwg/Bu+CcAAAAAWsAB7EIpIc0AAaYygIAcAC496j2xxGf7AgAAAAAEWVo="

        private val ZISOFS_1_LISTING = listOf(
            "d/|0|-|40755|",
            "d/rand.bin|3000|b9ff87f3|100644|",
            "exact.bin|65536|91af6755|100644|",
            "small.txt|3|ed6f7a7a|100644|",
            "text.txt|106890|06fd5e3c|100644|",
            "zeros.bin|200000|5ce0587b|100644|",
        )

        private const val ZISOFS_2 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM5v//FKhdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dE790OjkefKuUMHmqVToqTmeAP0yyskkj14Nxhhch3qCXvldjXDY9rmQFk7xaCiYZmM4DLGCeiv5f0Vowmsz8TcVzm6hsrc+6DMsIoCmhCm2CCN768ILo0" +
            "H7k3++EYl0zdxLz5rG176vCyikcLJ1i2yVRi5gN6hglUov3bZ3KsspSriNnV0X968FIBKqHd1aBahYytiQhTEUYYS6hywoBQJkiarWYxBGQr2woUMRhAK6Q3" +
            "8sQb8KGxTcJ3c1gSijSJG2PWVqZga3bC7ByhcnC3/Wu4cZ/n/7rQzrxcLpShGnLLfCHxmjF4GrQbhsnO1r/I3NAWyckj54KZkoMGlMJIcVWnROlKlf5yG7oP" +
            "uNDH8wHq0nJ9rYkI3y2n1pAW+nthhn4j6xkx5gLzHpR5PUsNa/p9NjfYDxmSIgWtxrgieqBI9E7Xq75RkKISOi+WOC/5TcJSB/RNIxv2dxgDVjRA5FoP/oSA" +
            "Jv4LXKBspfqbhep80nDMI6q3bGPWzzQ1/SrI5QR5aSTwGJZ1zLxoooxFPPzv3MU80j2aWz0mmuaC+QS//hhd5Xbbwud0m1FjN7FWoeEWCxge6/Pt7ulAEXmi" +
            "IDx1p9DbPsF/Vm5ugZs8SyR2elKCVYsuitWBk/ae8hCd4E0cBunSLta9OQb4ov9cru+A1315rHDrJZjcxZcT2aOugmTxlBdw/uzY5sI/gOSdkpoqygmkcITZ" +
            "xGESYmp/I3mZE1tn/NRTCkr1HCYzbdsyr7c3/gulB+CvabLStH+eZ0fbi4l6JywP1aQ9Otq9uSvd24jqHsOh/FFSRXpmxqoSiXZGIZadPPvtfm/REflL4ZkY" +
            "WLoazV9Xs5UhIB92YDE3FhuC4lieYCo5ZQqjkr2p8v4NeUTXCE83s0czudXYrVlOZOsIxXGKPDHiGwuZdRj0H3xUOvXoqLP+g/CUWvM3durXkfg5eGCmRgmb" +
            "ufr6wEaYIq/lO0EK8lTJrBL3LyyE0jsIrRW1KTmT+/y6WyEYT+7tqKa2y9pnu0l1du9ci+9Up0iSj+0de5BtB+oFzwywLStqxQ18sSF5+AyKD9A5slbOXqC8" +
            "qrkTP8UzllNVaeVBqDGwXWfT4EYSHXRsiChHvXELpC9Y7+Y1SU38brOzbnBLov3BmYCceDSz+f3t9hCjpumRZ7s9N/x7ySwya7FcQ9Dapxb+tUb9zwUpgijD" +
            "hJgdWUqSTpXny7FaPGMvB+7WJxFY2sP8xd6la/wOQ8rPTis5zcEFARBYINd505arsR6mTWJnBaANmo2M5+yMs8IoZWzOtbYVWlttMBOROhag2Owxb2iGidML" +
            "9WMn5p0mFRQAY2kCk38PHGYwFch7NP4s/M72zgscS78ZGa/acIBdX92B9KR31XPFSN0rP7HTt7GrsZA3fVRO9nVFlS61oAGn5sgRGC5D04oQ7orQ7iF5HCnb" +
            "Wg/qRQC6m6K0Lahtls56xcw6OZQBFSD+QJoGRRP8cS+HT0z8p24EtW7YV4In8U6hTdaIqxSYezwA6Y5W3wda2dx2yvD5bBdKwDvW/4smdVdbmIBmo91l7bqY" +
            "o4UImQBLCrtT+zHvyjK5zjTUxLj8ygN4kDH+kaJb4c0msa7WUFywr/RQb1OtJAcSOKBuutAgPgPatVOwtcFyHWg7o5ausfhAUu72z1VI7/78MGoDKHhs1J7H" +
            "sbdOgVVVKxQAvXhPDMjRD4XhABsHS0CbpxDFow2r3/36M+xICKELlm1JZ+OIQYQEuqvV6kP69K7nUH03Da163Hs//SKhhaXLcCF5U1vkngRpeIMeg9X47SSO" +
            "+zox4XPQBSenA5WfUsg54/w5pTSy9GdjdaykiZUlrn0HZzkqpCX00eQBl9DjUAEVo+Fe8N2qNAIT9Glybj7AfjxAmYxZto0YXT4HMlAPh6fm7pIHEN44VjWH" +
            "YRRwQC56tzgBRwAl5qRL/Wgt9eJRfSKTZ5Q6XGYkYtY4ouxEuvNsxieuMJ2/ozBXQSVhUyzjT7oGzmCRYxfeou9kSXtNnkcShmEslSYmMVXV6YLNSOi7Bcv9" +
            "9u+6qtgB9v0Bms4vE8ChR1cV5kH7k8j56KpmWWv53a482EU5zgN8mK97pHkkx/PSijObsBGhfQFMd6Ynvjvu+xi0EJjQHbTN0/Zoae/meahAHsE9dhuRSQvS" +
            "cxl09bC3GrKPL/zdUKaO0s0ckT6NkEnHVjLHAtUJ1RG2GrgWcccyHHF+fimya/hf5QmPXdto6f0QKVtn9h5b343/LBIon46XeokRW0rt2y0pEoW7/Bz78SQ3" +
            "X4h/RfyzDslHqRct0rluzMFao/IgqqOIs/tJbSbbBC+vYBe6x+zML2s3sIpw5u5BYGVQXF02f4h5ueIiooShk9i/Ppa7B0cF6nF4CidGME0U1LUxkgrmijXu" +
            "psk1GoBk7V0STuxuNyFjgSFmw5eB+xK4yfAGgPVhqcESczYeNwalMcTwKNEZmNuzfEv8LdTjBty4vFk3TwTi7zc+jNAMWZrJG9TZjnQ7VqBEStnV4hTWThXt" +
            "axlfkRN5+Nj/Q7LX2c6rcJLcRV7m5q3ivqyDw4TBUfca3gj9xg8ICd8CV/1XeBEoYAe+XStcxjcXe6VRMssDz66fIEiI3V6Wt8c4NpWBqak+BGz8OXJIcQLX" +
            "oVTWw6nH5cCLupzJZBJNsFCZLFHmvNmmnFOvy4SEcA0lbuZdc5u3c8ucYpCYm2upXP5K1O/vDYiKsgIt70YW1ZuOvGknEW28vnNt5bVDCf/9Y1Fycw2NfwFN" +
            "RyDv4db7Flk/0sWLWrPTtIBfbDsSCCF7N180KvNLmyAhT434TQ9V2nsKnPDzKTWIukk3Rs1m40C8yQJJ2lrtt0O71UiPQRyQ0t68kTbES0m9CIBpDa7cLjUk" +
            "RWmGCcNsxAl0EXGi7kiPaGZ0GQO2rSix98J5fXlnj28vTtrAOdDLyB0C/3ulgV0y59Typ1JN6W4LVloAz8lVjcPJ2lxXFwOc9Pptu5FypEOlJ13cF0EezWmr" +
            "P+30+MqxKYsexL3c5AZyL2C/ysTH7x7+UHuiln684GugST+rD0mrzz/2IC1p5/YpBsr5S+4tJuGPa23VsXNGIhXWrlCqcfatkXVoX8IWIwI3JvZzC5PpPkgK" +
            "4JEDVAivw2Ft8mhHSFmdtPbU3nYBb66gPv8gQ5+pveIfEFSmC11JVUEBG8vHKEKOOzEfiALv3TwfjZLMO1tUd1MfS3RVF63XJvW+PpSfMrOC5cG+y2gN8Ubm" +
            "/rpDReINy3Y139DQ2xXFadv/EwcXrAY+EXGECIg3MqYt3zrTuvlKa5yvhQWifK7bXPllDMXUT7b/ZLdPL+uwaMwE7Ejcs9l6vDrGs17hXkmnBgCSIrR2xbGy" +
            "6/96sNOS8LGAu1HDQy7w/dpCVfloD72R+OdfK2rCD5UPN5vKS3ww/xWhdaVPiaFBsFuY7DWp9+a+0Yu0DoMsdH5/DC6V9jN5D8zuqW2yeSy1eSiyTMdYZ6ju" +
            "UUCsJBR5XX9UzEWYz93XpyKdR4ZxGec+QZu0tyW2EZdjFgTXVCgMW2M01uGQMTfEsUQ3tFup+LI3pp6yDADX58CrL/2T7lAT1nZfDE8iKta9dzMQdSXECK0P" +
            "6CZVaB6spJ/hRNvwz145ZUti3XGiAjZvNqxSnHs3l8QV25F7YMWqrs+gAhGjBy3IXIqu3b78+XHMPN7hN//Av3nLioskIhO2YmyrdC6YGKxVx3iUoPsu4SOM" +
            "iaP7NyDL93eZRcIBXwNrLMQujWoX1PVDtXXCvYSgDkd0paXqeLLJkOEn3Xy7mG+TY6n2/EjTcPK8YknbcfU+QSOkyr8gJ7JeVRSBGsPOO77EBixbzCdtUdA2" +
            "sSr20S0XKaTilyEUdiLoswgs0UAwFRFfMu7gWrQEMgxMZDaqQGPv/Y+do2CjqoOoSve3LxDO5vZOGSdBTT+dtDPYC2lUsEWVK3SNY9w/La7fLLBsCeI2YpBx" +
            "IsdT2zLgJouM0VL72Jn2FiBQJCY6llqjP1ijuNfLBv7qr4e5sRxygqwQYZmnGggMIJvjhF43WIn1DuBm73fqrm2If4WDFBxBe4VryKdfCpTQtjXxabDCDcWc" +
            "yHWP+GAH5uyFYvckoHjoK30X0XN7rAPk8qlVg9jysaUeBLjJD9aPSbUX+TJAhWmtHCgMjmTIa0nhoJrFsWvfItswDej+9VGIWeeEDy5iqlfMIZctdvUUGmZe" +
            "LWuDaG2LG9vBB7M7vPIh36usl5IXq11TkjzUmYsAQ6EbTAXs7KJiAGJTQ25ZizdRWx3gqsXYXOOAkQKcaK5sZqhS0GiA+/lHbEagxExL5t7y0WiOiJ2Y8B05" +
            "KW7MWPH77eA+wajuanbaU88njdg18sGmVEvTa/4RJzzqFqcyLXE/25K+iamj5LHN2jdTJkoHlEQ3+fLKxzgcTF73TXWw1YfY3wh2Xxa8PPIteOXE7UYz4VTx" +
            "wrlZYserxhsB1LUKvG+XQDk9bFEk5OecXxcLyiKTUEEKuOlVi6k7kxoJTJ5YsqsF8dKUxbXjiFJ611MqYfb5HazvpcYTPriMQd3c+6/4jPuBUxkQOHIC2oK/" +
            "PhmsCwyElY0vmTeRdrcjQV7psQmviRCVjEnxu/5T7N9NGG89Fd8QhqMp7/OFKfoOqBF8vi9e0icjf5/Y2v7yGVvYuT12r7fChLy1dhsZZuxqYdixk4VljyR3" +
            "XxnIeC1/F6M6CFhsQQIT8KREBOtqoim3LSooLSvrLdDt2Q/Ip7xTuRezaVJOl2++x7s4KNzuMwU4WwbTw3dFJm+RESww80kSTfT8fEChb2yv8moNF+ANaI5h" +
            "CXzlsMS7VKfX7f2wrUgs7F45HUHlaF7iSjQsXS8Ze4xaRo/RypdTSmq23Q6JrI6aMuoVvvFuOVq3WEj3bnyE/C+J+ZimeCYo4GBIDXc0BLlOLtjxch165Idr" +
            "NL1ic4v8PaXqlGXjlaCSs8L/hHdY6Xq2UnzHzSsqk4fFQz1w/8e83QFzTBi4w9i8ewYawwBQLAV3VYZWEsRJsjvaMHWDCxpU7PyGNHdR2PZPqdT6otmLZ1uf" +
            "9dsDwyjf3BKSql3YV6V9LtBCeioaTUr6gOmYrptvyQnJ9h4eGC4ZhWafjcXegI+TWKjt5v2h4+O6iM6sW8sP0n3Yy8w0Hvrff5R9ZDaoqqwlT4xFVOTWkCvl" +
            "o7mgn008GBP3kzDaGPf3xlpGVOVfJTsD6UlrjvGjHIC92IUpaT+L/KuUC2Je0MfW7UFF94OjTmW6YNP6VSHkSFK8XkF0DZHMzVyjV2bMu5nBY/kUWlhiPk7d" +
            "cPeYahdWblKvqIIZYuS5NnesVH8XohvbF5oPur3B00frOnRtv99q6oaMicriyLM0WyXwOGX0OBtjd81s+yK5D0W/Tue5nys5B9JA+IEDd1vCTN50FKG4T0wn" +
            "PdBEABLCLXsKQzOX+tgyd9Q7w8ERZkyP0x92s66KoLfSbIauDpcSCcZrBoeC5TgS2NMGY1VkM7Pu7t9vwgfIUdJty5s9ckiJ2i1ComLklcNyUgEybYrpBoVA" +
            "L3kZAmr4eLgjYq4GebB6s7V860qRE4B/bXOvg2Kh7TWetIjlsPEG+Lz2WQxPG5lifDHAMwXtZbv3E1Gc3L1SSALTRxJrsBzbQjLyOIuPx7nZWK/Wp8zYjDU7" +
            "4NmS7lgliC7JMLwEIKmfWW+yRfKY5iOtxdH07pnHKoW2x+ZF4XvzE8Ws4fwu/2mzTJR4yM9NaX5pQz1gnakG5cnxOvHEeVg8OSEwm2/kXd0Y9BkP1wBTXKwU" +
            "AnmgZ96kCX10rp0L+9zhH7DaRWdtm+VoxYOlOXeAWRxLqSwSDFwG0g5/Hk84q5TuQE1+Pbt8IoYQcNmT+xmtpbzyTaIQFhvMJPmQzN4zfWSCqAQ9ItsDLSXV" +
            "FvSVPlSfhyjeSMZ0suVOSmwOWw7gmSkGuhgQ51f8QRlKCLr6+6mAF2tttSqAzwN3brmkuxQrb7OKzl+XzYE1mdh7X2oD+I3DXSx8u1VynSKCJ0h6jU4K9KtX" +
            "iInR1ax39vANZnzt4tMSGOaDRpfbUJvCCp7mUbndwtfTC6rwoo0YPAxlUX/C2JvPQpv/6mrPVzAldY/hFANEIRBcL4N2kn6ssmddeiRkkCMvbWfFU6cX+05c" +
            "o+aWyJwLfG0hhKCAkzNwBgxk3oaHeJ6XjHimLFXraR6W6M2XSprW0u4n7hU+Zj1hfAdQalKlS0DsmLeXApstQXwncI1cBYrnoDLVIwlV8HV/fIcoREbRJJJ8" +
            "eAbMFqUSE2TtZeiELKYlo+FLkc05BSZuEKI5UilOhSPxPb9JfoAJT5bv4KKe/NspTxdvMFzZ8zabL35Qu2zAgOGVNUF132sWb9BeqOIE6nVUJORFZBZMleNQ" +
            "taWfxcITFK8vWyePvujQ8tq1WUaAY3hyM+vWR9KuQDdeRs3+3wOXJezgvifC/0uLdrwt5UEFXRaMdZkwCCZtPL98xnlZaJPFslIOFzwPAMtNPkrcM9pIRm21" +
            "HzWmGLoB2FZ3E4ureHeJ13Zn7XGsqUpbU2LZpPmZe00i3ligMSgBjwUaxmB5xvSfAugWU5X3mugML/bs/hwFEtmYEdnakFckLE4i97OmUXkE5MCtlDN1sk1L" +
            "K4z47SssbNWDy7vhq5LdR2GiYr1fPosqxswtREQHsIMg6Ru3PJOr1LWQ+jkRIyqim30Dsi5M1gDZo0hLYqk3h1yOsjaiMB+EMFuOlap0bZtLCMqYtH/RdL/z" +
            "nYNBMR0qOqmD/Hj3CQnOSzskfzhqP5NiLMH1FHMV7JL/KwWTrWRNPuRgmO+CzR5sOYY/8MeURMZY7AJyFl0l8M8pbvjkHAp4KlUetfnqWE7btRhsfACKBiVM" +
            "t4mapsPN7e9QALabFpWgcaylb9R+QVT89ie+J2uPMsFDQSn6CNKTSrkLmjZ/aMAno0S6/CV4ANUTHO6B2d5/2Pbik4JE+DctYN3rcrLkRvZU8Ih1LDDbwlBU" +
            "kSKXBd8fsEv/AC5FOXBRJVIcAAHEKYCAHADsNeZvscRn+wIAAAAABFla"

        private val ZISOFS_2_LISTING = listOf(
            "d/|0|-|40755|",
            "d/rand.bin|3000|b9ff87f3|100644|",
            "exact.bin|65536|91af6755|100644|",
            "small.txt|3|ed6f7a7a|100644|",
            "text.txt|106890|06fd5e3c|100644|",
            "zeros.bin|200000|5ce0587b|100644|",
        )

        private const val LIBARCHIVE_ZISOFS =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM5Yf/A+ZdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dE790OjkefKuUNRXkF7ojGrgWjHer7tw9Hg3DAXHALhRAxTC54H7Uq54+1WoxcLVekM3eZYkjFJFDv/EpNQysFe30Wmk7q5BwmrZzjdMlt9dCZy3bE9JFu" +
            "GdZ+ZspqkWMffCVNUJ5AMm+4yxnn1pRcSYu5TwWlo8I0V9ybFy0nO7yvl3wKeJY9LLzM0rVTSovlVuFpZVVfxo3JcDlxsTpfvwGV2vNaAcKXiE0xp5/lL/ID" +
            "jyNgubSJt6zqAGGtRoOXLCW9Ia6LDhpeuwD7dcgp5aNgwOIOt4FENErFpj45nnaqpVgFfVRfeIP1eO7rg4rKHeFviklOvH9lNDKR0zN8lnSibJgc+NmdfyFS" +
            "Mh5AZCWNoZD7HgLN0vf/l+dY9khy6a3J+FsdL8DsWOFi4vvA9xeGFE5kxCTp+rvfNabn+3DaPn8M8fncTbTPI9MIcriusmDjnc7iVqKTDX7awvVldsdaCAHt" +
            "Sa6tZbuII9C6/i0v6IWN+vpb3uXRaFbOEint4M5Vnj/UVg5PW17rJ0uTh1N8dLxrjsI31o5Y9mn5lNJyE6i/0JSgCnvQDE5Z7etF3PPJPz0s8+5DhB4c6g/c" +
            "7TlyNPD998n2X+qZHo0uILcW4zZxkXJw55MFEcEZAhKP+kl7l3UXe9S23C1IIgIDOzTHT6jLJI7uTIkCuXqiqC2NPaXaIqWJ5jxp4/mbZUkxfuIJfZd9ZUke" +
            "o4aqVaS8Cz22Mk8bSzhTdeIArpUGy++bCdD4icN7WQem4vPZ9ds5VGSDtsbgETXl+CVGKVKlJPij40dnTf+cY+rQlmiGdUJEY7ny/f4WaB3rJxeQeR1hYXFF" +
            "/pAB/KBL3aKj8AGqEuELU4c12Qm6aS83lowRbt3yE4e4p2WzuUIPRSfAyaW3oauO2t6qOv3LNK8qT+jGtCGdptU7dpJ6XHpjaSpBMeedej5SeaoyVbWuRZnK" +
            "rlfD6+dQTacNRjR+YpL6WsgsS1v/SmHncNpH85F2oImj7U/etRk+SahXgOyMBmaU7UsVqGfnqShMEajXHMqmGmUxEcrL8pIsQjY56vaWyMUj0jfTL96Mh8Fb" +
            "5ehwpnI/loYhLUuzrXFiQiSafzygROfB0F0y01QjgBzNLP9706XKeELBV0+UxLDlzhsUSrXNlpTbclJ7Qka4l3Hz0N3HuEkamlxsRay7VgavDTZhP81SaZ6G" +
            "C0c2w4NMChnhFw45BNMrxV5Roue71Xjl9AF93J3ABphNmOvEjpQAAAAAhGpGk4TdbcYAAYIIgJAWANORj6yxxGf7AgAAAAAEWVo="

        private val LIBARCHIVE_ZISOFS_LISTING = listOf(
            "dir/|0|-|40755|",
            "file|12345684|66da91a1|100644|",
            "hardlink|12345684|66da91a1|100644|",
            "symlink|4|-|120700|file",
            "symlink2|4|-|120700|/tmp",
            "symlink3|7|-|120700|/tmp/..",
            "symlink4|11|-|120700|.././../tmp",
        )

        internal const val UDF_102 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM//9TChRdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G5zXr6KWg4QtDYrIBvgm3Kcx8tr2nYJJ7FRp2jQ4Gs4/IgwPqqTh2E9lsc5gFy9V1WR2sj75DDhqYutMe6axM1ExMHxlVZ" +
            "E5rb5G8lXth1qceRR5KQUQuUoswyfh24pjf7CzcLDFR6cPimvZyOyshX+I2SDC3EOSS+vbIVt/O3vAwY+lVl4GTgPrOyEFv3OMnuoFx79Br7R7JFXdsofE2b" +
            "G8mwDeVLY2IDM+eoE0kuNqkiZkGPOzWuwEDBlL8uodJewAd9/gG01AFeoDvWKVWpdKO1SJU424F75Svg+2veA6h7HbzzRowwFBZJ8WgKi+lgcF2xjqmqsXlb" +
            "9HWndx3VTIAdmEJIulHvcQmBZI5nK46Q+4Dzoj2B3v6mapPkF94dvnoWZ3t/owK+5jF5fIIOsVuJEIgyHgx/reWUfasUaW6GAdswMs7d1UWAxfgrIpZuK6EN" +
            "nL+TRRoJpQwq2YIRqGB/OfQiH215kEutqCxjt3skHhwXv1o0+xrDDRGiRzoz8pqjcpCCYHzP51APlyw1ZxoIzuUdsSZrGB8YMFSCNJpQ5HmvWmt0zftYHWRu" +
            "Bimb3HBYnAVdwztHtv+39F/ksyY+CsZfDmG9gpt1VkoGQKEl6MOWFURU6sghPFIqlpRKVITIjkzNag0bKW/PYqElgLMy68WEhthqFh7rLYa12NT/4IuUf8Fe" +
            "Jg/ZNzsmvH9sAc/D6WLx8PCgAnWwdYmK4+fSHFzup9g5iiev/dJ5xwgigQyNOvRkivcYIOzjlW1NkIt+M6dCivqG56b+Q24AGLnHu1wh932heeiFH8KarggB" +
            "j/oJVrOTDXxNmHZ40kpbrK+r8rIVn5kkclBaq7ZakVGF1CTATk922IL1CYcZTvCs5vskYO7W2rAH2L9ChQy4ESJam4R4fU3metAXzdU0lY3xFuu3c5mhtLo5" +
            "zWRybDYpy5Otr5id/W+ecHrwkNOBFYyMUKBujemN/BUsKOwSgb7wzDNSL+wFHEa26RiZQEnId6tZ0QTWDhez3TnoAgn2nJM5/27/WuBv8Xkzm+o/OzUSZd+a" +
            "kSuJWCiHLomXCPxX/HkLa6ZtoKb8YrxqFxoE+s0sAlUhFYDRYCdYRmnnx+Zni4ToMJSCjG8Uz/E6Zd/YrLOEOQHBXuXmUHntkOzYWmQu/BavzItxeg+nhPEI" +
            "I3GXMLTebIWf+o24vK/HKS+3hJhN3pj7NW6AJ5rQaMMvXbQA9F0PyPJV6k0td36/CHQUb0jJh8y+2Cj5rIMWymjOzjHNPim54Fk+iHBgQayF/Qd8K5zChZqS" +
            "6K0jnE/7I7xFqlVIFFN7/axBBEMY+QjEx5nM1hG4nDh3wR4/Vu7An0HF568KyBERtTcg08T9altMUakAJsscASNJhiZgCqCA6tw+HPTTgPpxysNRYM1kN7bz" +
            "oga7k4euBUCTw2tyA2/DLnjy4d6B/HXPgfn1uJn8MbGtxsCUfacF6Qjnj66TUKBdbChM4zznh/jKXQUsMI4MCQp71xaB7kP6Ohr/hWHc8QoAHgFz3R0LYNPA" +
            "CiIWddaS1Kqr4kfT3BcILjU3dLpJyfO/t24Yk3+lb9wkEN9N3mS8MHyWmnPFQm80+NOQZvsY7k3NOk/gWdG3wTst7xsUfT608fRcjIuf++0Xa5R136u4Tm+a" +
            "h6Hii2VI8Px586KvKP/gUxe7q3Plu0YhUQjduYMBR1+cog/qbF/aZtaBboVmeXGSUdLKuLwG7bYBrrb6Pn0avLfjCSQykw0sbPSATssQwKF3IxwNdRmLKKKK" +
            "DdWuF4Sztll/SChjZ00QcbRmySFVNXL0i3mRw/k0Ad7fQeZ4cr/uevgZBgfnHbkTQGBGu8XvIFGEkWP7KSummzaUVk/pzPvX56U40urW0PTj7HVDmUS5KfCB" +
            "4tXsQuxN2f7vEu00EdUAx1cXJDfctnzrrr/SyBUOg4JzsBbkg4APY6MdVjsMQZLxtpPmHvFKi1n6WgEICZhSlgyeTuDLXsviqrkdrsU1HNzlErkWB0A93Iz4" +
            "zgjkrnRIjlmqKNQ/lrZn86QCBLiHExZJwAn8aGX3OP63tR7LTlg+qS06Z02Bbhpxet1IW0uuYrxMOhLGGqqGrADY3ekNm81ZxkYaK6ADqHW7nwwKQyLpfSEl" +
            "9E271aAgdhllW9a3/dQTwHh/sKzoohYXcJq3pGB4DXnaM7rZKJcvXs3clHihd+fIs1FlgJv9oZtVE+ZrlCC1OE0dJgUtJmF3qcODArtOGS4KJZ4oG89BshFa" +
            "pGCVp9bMj/prEZmb8LM3spGNkMNYDmZHWy9k64qxKMstfULNqkZOK0AoBzcjbzo3SAFWNjKulKB7mBhLpyHMZPxhIVqW+OttCN9r8AI0qdM03zzPOyt+emr7" +
            "vONfhKNaiiOPCn2mEtZdsLPR9pdPpONLOoO21dAgvE9awQuZ9aFp5g/URegL4TjNKCXUyPPTgXgfAdtuPYyvEU82y4PnkCOQCpvxlNzI5gjXHJwaf3r7Bg+7" +
            "JKM4I4T+L5VmhmO+N3WGo0/pal90ssgsXJw68ns47yL5vDKmJifHEVi8iuo9OWSUb8zg1iGXxMEpj/AbKnRu1jdlPUeFYWoNw+ALsnJsfktXOHLF4v7p0L52" +
            "IOqJkeaPxDchwe5PtBB5h40Y/TAcVt4yzjT8kwchVJWBG6wp5eO4dt6M9kPuM1jU8lqTBsL5VYdUQ2JVKI4NUOIEnfu/zf/oJnoiakUe1MlxSbeNMo0brO6d" +
            "aArxr4gYzft8EjP3ppuoqwjHJ18elXCb28Dr/dA5HMiY+NllNxBTjwXeVPFipLDlIqQhbxV/cIN+s6FX2xDDxJ9wwPxNIq7H9VIogUot/kYwOYt7u58+GGJR" +
            "zJJsluE/gUqXdrx++P8Upt5h//Ww6iU9jgo2iJsI5+px9P+yrbdMsSY6u20Bu9FVylcp18qoB1PyqnRYQRRxkExia+uTubgTA98/98Mwyo92GsUPgtQ3jEiy" +
            "9IBDkfBqb9DxCumlfjlg/Qpzdoi3llestk3haR1v+0uIEGxCy4g/XACP0E6vJiiUcR89jyThcJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj92K/VkA/EJVP4" +
            "9ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT" +
            "+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0d/uUD" +
            "qp//EAErAOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAPxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZS" +
            "WL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVT" +
            "+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Q" +
            "k/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVRDz+yn/8QASsA7HNTp/2+rnwxGp+3jTFucJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj92K/VkA/E" +
            "JVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO" +
            "/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0e" +
            "WyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVEPP7Kf/xABKwDsc1On/b6ufDEan7eN" +
            "MW5wnqcjX+woy4XRlZiKfiqR8id19xnABphNmP3Yr9WQD8QlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0" +
            "zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlU/j1kTYxBaWw7m/BcE1HDNGREaqt" +
            "YB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5ow" +
            "LlbAj4Xzg4HAZcQlUQ8/sp//EAErAOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAPxCVT+PWRNjEFpbDub8FwTUcM0ZER" +
            "qq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77" +
            "mjAuVsCPhfODgcBlxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvw" +
            "xL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVRDz+yn/8QASsA7HNTp/2+rnwxGp+3jTFucJ6nI1/sKMuF0ZWYin4qkfIn" +
            "dfcZwAaYTZj92K/VkA/EJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1" +
            "O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk" +
            "5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVEPP7Kf/xAB" +
            "KwDsc1On/b6ufDEan7eNMW5wnqcjX+woy4XRlZiKfiqR8id19xnABphNmP3Yr9WQD8QlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6Xas" +
            "WeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlU/j1kTYx" +
            "BaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ" +
            "+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlUQ8/sp//LgFiAOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAPxCVT+PWR" +
            "NjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hx" +
            "eFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvnd" +
            "Uz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6nq3kNnbENqRWf9sNlkLYeqniDxfUnghs3ojTshsALlPqIWO37RJxrZZ3cK8tH5" +
            "1t5adJzuW1nnsh4M66pS7wDYK0mf1pHdOimvn1XbxoAHFgAOAJOqiS5kl5bexmqKnAAAAAAASpm0e+2gIHYAAdIlgICACE90tqyxxGf7AgAAAAAEWVo="

        private val UDF_102_LISTING = listOf(
            "Mixed Case Dir/|0|-|40755|",
            "dir/|0|-|40755|",
            "dir/deeper/|0|-|40755|",
            "emptydir/|0|-|40755|",
            "LLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLL.txt|10|3a9f70ec|100644|",
            "Mixed Case Dir/a file.txt|7|6957506f|100644|",
            "dir/big.bin|28000|62c701d6|100644|",
            "dir/deeper/text.txt|9000|7c61a6e3|100644|",
            "empty.txt|0|00000000|100644|",
            "small.txt|6|363a3020|100644|",
        )

        private const val UDF_201 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM//+VCmVdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G525J+J1wWG5j0ObmLVM16m9Rv6Yi2aobxGZL/4bwmRXBaXIv+kwU2G1FG+0LbLKCoLcLfR44nyAOo4yfRxhOMtOcXQ9IF" +
            "YWRmGfoBEb17HnHcFfdVRLBCkIQlyOlX+/IEYXxppXu9Zko+WwoS2vVDDs/0+FNEYnrpp3CTQBIMIXnN22J4baHadLXwCBoZdwjZXqGX9+ZNDBbm741KBA/e" +
            "sZ5QBXmYCeJFUqy5BGQIwdq3cOmEizn1LvdB7eH1K1dtyFRPlVTQLNeg7sBSErT5yZEaSyrKm9vJ1uppXhghbOuPUvNfrdOij9GMYo6dnx0LI/jL09xDmNXB" +
            "lsE3xAF6kHOblFpFXToM3PCJt/0/rHUsf++rnaZ2J5Ti+ljYfYbtMTi8wY/mYtC5YbIoJo1OEU7u+SmhHj1Z7EOdvwQChvP+oZupigh/9bgJLS76ugF4seeT" +
            "dfVBuKPifuW3QJenuMllQDKvIOIuk7t90vIF+URbb54y6CED2utvwCfZACN0A20cIzpD5rfmHBecOy3ggyDPS6HonILI/BfLRxcoTeoQHXlNsQ9cuN8igBiu" +
            "NAm7g64huUCYhxBtM+8g7Nni7qsR1qqTmCmKX8en6IGxAjSImWcAO7dRXZHZGVKkEQ+spu4lR2mhQDoz75jF02u3CjVPX3KuDbKdDoY6Teyg2S+cK3OIGZ+n" +
            "Y7f/M1pS/xCT+HF4WfgLzf+VKEYPqfx83vuaLqxeObSqYVF4fPneig0+Cxy9z4PKeY1MMvMfRRfQ31lgh/WtHkcSU0ebCdSGxTMVN95pSzpGcCnPWvkTDOoy" +
            "uEmwNNgTe3cOLAH/aoqRscq2vkljvLkqLn5MNv2hYhvGVP5FuGqCG8W2VR8zPl7YDArBsuRyjwYrjUl+7TGp8BLzcQ++KgRyHAYwdjkXU9y+lqP4NMvJ4RLn" +
            "Akf3Zh7wRjpw6kNkZSUfl+JnsowVe2q7RN9seAtvpn9WFvuxBOjsod/JjfwmODwYIrGfYfpmGXrpOdB0rHIicjofsk8t7Zv6YMpTCIok/RfrzmttOUxW9Whr" +
            "Tjc7ZxrK6coKYv+NhtYjOKtfZjUZ/YjNKVi/qur17PBP/hA37HrlVO2e8PWfst2Em75oTbtTzODQ/gUjxPjEw9ppwaGdCgiq2r25vOlbmeCeldlKAKj1nZom" +
            "OUWgeZZJ82l1wfIBL9iZxZxqD4yRakanyJN9uSZvHF86CZAlxZpYDqafKB+1jk8uFnDwQYe6BPf9xOrnhHBcasP3Wy0CSGQo9S19oS47dIuRtpxBe/U5y3cp" +
            "MRSkm5uAWXFOJT3yOTodZtbn69d02ZGSzTFUewiusLv67D60YiHoL6UHnCblkSzGWLZ34XbVuhKEYpZRYvnkU5cb3v+VrXQQlsvMm0W3LOol7bVHDY+WYEyZ" +
            "Ym3A0cGhC+WrUKqCQ+1bGKYIPKfY6+VFyotmiTYUwcA647IXVF01YXS7aRHvcO3ajvNnBXo+401zqencGUrP/op2c5NGwqlV70szwcDctfYOV14UMzV+JBTm" +
            "VB4h26Zg5WttF6VUCDNBjZlK9ivJd92gHpat35vgW+jNzpQlL1CAzBU0pe/EQ4h42mS+jahtFGhEnpEuSn/bZylevSpiqWG0eQ5YU6fuZqSILhmHji7bc1XZ" +
            "Yi++oOiV6SSaO3mmuDeATPURaRXDutnoNmIxE88NuJZOdqkCcvkOxjUAGOfgdM9Wwpf/uIOadGN8ekaxa58FSH2fiFRnFr8j5O1jPHEw0ReSddXRVC8Yp2f4" +
            "hev655Nmw9n7VrBrwTi3+B/NVJTQiGEdZzsQ8YQbUashdnUo3JvGSj/6gKIdumT3csGSq8d5nepi/hEzC5WCwtrFEXiqTU+WrqctuN2dNropdWYw5YLl3vsM" +
            "Ip3FsWRVASnAdiEF8V3+CvQKKFsO5Hs467W2bLyuF+hsoZi3vTHXzHcnhBDVUxd9zoyr2vBUBj54NtosZyhNZiyPvPqXrx9wQ5D/FZl1tJQ1xMLcQJ6xTiQN" +
            "lqpXI7164skVRgrrBYQwmRLJq3PZiI9pVnAmPFdN+wJmPch1WPuYqL11hbyAG4I1CtsJlQ1DQe6+UVimR+7tkzfb9IXV7OJJbn7P/wYUU1l7crlmKmj4BRui" +
            "94HQBbqIg//xC1/ntEqsOnNb+g0oLFs5gq5Schbw808vAqinuSRbdHBKTYae0A4upNnNgF8U2Syq/+JGH4zMlFl2vzfrC+rTifU9rAeqacGz1TqFPEmtJ9tR" +
            "OvOQe8S1W4g2pHnDKnDoPE8XxRnsWIVDATlLjOoKf2Z5Yg0jfzutnuAi/bHI4U/sd7rSb4dSLjZ6I5EkHOSCq7NbCnTPH8yAnz8uaEXJx8RzT5vYmmaGgIqI" +
            "9f1a6blmfYJU9+fYNZALGIqMNmU91wWhmFNURc2kJEhAf4ItDLmSeeQvqxRzoUDc3rQbQrv0AD2ISh2qSERRUVTkJL0Euvm8x4138y3Zh0d+fanusYSP764S" +
            "YbDdrfNlTY7AHl8e2VyKSpRcRcCWibiUFzLn0tmIYvWeFK4OY1fl8O6n6JE5AsAGCsFu9cRrEDCPjEEGVYd9iP+UXYQ3Jb0ob6I84gWLBpf9K532nPQah3ed" +
            "WTIcF2pZs8Gn1ms8OkEqNLDslWNx9EDQ6r9JcOW3RD0fgUvGceuEN422f4F/MYOcznTMWSflI50B/xDfkuiM3Ec4LCY0CLHP7KP1Mia1qUmRiJjRWhBSPf6k" +
            "smDUp87k9UXndKlBH7r6SOwvVKiTFiNrjfgqp+6ksvvgrxk+9yOFatFFp8GuU6m3bejHZzYaDdY6C2ypyB73waUSt/+9EcXsFBavYi03l5ihM6ebDmwh/Qlj" +
            "sXtKy0xuZaz+/gvM09ipiULii4tiIjSAinmN8KItgQSOMaPQnuVh87N3pVqBhPTiuBNTZb+4GAkHXkGlW5jP7MaKezE9ga9P3m3KQO3XWA7UM+qIRFWmBB1Y" +
            "vHLB1QwGqGzLDTm7OeGZ7jmCaAlPsSrpmuGC2QRO9NQb80WzdYGuxW9FWjOvGC/bKjuDDYwS0Y1fyDnuYNPA1yUY1gCdvJ7ATJoN/sTlSOk5LVLl8naEG1Nh" +
            "YIc78guO2JQ18VRzqWDLhSLvVx1EJxctbLotxU6BiGVghFBk7jM2fImboNFbw2qorZ0Ktd3WsE5xs//G+xwWPXasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9" +
            "+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZ" +
            "hulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hzeu1ZyZZ//EAErAOxz" +
            "U6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAPxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVb" +
            "BQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVT+PWRNjEFpbDu" +
            "b8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/" +
            "lShGD6n8fN77mjAuVsCPhfODgcBlxCVRDz+yn/8QASsA7HNTp/2+rnwxGp+3jTFucJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj92K/VkA/EJVP49ZE2MQWl" +
            "sO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgL" +
            "zf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgp" +
            "ZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVEPP7Kf/xABKwDsc1On/b6ufDEan7eNMW5wnqcjX+wo" +
            "y4XRlZiKfiqR8id19xnABphNmP3Yr9WQD8QlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9" +
            "+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZ" +
            "hulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HA" +
            "ZcQlUQ8/sp//EAErAOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAPxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScY" +
            "XFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfOD" +
            "gcBlxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktm" +
            "QpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVRDz+yn/8QASsA7HNTp/2+rnwxGp+3jTFucJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj9" +
            "2K/VkA/EJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+" +
            "S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38" +
            "+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVEPP7Kf/xABKwDsc1On/b6u" +
            "fDEan7eNMW5wnqcjX+woy4XRlZiKfiqR8id19xnABphNmP3Yr9WQD8QlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfa" +
            "rfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlU/j1kTYxBaWw7m/BcE1H" +
            "DNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p" +
            "/Hze+5owLlbAj4Xzg4HAZcQlUQ8/sp//EAErAOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAPxCVT+PWRNjEFpbDub8Fw" +
            "TUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShG" +
            "D6n8fN77mjAuVsCPhfODgcBlxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DL" +
            "KmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVRDz+yn/8QASsA7HNTp/2+rnwxGp+3jTFucJ6nI1/sKMuF0ZWY" +
            "in4qkfIndfcZwAaYTZj92K/VkA/EJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7" +
            "gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJY" +
            "vul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVEP" +
            "P7Kf/xABKwDsc1On/b6ufDEan7eNMW5wnqcjX+woy4XRlZiKfiqR8id19xnABphNmP3Yr9WQD8QlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulm" +
            "Uli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQl" +
            "U/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/" +
            "EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlUQ8/sp//EAErAOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAP" +
            "xCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpAT" +
            "Dv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TN" +
            "HlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVRDz+yn/8QASsA7HNTp/2+rnwxGp+3" +
            "jTFucJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj92K/VkA/EJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1Ir" +
            "dM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2MQWlsO5vwXBNRwzRkRGq" +
            "rWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vua" +
            "MC5WwI+F84OBwGXEJVEPP7Kf/xABKwDsc1On/b6ufDEan7eNMW5wnqcjX+woy4XRlZiKfiqR8id19xnABphNmP3Yr9WQD8QlU/j1kTYxBaWw7m/BcE1HDNGR" +
            "EaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze" +
            "+5owLlbAj4Xzg4HAZcQlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U7" +
            "8MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlUQ8/sp//EAErAOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHy" +
            "J3X3GcAGmE2Y/div1ZAPxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzf" +
            "tTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ" +
            "5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVRDz+yn/8Q" +
            "ASsA7HNTp/2+rnwxGp+3jTFucJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj92K/VkA/EJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2" +
            "rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2" +
            "MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4" +
            "WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVEPP7Kf/+YBZwDsc1On/b6ufDEan7eNMW5wnqcjX+woy4XRlZiKfiqR8id19xnABphNmP3Yr9WQD8QlU/j1" +
            "kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4" +
            "cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfxK5OHySwGNSuer" +
            "LYHbmt09Cj9+ez6fD2NBh8+rg+cmI6j4BovZ9X/WDRg2JD0IkSoBSqm0mFT2XpSosu62Mzwpn5sMAqKIzw7n7uyDrwZq2y2XKm8CVKnxPEfJPXSdxmocjS4g" +
            "gRKZS8Ek9lTwiHUsMNvCUFSRIpcGA1/JcDsUwDI3mKUUyfXv9YANlAAPAJ3Vhxxs9kS5da42k7c96wAAAADx2u+bD3oJFgABsTmAgIAQbuuqlLHEZ/sCAAAA" +
            "AARZWg=="

        private val UDF_201_LISTING = listOf(
            "Mixed Case Dir/|0|-|40755|",
            "dir/|0|-|40755|",
            "dir/deeper/|0|-|40755|",
            "emptydir/|0|-|40755|",
            "LLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLL.txt|10|3a9f70ec|100644|",
            "Mixed Case Dir/a file.txt|7|6957506f|100644|",
            "dir/big.bin|28000|62c701d6|100644|",
            "dir/deeper/text.txt|9000|7c61a6e3|100644|",
            "empty.txt|0|00000000|100644|",
        )

        private const val BRIDGE =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM7r//DwddAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dE790OjkefKuUNdUG7Q609LBi0BT3LYTAYxkCvkx4ud+5Fnz4a+a/X4NJa5MbTEp8EnQ6NGzG8MMMuVFPZjPwFvEnPRIw1A8e+L/QjNbsJYLiosBrurnfh" +
            "F2YaAQQBJXb46BsFNvNUs/papGeR/1XQuyDYXOHrAi/jnRk0ABVlxh3L0ZVyN1j33m3BGiY4nCl5VOTCHkCJVd6U0EfeKig1da4jzBD1su1/U7IyI/uMQD6b" +
            "Pgc58G/nYjxVPIRufTkfbwJrZXgK/eXTk7pU2WrUY/WYskkgm9ANT5/lyxEGAAo0e4NlDoM2mwKZdFqM2pyrRlBwHc72hCjuyOfJ7mm0Uvfd2iiTmb39Upj3" +
            "3zW7cearLP/Rwo6eS69n5o64cCgZYLt/rjNmPvvGnDbJcCjhpWO81DdWQqp5sZXfMMZ1eg1F26FBK58+NMGTYGFsOnwDwjbH/UqU9hwk2J80J3hxlCD1nzMa" +
            "fCwZgZ7wsueJ5gJrwGUIaGgBb/KNnSBENUVNl+psR8FLuTHuVJkNMeMpI8wF3JFq3AptF9oAquEzmE/P5+hfbaa0zDyiOXh5JO+wJ+OQPV7LDUrYCXJyGhXh" +
            "0K6FeMjBeXHt0bRZmTD/VSVT2H7WxlqEx0w1yJXuWjmfxYsJ9rvqg1sOJLsHWWrNy4R/SyPhZBB3z0SP/k97+8SLty8DIgMrO67rwpbFx8oXy+hXAxMC5pjX" +
            "gln9vLM1y4zNgMbDDEBFN1P9BoSQ5EN8uj38LJXQ2W+PNk9nxjWFQDghKhX++zNQsTrhqGcgs9gOWzeaREuyNOlN2v28PM6L8qIXeeS4BVS0qtCuN4wNCs5L" +
            "Ow3s0nbDHKxOac2nYqcwUKCJFEhNZ2P8aMR3+FsnAB5uPPCU0Gv0uXzI8VIcRbty9aKx5yGOGYBsbrGTEF9q/rAwANbJkEWwPElAhKuVEnxzbcYqRYEbdWjI" +
            "rwcOFSjfR76rp47Oqu10P1CSf9KBdDin79CWfcc47KzM+zPxmO0zQfojVhW0stihdSATq9JN2oovL48k4XCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/YYB" +
            "6oHgGIfyX8HzwHUdgAV0P+hLDk2/AD8ojhRbz46TMEdxJwFzmjByPnvmCKrWupvZWg/Dx85CW6jxqR3f4G1kLJ/ax6vAuw4wMl82iAujozsECKkgIYPPBipQ" +
            "sY3oUxPnqjzvrErwLDSjzML7DMMKWwcFE40JLJ7ULLliqh/ICTGzqfM2160D3qWO5tp//R299+PXGHslIUQ9Z6hUzUivLmF36ZQrVBiJSLbWOvTTaRECiwVG" +
            "jVSfgOEeX6SYi/Iz88hFMzzF7s3rntIl3m274lKHwFdrTaf/SRQZ+g/TiYTknApxyJsea879D5KLYsfjLA/XSSGpPppMZCibAsV4EobKnmmxxpSRqlCsA2rI" +
            "PFqzM7U8BUHUl+DURLXgVlWQULXfh57kHpc/92EqapXspdvljXOFU+zqyRRNodL5XEb4VOBPrIqBar5FhCZE0vvBqABF6QlwzT8icXEqCay48xopufbRJZKK" +
            "krlrdP49XbioWySTeHl2rEJKMNYoQLvA7RraqGnNjGkwyV25LeDUdE/vYjw5lWptwqYtqORU0kA2w4RptuJXMqBf9w3e4/3LdlMasvZsMY5qT8bVaU6jrmSO" +
            "b6MFScVroML+qt2oAqkDC0PTGMsVnPa/loTjIuXH26o0f/bIoq0/X8cST/S+l5DU7sENu8i9PtN/756LIjvt6pTV+h3P43S2WWj3OikwF4bniKx8l97ipNPT" +
            "3NqTZA6/QbsVa3jCNTL8IgjmL83fef+22rnYZFgOcyAv0Oq29cEbVerGyT2/g6RWV1jKV7HqInPmgQf4nsxk3meQxBykmoYOl9nEXX4XTVy9M6U14Ze0X8Vi" +
            "8N7E3hPxVd4CMXQEcTEAv0DdxJIUN8P7q5EVtt1WhPDsxjpDxDLXVNj9ZpEfA6k8C51byjfQf1vB5MVeRr+oAbbR8MUdoMFnJ194y2ycydr15j+wVeAPMn8i" +
            "pDj5VWg1TteJfmRodr4a8HHAWzlE1E16495eCHMWihrWx6q/UUqw7muLzL0YUtYgZDt2vQIk0810UetI4Mr7NKNwLKB1hfFdWocoLF9Gw7gs57s1/ML9es7I" +
            "LmFoYSOVSILs4Aep0cpdHSlEeXWk7Oj/R+d/k/heOKr7DR6GzWRSxTZozD4ETFaip3cOD7U5rcOHOccWCxxP1GQUDVAiugr16MmCF5K4ZFFPjtW5McnZY7O4" +
            "rF6ASeZWKC7Akvqm1knByCPiS4WHqtrrjYcHLQ5sHU7c3BdOHayXWWKaSrOqTIKCtIyhi7JDu/dESrXzSmpe1UQ1ZR6qdGkjviXpWgauCn47QRKDJMGcjPK/" +
            "NhXEm4dffxixpBHHgd06BEkz1iK767Xy0O/aDrcD9vIyiZLrnLGbPlcYfYHQHUgeId+EwSCtRHBeXIh44I6wUlbHoV+dySEBtIp3Hbhk6m5EeTd6me7WmTDz" +
            "p76GBNIZa6aiwWnv+zeUTaU8LC7qHJFMz5kHRLNdmkDrCqW3VirwCRX70DwNlhj5GCPSqno0zpOaf2hPZfcFSqtwWtHMUp5rUhVGpLKS9+juNC82GG5HYeNK" +
            "xUR4cSgulkbuq9Zo3sgrpsijCXTyD600HtM+V7maMoyWsyQ4dXQstpRAHO0W12mt2u7NrxCt031M5e35g4WcGtpKxSV5Zg8/vd2aYpZmO7fdYIlf6cqYl0fj" +
            "otkZt9b6Ej60eXG+JvflKrVtvTLL1NHXJDujCGI3Qrg/bebTU0H1cLp5yAx8ZT4kFaBCbSCWW6tzQ6NxV+ALcH21YZhIoDQTmY9ixE1/d0Ur8D04cPmRMPHG" +
            "3r0p6si8ccPpQhQwq9fYbNC3yqF7Nr9qcfLXipuzpIfD2IcpncyCLm4oi5+hWUIpY4qrTFtD9nla8hs9tDWlQ38iogjS9B1c9IRaFllXKfTlbHYIsmni6twY" +
            "KXO9n1LcBA8FTIg/bRFBqUbGBcp8k+ygYhI0LqEYVfArgY/qYaN9MJYiMcvV+TjIk+Gfdju7r8S40cs1DTUjnmEHFMlRdt4LFjy2Ay1a6QEzkJ1LNOpBHNcz" +
            "7lsXLTib2PbqxL4qOmqrkvNJFxz+OC6xtPeIAgGznOcH0gONpVTHUxUkbUsborOeGDlUJYpjzPLSnRlH+B5fGo+HnFc7LwWKFjtt/1YM8Dg32l+nXrHbWwZ+" +
            "rmrUlp4rnpjLcYjUont+5nGsfb4gJGmdui9g7nkt+t7puXF25GtlohnuRw+HDDlhZFI3nQKDZ88LceixyMDWHi95/j9ThVKxLrdpN6qzYr32L5fTT1XNU4VT" +
            "ykTMn4Ujl1bJnTcgThfpmaTh6WDlneOLsrBO5ZwZogHW/W1OUQxchz8KNeO/qlPds0lLSd+IdffSAjkJOQm3pDV71Ns1oVxLhrQuw+kbaDWLFY0uo9jjjLtY" +
            "QiTdZHzEQnI2L1ksMfz2QVQOOeuGBtCfdBUEnsWnht3Liko1IuJwME+bZJ4z+VKXC25/nfUH53CHJQzOqIMECfJmmdwO+7eVC6VO3lCNo8+xI9k62XM80r2u" +
            "fWpKHd3tS62gVSa/MzCrz0lmX94cW+WWqMAiQ5xd6N+wm1ClAljLEaDGX/+eOqtZ0NkQtdbc3FJyIVhuN/oQ2BwWJ9ydBQ7ApfASWXo7ITJNXTL/GGDoOJjt" +
            "JhQa0KsVU2yoi4ZArkGuziDkNUGlokNAUJk/O6/POCXQl+cHM24ALLil3JUDPwsd+QPQY9EGEo0l4xnYiSmbnvvCrvx042/3ep4N60f8jAPJkbBYUl5qwmc3" +
            "Q0AqekHsIpXs6d/3fMgiXAN0wTI5pZrn3EVyUhmetEhPenlE24QcZk7gnifvWFsbUmIP9hRavZsyfLdCDRdFx6ztVc4tm4nsThaa0syaZI/d1+CbQVsaq6q5" +
            "Mjs0PLTYyd+kV/BFF+hDsJ2HhbphrucL5jRFcNYyRPIXVmrmEzv/r80QAHtA+pSW/PgZ6zon4dKt+YqGF3j8UF18uLtmYyv35WUWPw0iqToQbWVoHhyF2h0O" +
            "f+ebxBgoMCTcSuNEtRh9qcvJ4QYIRzgkiXxBZeYHh3HvJiommBS81MSlGdX8H5fY9B9kw52MqmE7pCXSUUVlsYnouBewI+EsDVmKaYpEf45D2sqd0uI5Igap" +
            "x5dCIT5lAtWHH/u5KeikMPkkj+0zr42N8syK6sk4CpSjERfGfu8i2o71aviIVwCjN+qX51Ignos4G7ziYc12ZzThfzhcposMZyAbvXOJEOr0XlgURk029HAr" +
            "5PjankgpSJx959/HAHBhzQQP0MzI4IVegeGrWGk58eQTnX2218hUx8PvjFKvNCqnT5isicXkQTI3hBk+eYTVqWmT7RwAjalbTVrkmEuafDbKdMH7YOZxW5H2" +
            "kQL/p2iMnXv2DK4r03Nzh+s0ZRN00NlC+/vK5fUHB1Hl9nT5TwjLNbXz+YBS7mXeyC1FDkdKAhp/2hwUXoe8rcJW4sFNOsqTn0ZjEASlY9cQI9dJfYPI9h09" +
            "rOVOO9WdlJbgASb3qcVGNX1OAoALz6kt4bDQnprfrvT5GLu8VMN4bwulRxlmV8itugK49KpbX9Nrg7kAcOdzkUpBMU6fAwzZbDmDLpJjodbX1O/ckAXYNQpW" +
            "YywLz49LOYLDObmgfRpvfFbu1dcEcBUECBPjhsUcDYTmWlnQNjKe26uLENatiUT+DULh0t7whsGnly8AQSS4Fwb7e6wm11ynVGx3QuLzL25HS498GPZV+91c" +
            "mUVVKWKjcSjSkmJc2ofCsrd8FnvnAcIpASnGuYFRn1NB07wmHS7qP7RDtbegZvIvJgeTAyqdi772wokMnLyjwlXFSKfTv77t+Dp6xX2JzM1LP3n+t62KxGrw" +
            "YQ1WVlUF0US16Qm/Kpy0AR41rwqzpcQQkbsmPkX+n9pGgPgXe6P06eJjljH4xr3MeC6Xo1TdQqKPiiIsFiZvF5W8Zz84/U1FQeHtzqQgVvNBB8C/MZwyku+E" +
            "C+txz8seFwAAANPhThnZdwXeAAGjHoCAOwD93NOzscRn+wIAAAAABFla"

        private val BRIDGE_LISTING = listOf(
            "LLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLLL|10|3a9f70ec|100444|",
            "Mixed Case Dir/|0|-|40555|",
            "Mixed Case Dir/a file.txt|7|6957506f|100444|",
            "dir/|0|-|40555|",
            "dir/big.bin|28000|62c701d6|100444|",
            "dir/deeper/|0|-|40555|",
            "dir/deeper/text.txt|9000|7c61a6e3|100444|",
            "empty.txt|0|00000000|100444|",
            "emptydir/|0|-|40555|",
            "small.txt|6|363a3020|100444|",
            "Ã_nÃ¯code dir/|0|-|40555|",
            "Ã_nÃ¯code dir/æ_¥æ_¬èª_.txt|8|7fb6d67f|100444|",
        )

        private const val GEN_EXT =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM9///D/tdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G525J+J1wWG5j0ObmLVM16m9Rv6Yi2aC9MUM+kKY0tbVGpZMwCLqRl4h7l+TcSxYu3J6BRMJh8EsA1O/bOvorUCdxPHQM5" +
            "I/E5dxNDo6XX9GWpChz6lBRNJreIrbvna/GOWv1whBZRRguHATsjHENhfT32XFnk+BG/ygGhDetuHwwLQuu0G4ub6dMOWfZx7ANyBfyLbmTCHg1aKkXZ1yp7" +
            "VzYmPlyd/aHVaJmC1c2FMRZXKlXSegEy/CJZKqW+eVryapctE4+9Jsz9kglVtQWeNsnoTJswAysbLM7d93QDZTeL9VcFlVcCkEL9XKb7OPZHbVCA8NHuaDtM" +
            "+YZH2WsvNlN0toqZ2xLPHUj7zQP7eISMT7lfvzDYwr6xI5AqjpqKHmnl99MguT3qOG01yFL7UcYqByHjAkU8eJMU3SnwNO68RFleVZ9fMI570kARUEdzLjDh" +
            "joHxStFTZWWHA9POckP8XoGSJFoT5BF0mg3uLjVbmRc95fijTtgOe/YolLrg5qWVMMqWrfJnM4U4zfKtr0u8rN5XsHn9xAlKDm+df010rCC86OQnLdGwP1wA" +
            "j9BOryYolHEfPY8k4XCepyNf7CjLhdGVmIp+KpHyJ3X3Gb9kNRspbG99R5oLIALvdAjmTbA/rR2DsOB3RCCElt7R/r0WyO0Yv20HMjBmZlAJtswG2pv+J1wU" +
            "meGgUIyX5akTyMg87roM21ZeTRMn+Gv9TDPdbcTkQFCXQoFHyEBfA8o/4mO1t9/yynuQWePD5nzbygiJUzJpNRKH4R1w/n7eICACh4zbx9ozP6Zpxf8UPgMz" +
            "0ErjEdjJx7QYSZGy1fvmnB8NNpKQKkdt/fX5slX/Ob4grCeSwJUqWO+LXwMdXgFsUPbKdTC4vmVlP8IWb7s1telrXn+EKpwDLp8Z26CiX+oCf1b5vXiGc4Ce" +
            "LSyEu7SN75vgCVK8nEUxg9iUunRCie3TH9bxdCQC1xTd2rQ6iGXb7r0wl/kSOcUy9SdJn6776nT4ePhrI6M23rqwleU8FEzNW5qphUoWs+JKZdmo7un0Dlux" +
            "2wWS1J7jzt3tTKLVneKeKeqR+AqxqVRXRX+Ctmuc78yq0YSEt4jZ9UvcqpIBkxpOwh+zeKJEMn9NiQ+xlNrQa8jlXpTo80RKQQw5UKoqeUk2GAp/5o/bkbaC" +
            "i5jJOtLOrzsAOBs6Huf16cnvvely32yp9d8ijWlC6uNR8+JdHgSje6DPP3D7kZhaF3A3UBjjF3RnTQyb79VjTgovkmzasMkuk8oSQ5iE7F+RaPx2pYl7U+kF" +
            "rcXVp5FSqk0LBTN/1wisJnTHKkxlpW7eKp7TrsfzV3GjsIM43WG+rD2y9CDwyUVt3yh22ho9lVi88EkvxaM8Y6qvdrom8/PLplnSeKu43w6ZKTMHQ6Q9g6+C" +
            "cHVCOSM5XQ14sylPEbK1nHmilQaa5wl5yxHwC0gb+r4ynqWhTtHDPoQRy4NdG56gaK1eNF+2SDBHNV2fgfqvXh9rWyiOBdq9y1n9FROsGt0OMg8p9pB5OEkg" +
            "GkiXcelLpU9mmAH40KJuMhgjPnxJvoszLM7LlVkZS0KHmoe6eoTLr6EsNuB6v7MY8JUtJJdsTq0mo51z73cUm++x7lkEmN3wO9gP6ZgLErgdHb6bsKdeBcO3" +
            "vDGzsZZfqa4+4dMFCIyWTDydulcGq00JkzsGs0bP0Q+0NMKUE0Del5waGS0BIQdcjp4tHKLzvkb/ZQ/rWpq4BPL+xQJzD/EBgOix2626DVflODQvwc1x3WLf" +
            "axYdureapNMhNuaVou7c9ZXlSntdp/zd7AsvoSkBW8SAiuRrk0+ENXbKuUeowhGJ3LwTzwYWjrlrGe5YNrKFkcdr5tyItb8kqkSToQqAVqy/xS8CTj36wFwm" +
            "+c9pMN93lQXR894HzhyICCmMtOQ7QvvOT2LNO/z84/bWiyzK+TP6uyyqRaY1XSqu1XD4zGdl6gmCadG3Je6arLpa5oK9nCfTURs5/vd8t2MXUy76IOUQ1TNy" +
            "GPz+LXu7y0KCU/XxHbQk4+bN9vieIcwSUJH3ra19bbmG2nzihzZJI1hABLCvU4Huln1FDgFo4AvG2WFm24zOQJ5hIOOXnkKmFEk/T6LTQj0KtCO2eLlI9anB" +
            "U+VzZEjtBWNVISg1KS3uMwMANA/8ZQcX6bgdReUoCYhAE2j0GB6/7/zt92QA9DRRCIXmpAv3TMxRKLCeNMwutS6HwPnWwQscykgoRTcxVl+t4PZ+qXEjNJEV" +
            "DdS3YuMCji7B4soNWnWE8L7YZXM5vJ3GhQia8YnW3TLxzeSz72VUL05PAGyPhN+7ZkhVlP3/54aPBvxmo1i6CJ7SdnzavmxAStWT/Kw9hTPH35KPH+XaWovV" +
            "mBp44MubM3Xs9bYiXkRVfWYkHC5+QkyJb1ZgdSNKBSY/uBtb8cx3dqpqTUUYiineDPkOQKQ90tTvCGDuSJn3ahqrTA4FEoXggFGb8i++xT8Mfwm/sPND3Ta1" +
            "gezXWHAc9Xdu1oqitde7N2EMvHiiyevgQmDhy/UyA1WyY0uWHl04NKnICAh+GQ/Bb7ZFe9ZrjK76ExsQZlmaiLhbIZAK5lj60yoB+3uS3xX0khR1h7mYQuVf" +
            "+krfjVbOGDluf9WGQupvyqTwzd2hnlymHsvUsU9Q7WvGzapbcMDL+xKm8uljDzKPiTNv4/oLKE6NXHg5MbGHxpqLNhtzZqJtzyTRf/pdJsLojQzL4yb058EB" +
            "zOx1miSF2DBNweNqtHB9c/Z83zr3rUrO/D5AST16o/Q4hqTe7gzJGasPh2IB+rJuRwQWNfmD2eSWtGr/DUYUGyFPna6V2BJ9Ew8I/WOHVPk+9p4LhZyx27Hx" +
            "Zne2crr9oOIolpi8wJwn2wG6YJLroZTfbrKU/JEO9VVz6uC6gP9rFJXMTRzF5f3FidggRkDOxryklYuNC38Ysa1n3Xpd7bgnUlhrIcPaXTj+NbR65sTwPUH6" +
            "8p+YUHowtveUoCWOHC/zObwrlAbvE7QibUVmrbf+9BVoTNA1s9EKoc8f/0C1h0PpgwbCL7nuZIWbQ2U7ChaOrtmRO3NQwOF/ElJVEn0aDeXdq6Gjj4gFgdWR" +
            "aX8QvxRmLtlU2Yqtx117UdjS8nB6z9/B4VKIWSX3RGW/AJsDxAln7w5SK1PMRjvFNe/dQFVYRE5eb0RuIlxY3c0u0l3G4DbynhGMHBioMvAG26cZ3orypAiD" +
            "6s79ulO6jvvZlgF5tQUJXEJnXNypBCF5SCI95ivTPVmbk/o7nFGy3ycPCJA+ZGvYF8rRj0ZWeOAnQzPBHpS2kVYDNwsj1YmfD+PrjsNr96UFsjollug29cie" +
            "14N4A3VFMQzKs1n3/Mcfe8H6O/QeFYepqHSdCIdGezijFiWFTIAub4KKg6JlZxYKNZYxX1+P4SYaOQVhufNqKy0oXYMOP++WeTL9iwWjPJm0O4KzGmTxp0Mb" +
            "BuF6mciV10tZ1jYTie7E1GU0lrx11XmlA7azFlb7JRBeaRcitycYWyKD5xStyLVACLjaiAyNvjrFI+lGAb0CyjN/c2SEdRwKHfrABdWc8ZtQ3UdG43ny0UhK" +
            "grb2Wnn0cpV4sctC2w1vmjSeMrYVrzmX1eIRa42kc+FrvjfUQvqLAe2evNkNCCiUtE3ulJd9n3gL6yc6YsJGFUgVvuQidVSJNSyISuPrR6GNFOtTCrM7Sgxj" +
            "gMNxGgViUCTRf3Wl4TW9gz/XkWFJGJsaBWog39hAspVn4ljekqHt8SodqU6gGlFEDJUQoyMw0RFu5TU+cGFZ8NCPdpyqqYhyV9RAp+3y+HBwVJJvWDTVE6hx" +
            "epOgc2aWBAzhiTUsZNK/cqHO3O4beWzpFAUGrn1hAQdaXB5R7TKXugM+G8ylEEdNSyzVwKxH+GW+icrPmdWex5zLPqXIF0lP7TUd423SjdHVzrEnJ5VMCthc" +
            "ZpRPLQvTi1WCbwlidoB1vrFgNe7T+lMy3GRPN9f/4IJ4UbkEGGL88rouVxnFGBxOu/VtAxKrc4InKbiYa06mu6um9wSR0XM9eDVMVlG0xY1idIVFpwGdQgfU" +
            "9o6mbT4jOGAUXGihREDkNfVSbXX6/KPlV9xIzU7QvZD/qjl3q6xSRj+P3TOv/yhYKzScZ4yAJOmDcuYLbSwQYda9lfwYquLJ7o/MKZzDJuO+eTgDISBJL5vF" +
            "jBu2Ctbl+/DYgUvQFdtvjgBKXP8n/u4IR++n0sNu61P7Grmi208xgYYL4qEe1679UEF4OL+jnY/EFoXrL0F0/gFdtYbuL4LqWb9Cf2xVPdcsc1cAAGjh2q31" +
            "7xpjsbUZ2TIhO8xPfwBVOM2ezw4VfhhdrjMGWAVyP8LjVB/AeQnHgasIgem4fHYpHTPNvX8k5RYlzki5EWuTd4hwI0i50M/toQ/WaBffO129pzTLOsOPV/uv" +
            "X+CovQbQx/iSQoKaIdeZ52+6DKT3ScltrClV4BxJfO/tviQqb2aMEyTR9jTzF8Eo02wseZ2uIN+mWZKNmwV2SxJSi0cpPr1lQxxLp+IgDfK/Pb6t6+Bra8WR" +
            "dB3t1+44/XznLjjNv3pjKRVhkcooQO6Z+0+kTL3AQOxxBlLQ4rmp9XItkENTGkWCmZZ9qDt+unNYRwsUisIBAr1YURWYWlx+54eiLN8xmJKPkX0ZLgI9X8W+" +
            "m80k1bXS1YNudZMVoLGac7sn5VHYXI8qzyeQmr/PC4Kp4cW9s1orerwY2sB8MkIzqORJpgRwr7nSlL4NOaCRQp9IW8Z0VI3O3KqYkjuFBsdwAiPMpf0WhW5u" +
            "HLacke3mSt/JwYr/gwMNLP9Y4RnvXiBbSYwsl/9MBFciRk6r7DTWRWk1yY9Iuo8n3xe7SXt3JxPd/GKKVzEqY3Jrgv+wFJPlulG4P8Kax4ZaFoCJyBHdsDht" +
            "nqZx3N4lKIkJMG17Yg6qZoV900JyFYdro8FaxMaupNXnDBExXgl4FHbYe816ImhF4vryNn20RUrlWSUHLN47VczwXT7qQF/pzN6kL484IY9dCxO+l8x6JF+A" +
            "rYSGDOvE3kqxucSI/hKKowqzmmTVSXNIB1Jmgmw5FGDxTahNq9aoe0n8k7ujXtz39pTfxFMqrsl2Ro0gwMAUN8bf579ajTyXAyjMFle8Xz0/Kd0rzHFftrUH" +
            "CxIT+g10R6SCjzwvY44puLXNLDblxwYTfW7Ec9jt0s47uUc14DsEi+Ctn7kjzAeOd4x4rehnVSGk0XSyh35xRnEIIwFtE1c0Tx6fvq58MRqft40xbnCepyNf" +
            "7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAPxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXEm9Umr6VUNMbQzrMUbgAAD+6GgQvVV6rQABlyCAgGAA" +
            "Phtma7HEZ/sCAAAAAARZWg=="

        private val GEN_EXT_LISTING = listOf(
            "hello.txt|10|0432ff9a|100555|",
            "hardlink.txt|10|0432ff9a|100555|",
            "data/|0|-|40777|",
            "data/big.bin|61500|4b3910e7|100555|",
            "data/sparse.bin|76728|b85d8841|100555|",
            "data/empty.txt|0|00000000|100555|",
            "data/sub/|0|-|40777|",
            "data/sub/deep.txt|1000|e671e018|100555|",
            "Ünïcode 日本.txt|13|6c14d048|100555|",
            ".hidden|7|878f944b|100555|",
            "link|12|-|120777|data/big.bin",
            "abs|6|-|120777|/tmp/x",
            "up|4|-|120777|../x",
        )

        private const val GEN_META_250 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM9///EDRdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G525J+J1wWG5j0ObmLVM16m9Rv6Yi2aC9MUM+kKY0tbVGpZMwCLqRl4h7l+TcSxYu3J6BRMJh8EsA1O/bOvorUCdxPHQM5" +
            "I/E5dxNDo6XX9GWpChz6lBRNJreIrbvna/GOWv1whBZRRguHATsjHENhfT32XFnk+BG/ygGhDetuHwwLQuu0G4ub6dMOWfZx7ANyBfyLbmTCHg1aKkXZ1yp7" +
            "VzYmPlyd/aHVaJmC1c2FMRZXKlXSegEy/CJZKqW+e3921hDjpwoI3pcCLkOhFwL3CnoZerXk/NrF0vMTUkmm9e3fGUzgF598zaydujIlivIFw+Kfoow4d2A5" +
            "w+1+9JBDhTFv+zwARU18NJ4NZCRJ981PaOl3syOvKQkkKl2Sd3AsyhIyWcpDpSa4QG4Lk6wJIGjf1vTweSKzdIJiZxih8lSh4LxW1+9MjEq8eaZeankS8EPl" +
            "/wXDO07ECK0GM0aOg9OsGfUhTDd5nAaANK762mleTcYVAEwI/a8Vjvgf9qyVA10uMDtvhw2le1VgGVtkIA8p/BLqB5EurdTxkv6VQ3mqbSnoTiCq84REzjoH" +
            "xLrVL0yCqAySlxPUEusLEDk7uX/At/l+rgpNtIy47+WQYDFucJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj92K/VkA/EJVHilFIgUWad+h7LfDQDJ2iOWkJ7" +
            "/dIX+WOEdmDp5+jvmHP6KrHzdiPqa+yz0x57MMYJ4vY8Y4U6vWtEVWQskz+wHg87uQWSE3j+zvvSP9tqvPX8SpWu/oIhTs5Iv1mZ0RADs48xo09/tgMqukRy" +
            "gXJ4784diLqL7Kp3CICIYGLJ8cwAx7UnwnHXSlhjTZ2brgKM0Q8S99DwM0hWYy4UJiPIPgEk2aiczFAZhrH2bd5WOXDri2rLuRQ0TpuDVvjRjwM3WhXGWpjR" +
            "kFeypWQO4UYcedAHjtpcJTju03ac9MDXnTm4y6Ja0m3KQm7js+WJymmJ8Zstii8c8j2O3ar9EWjT1gLQ4PeeTY246ORO8fK4Uqoy2FS7QQZSG4cW1/PCl+hE" +
            "ddixfMv0xhPKjy0j/OWoURkdS7NRRSIsl/+E1uxmLdK91NZG6bAqZHlMUy+gLh/T6Q4BgG5Qyc31z2sLbX8fJIjPQULRtnO53gLRHI4p/QAo/AwVXoFMXv6D" +
            "2OzOmbg6WLgaUcuPUeofJ/+VGCneWPIqwO3lGgrS//rDgfcGE/ycuGTkbNZGZn96jULS3n8o0IVEK7fIgPxX2e6ixsbHpqj8skA0P4Qs8+o5f44lWtqwVWHw" +
            "2M3KU59164b0SxNOE3AzsFQ3lGucOlr+COWzzxcKpoPkEI/b0/BWlJNWR8Ar7Sc8gNpbAlc75W9snY+74X1VskGXCSXGIWhCIJHah4gjYCI7IfIxpOxK2YC6" +
            "1qXOLKmdpYpbkWkwiHWdxs6lmYemY6+cVJZb/sF5mR9SL0ytsg1vyuHLSxf7hdy9SDggl5wnndVxa9ybPZ2YGGNMN/Ydv2228iPAO5Vs1CLnybNpwNeSY9bx" +
            "pvN3Vlb7N32Qd04fM51D6iB82mpOvoVe2eb8z4TRgXqvzfkIM4pOv/nREO6SgaGSZgDNQVanR1TSFWbNe+Uck+iiCK7OapCQ5jV5RKsF4HT02TxlIn6sDUt9" +
            "wCOJ/jfZsC6tvdGb5R7IXHqAYvRTse0OsK2W0bC2hXjSBoyALSGXhfVQejgoOZ0LvVMm9UAEmEqUx5Zq7UH/k1MMBbpvpunyuQrFVhRgIx5IfzEx7uuDxn2v" +
            "kFBaG27GRBR7Eqsbdm4qhd3Vq0TemLKv9gJBCon3yUum7azrob60OHErB1C5TKtg2O06JbZzGuUh+uTd6tnAA/AULtsmc+wQvlw6qVWnNuh1JscQOzGXw3uw" +
            "ZWDpHuYQPGRbePHw6B1ugVDTqw6LiQvKgvUgSl8B49Fm43WkTNvx3m/mi554ihMKYvnFpcZggxDR1EaGshKR63sodUUOg8hfg3cgnVgA3QfTjpvQTTLyhKQ/" +
            "2NY64dfH1DyrqDkNtZT+dhJbscEufGEmDNfdlRKplXwm+khB6e98cmfavF4pq4gkYtowYGrppo53qVJb0fuOS/4k7NZCAOIBtsoo9bXq524BumQDtjJRDyvb" +
            "npgyonP6uE42Hmcvs3KCrmDtKXoKZ05KaTqbqZFXDYSZWvIZ1tHSFG8zHo2AR/e/g7YtKadE0DAIr9e55FLCU1jemS2DewI/VomyLx7aTvkciHgBAH7tiCQ5" +
            "agybYVg4BqwNH9Z6tt4TSVjMs7sa88tTscq5hP4yb1hfl1o72Uk8zP2Rhetx1vrb92WqiMvfSg1KwKPD0PklJzq6D/Rgzju0c9rezXDNUDuDP7LFRSby3lws" +
            "zvXXd5Uy4qYjHHErZTVG5fIKI9CHjA/ADN7cAOAgBvRRVlfvGBfeNmFMReis7rTzL3Ee6gTK97PLLE6z76dJkDQ4n82eRxlML6remb9bT6KPPxTLLjj+98Fk" +
            "nIWCWEXHfQCBUvB7Rhr6juaOcZsWZGwTp2uU5k+/m97faIkC1bWp4vM5gTWNHHVK3EdW1VGVAayu/2WxEAisdMxZwLDqB6D12gKD56PWLWG106qRH5nwTD8O" +
            "UOFqRqG7uPoaXtTgFd/CEDXyGcjxYYQIeLO7wbAXG2yN/H1OuKl3t9Um9Yiz1f/ZHQcZ5l6BxkZTrVpIt8Bty+f4ItIv7qXobDTPv8xrSbZiW54/jAKQ1zow" +
            "DI6oSR7IrnB20TR3B8hUws3Tx9fok921d+R17cu4Epwlm3mvlwbDY0ZwtFQ8XayniaC0ahzar4jhp3V0wN5BQa8jaSVdcAObO1UwcYNS0Wjqz9Pc/CCHpRdt" +
            "zoN2aHfjFrv3nTaB0Oc/cbAoXFwOHyqZTd0sDGd3IoFxHIaAPvRYEN6GEjI71XO+M4x9PMpqRcuZvfYJxye33xO3VBuVp2KE29IF//4nyM816A7xvV11LOe2" +
            "UGXiug/FoCU1KomI6eRT16rtOOJ2juD3KsBY/m+yyfnaIkdOzX8MM9mDECaFLEgoaTNtXHHnRZCmGWHsfyIB2mZS8Ph9ZUaxqTQ6XDqrwjimQWcwLJOYPD1e" +
            "Xmv9nZbsVEhoDDBoKBfNNBxOZJjIFZl5tHWjHpiNjA2eyY6Q36ueDyZC+VJj2TMDYWBO9k+JaiP5MEjrErL96I9tnH9LYtp+CJDYO8hNvF8mq60rZkY6ybo/" +
            "WLnMc7JVcPfmKaFTcv/P4bVZxXduTY5CxRH7GacT81pIagihd2Ou5l/pgFNHUsp3dms0kF/E6Nn8pwImCAuzPO1khde9ZF77vWid/tYevbwop/RzNppSfkYD" +
            "hd4vzjpx+tNU95ceYzTYmRrTx1gPxqQvPymHFwWnLd6LgKSMWhJP5tStHwTE8RJWU570uKOKoh5YQ4eGaVkFOV+ubobqrga3nEw696jf8sPYhLSx/2J6IxpD" +
            "adzuGLhX21tCnhVJW5zCcabvJItZNNFd1Ut8d28CMbvchysVC2Gm+3AJHcfbt0VBHN5VRC6FVEzW4Z9OxhZ9pIeTviyiQSwYh/K2a0/GDZu5GySNVMlwOC+D" +
            "0OVdL3OiDCXUs5RuOGQbSOznwOlRpI1WcJSE1Ulnb2SgQEKRPOnKlfAnOlxuzmOnNcBo+uh0wDYgmruyxdx57LQmb/X/372tgyti4ekXjMJGiOlXkBUx80wo" +
            "SukLrCcxNpVnf8DhlSsTWTZHSPrYnGWJlZPIg2aCJLgAab5sZasTz5R5HlF285eq6p9vTXL+iY1XijCI8acPHtkF2a7FaTmLnCvb8XlqctIhsFslWOKg4wLV" +
            "RSyJZipmKFkyy3bkKrZvIuei6rSYyvEGhvJ4cQEwc2VESHQG4aPFc3UQAJ04nv0OgjQVF5n3Uus9DYAY98Ug2ig5wlRzj7ZdxrXYHbYgKwYjhijY8cGO5pGL" +
            "I1PbqAOAV1cB1Mbn3EHRu8YuiVuY3PnwdVu4mttjJmo1R5j0itC74OecPmwYlEJ5V8iF2We5VzvSo9Bq2Hj8f8xleVWx8NG5AxtAkgi4q+adW03nkOFTcPFM" +
            "G/S9MCdTJwLf0zo5OIV5a8cFU3r2BW6zQNjFewLB5oJxT7fnxha25upz8eLyuwXZ7ld4QyYRkicPKLV9HKC+XPFn9S8Vv1XU5lwFCxHbaKSLf0nCnZt7ybqG" +
            "PZX7+3hcC+wmm9lrngVFAM34/SRa9fjXKYb7xtckTmBgrEqWwt5+9wp2zw5eWh3CbaSM0perGZwXQNbk5S+ec133Y7tqM7uMUuUnGUrcgH5f5BJPZ9eVFHjo" +
            "/kdKKmw14fjmszcByTkyyBbZX/+EW6ByiBnbWan5o2NBZpwHLJYt3A855BFA9vBpD9xibFTWtv9dcY0tkixM/EI2EYQNJ1uNYV0hWD2Kp5a/pREeWIVTvizK" +
            "xFTcyCNFSYSwoPV77q6/UJ5uZXNGrXGRhmCACOZ0YazwRx5wD5RLOHtQR6WDAKCS6iqPOHubsOVhw2XjGF1PIQSfixjjV284OjEB2K1F8Ej28E1k1ehvBtYG" +
            "Y2Nh2VtP1JgIQy43csHjQ7wYRHbbDzmxXUV85Zd0u1pE9W2L49kPjJeotWRF8FA36pnObqmbHYdzMNQ/35sr9p7kanTnae1YsJuorkDP1kBEmoDa/WHueOZw" +
            "zOoxTyxPqj3At9VpJEBJZQOGk729A7XGl3NB0HXCAIjNycvaFe620zcYnub/BKt7YN7SMLAKVEDfDjkBFn+IlFtJLXK4xXoNEJ59s+tXoIUH+P3qwbSON2FB" +
            "fK1ua1oJsr6ICF3CspTqT2fc2INTo2v307qj3vjFVOObgKt7/A9zuAeQiKqKWEzdtOHy5P5WK397rTNXFk9IcvlNs7nq3HCeaIvWpko1Mwu3n7G36KLyWKA5" +
            "zQhePw6Ea+u/YL8VGxeWEJMr1l5xBUzvsx+koMppGO/qZcEmR/0lqeXdm6HYdA11WAqluk8Zet3my3zeTqrDPmUQN7+oHlTXwp5ivAF+2O59X7rluqU9KAon" +
            "1FmJRzvrjc02h/buAjjSDKrQSdmCfgGPa9a2Iggl5WTmxJyUb96kyuqQ/p7SXLZ+9I6o8PKnctJKvAs/KjtmU2qyC6cPvAXAwB3REJB+CeFmTiQvySfWr76Z" +
            "OqjKWU4CUR43ZQPFgJ198D+8dibesDR/mphOzM6482YfASUAETJ8Q+gHutIpLm4+CONRkoEG994wmPnsILNEuU7WF2niHhPKgLlTiVCN5WlCf6bZy1xwtOV3" +
            "smt2ay3a/VTqPf1Ye0T7qEaUqsPxrtToVC61O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXEJVP49ZE2MQWlsO5vwXBN" +
            "RwzRkRGqrWAdus6xJxhcWYbpZlJYvulwVWQeBk3sPZXGVEeth48LAIMAMapT+sg9AAHQIICAYADqITt5scRn+wIAAAAABFla"

        private val GEN_META_250_LISTING = listOf(
            "hello.txt|10|0432ff9a|100555|",
            "hardlink.txt|10|0432ff9a|100555|",
            "data/|0|-|40777|",
            "data/big.bin|61500|4b3910e7|100555|",
            "data/sparse.bin|76728|b85d8841|100555|",
            "data/empty.txt|0|00000000|100555|",
            "data/sub/|0|-|40777|",
            "data/sub/deep.txt|1000|e671e018|100555|",
            "Ünïcode 日本.txt|13|6c14d048|100555|",
            ".hidden|7|878f944b|100555|",
            "link|12|-|120777|data/big.bin",
            "abs|6|-|120777|/tmp/x",
            "up|4|-|120777|../x",
        )

        private const val GEN_META_260 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM9///EC9dAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G525J+J1wWG5j0ObmLVM16m9Rv6Yi2aC9MUM+kKY0tbVGpZMwCLqRl4h7l+TcSxYu3J6BRMJh8EsA1O/bOvorUCdxPHQM5" +
            "I/E5dxNDo6XX9GWpChz6lBRNJreIrbvna/GOWv1whBZRRguHATsjHENhfT32XFnk+BG/ygGhDetuHwwLQuu0G4ub6dMOWfZx7ANyBfyLbmTCHg1aKkXZ1yp7" +
            "VzYmPlyd/aHVaJmC1c2FMRZXKlXSegEy/CJZKqW8P7RiQbBff6AQZ/+014gte/AfdsCZBYalE3WEcnKFQ8IIw0vR29r6usyPOEMrfedIewgUcbjDc9h03z0Y" +
            "q+Cae/Waj54+MsJDOHZ8x3aPwkjtprdQ9FRc0VgFnMGkd+nExiDLQ06bqZUO5iwANxw7gQs6m2aBVf8E1deARXHZ3id+yj9gsbYMJc35gSmcISuV5xWiNrnl" +
            "vsq352wsi8Cl76bfdNNA9P+9Apo0lOoEBt8BI1riNEaqpbrzjfuemP4MtNwd7JKCvXKQD24zZGEF1SwQRJpdnWO899JMFExs3My9Zb/268Si0Vsc0PHhC7Ym" +
            "m51+41YFuPlMWvdBQYhFT/US9OUFwsSGzn7xLa0aYJkGnHXOsecmI6j4BovZ9X/WDRs/fXergxQhbtHVevM+FFNidqxZ5OTQ0jmeyaFZxPuuOgI5gKBu8sP7" +
            "Kt6rI/btrhyDtb+pe71iP9eZZzytQuaxAFqDD5Q7HaQweGNv+CXh8KkTBSRzHfIfA8iMKllMbGm4Xm9OYm3Ahw7ZimerALQNhFBdKZkyYBNGjOr3rVhEU5hf" +
            "9c57rHBRphjV1zrf601QEibFmz/1pjUjOF6unlhrytzQ6/VskZYpchdzNZrsCJSIJQdIgoj3mEmrPDq2A3JGFoar/745WTl62HRKKaYCHd2Yad3ePgscpfcT" +
            "qBkQiZJdk/ksSyGv9jizt7+tMjkAjmCkwrEv7wb3J0US1/XzlmJHnu+78qj4yTyMQHgUxaIMml7AL76bPDUE+RD5OorHXljcjikyZpGAeICqO+/u6EiZB5xR" +
            "A5XODtrXu7KPqqM6XvvRlMePXzOdkdbdaqyolPs431JcsC5w8reofvKHhmcHhwf2yYexhlzuAgfsyfFt5cWyAIi9FRzPc/QgeubPGmidEvWhzAIb0JKTbPZ8" +
            "u5uo7dxGkkN1IN0u+k+Pa3sR80ZvGXR/lB3Ic0YTUphieZr/UPbdo3vHIhd8tADGUfa/d6luTvghENgjsha9Gb9UJnoO4dn+CiqEfRp+HidG61ikdU/mg3VF" +
            "IB5jjr4ajWynVROBYaORgmt5aCcMm7cTYElvslWalHRPWQAs+nz8KZ8k4rZHh0u5AU2nnsR7sjWNg9UaO514LWDRcE6VuOqxYN/RhV0nPmmvMizW+HQ03VO4" +
            "iFFqUjIH9XO02QqeZJbfYfz60em7YGNqGoqC7JitweK5m3Ho1WGyVvWimxKLY55wrVrEr1nM8Jj68yD+8nlOo++av2K7JJRlOVQa8LTkntLCYFaBaxszMo/y" +
            "xg1R2C3nZI7S+Wx4KDINm39rcC0c+8lJg5nCNrdlvePMYfAB2eP/i+1DPXwxkXjexd0FartU5yAZfzyuVajyZuh6AS2Kx0+Dqt4PT7f7+DcTQLl4+rBHel7n" +
            "+FUirEctc7QD3SkIqpqIwNwG6AJ20q5C+5VRE3ZK3C5GouWSAjpcXAFngaHJrHZzG0vHMSfJe8sOXRVlgbAzpE7zy1r0EPKatzwBWcpB8vWztaXYJ0fSK8/T" +
            "lWK7ENH9rwTXf4mswDojxmpi1mKhLtrewT8dEszC/iPzw7GtvkD1NRPdJv7+SQneUoVMArbWFNI+OSa4Mqqrw0r6aVje0DKbZkGljHzyVDDt5Zm5/x7/HtD5" +
            "h53qUFT3a2THHd5J3oRVv2lRuUdVF2A6D93dd8M7lTB3Tp8SqSIMJCHiRAzg57mWBNIY9LmU6ceP0u+SnH+boh5eW09zx1+5AITYR9AdsSEriyoNIDwwT+Ex" +
            "ruQmu+31PUsMH8WGkdkVTaPSNQ/Lp7sNmuH96LHwkodDSd8+LwDNfIhDDBA/5///DG5HUJfxejOG/9e4c4JdjUibumQ7ibK/WFE7Lc6pJye0kcJxSbXmKXZg" +
            "8URLpSgDIeQsbahDM8s5G3Xz4QwBmtFCFaaHFhGv4Fs0sBBqcWzjX5Ipea9h/ABCiNWToHHC0mtoGpXFYAbFGgk+/1Z5SqravQcUzqE+iKaiThXm13xQOqHJ" +
            "RwKLmTsJzL79GUYlcUhX8tXXDg2MY75tVKEVCzYPwhofw8jPEHzwL8SErHbjC0YPQJvfVfLef15hciNx7MdZSV6PEheSEFiIVJzK1gw+bCZ2Endh9Maryx3O" +
            "iAmy44Ch6fgo74P1pVnINVGzBpGvQWNsn74S1c4lOYcLuvzHiCFm1v6MxWj82VHSOy4DZPjvckCe0FjfuM9yuONkrS5+m6Xt67Ozr8oqIvja9Zqb8INy9IGp" +
            "+G/a4KmOAIlyAZ3j+1a9dy7ZoUjJctH7JJZqvFR7mEM8871j82+uSgGoW4UeEZKYTMvLs5CvYOe7e6A0j54YsaA8XpiV7fsh9Zy4xwoXUmDiRHB3hUJ18DcR" +
            "ZTR6AP7GFl7Exvll26Mv2zNvwAw1UCp5831i79iZY0h8k1a1OfiX+MKQaP0eSIBsvYOXxc7BGYtEZ1Pd0y5QbQyVTbAvGuFDdN7qxnaPoX0fRxqAbzLNmPnR" +
            "4X4IcHSLPJpBgB1o0N9EC/uHXoipdWf/QwP2Qc32avSyjVT3zJ4CsC9r4XPSmsbyHSNf319B3VLY+kcUo1HiQwZ01cVdObgw94ysLDkVz2kNMk/QUTXJkZWc" +
            "WqmV84rCxp8gpMR1taLsgQ6oc7yrIMSibqNijzEl4cBSJrdBQLDMhqSQgXEBdT8cEeJXCQOf6fOKt3PKhFZU3C2hZDwAJL5ZOqxFyEC+2A5GrwZtgtPzqfcR" +
            "7bNrRK9ia38Kdc2YPvtauNjza5M/AcYULYIgO9T8FIAYDIUZA9orpcv7qbY/k3GP7hrRyCJjoIwsznJCpMJH0q/1v2KdqMheWAi2GUKXZ7JZgpNXXZC10UY8" +
            "g/c3//bIbvTBAi48R9+FlkoaR227Q0crMi1qss902xP9oBYb4uincnhgF1w5seod6dWovLloGAIjxRd3tygXBinckrXUlzmrcqC1OzkzwXjAuwJwJ7gRnv5c" +
            "uUNF3fm+VgNc90mI8vNlfsnBJmWKi90r+07TDhL3vCFMv2uPxCNeFiz/x3xGx6GduBaRTXRK3ve0bmSXe0JWymBxrBxLe6kl8aQQGFQvhHo4/cYJI/NsJeVF" +
            "0uL6fAl8lAieT7Jk1lgvJ+odZz4j0cD1Yj8lgTRVHiIsbVIityzP05OIEq5H/ZA+qbpeoWtJ31oJrZ3FN0JEbg9D9VDzz2T2wBG3EYOgiu+34bZWDztMG7mY" +
            "XgQjneXaqOpEYWwGwiU/I/HCD1taV3RjpHdLiTIUgrC16+X/2SKwvmu2hvXBW2bj+/Ag5bTimRjGkc3a9wh/3lQGIAJHZ+Uk3O5JMx04yY/JMIIfnJTUSLnU" +
            "iQN3hV1ze+KSztBsLz4bd5T4ouOzmLpYELfC4GaZaMFQUvxux0ivp7X1IKRvr90KdBgQHm41bouTlmcp3Bn4hfeLgSG4uvdzw3jlWvgLcqfoXF8XcUVQQ2i7" +
            "oNS6Li/FjSeF1Zf3L2TmxmGAuzYF2nWVCaGHSOTrfpX7ayJ2I7DOywYkh4clRdN0ZTkgMQynqH9lLrbjthjPgL3aNv/y1YhFt+r2eR2h3ModMWluDCDVv61l" +
            "NSq6aTMw5g6YnzevEaF3ZqQTwuGYdgj06maWX7fWjmjWozNSmdHFV7LT3nZAFeCVgal9V/O1O/XirUTt/dGQPMXaMoroMACPzu1u1KJ7SXfW9TJuI+Hu1cZl" +
            "IXGrt38Ho0nCNqW7fPJCbGGqJZ2DuhoNHlk/vdkupGkpbT813BG1dmAbM7BvUUXuViAYhAKu/axtSPg9BTYDKYp9ToZ6j5hwso0hxKcGZ7ftlFitd7NPNi9Q" +
            "yXf5sZjOOQ0Pq9uE9ycSTAYlsU6Wvlmhj2sSr3xiMZF9AZHki/EqLznkgr3TaWVqADpJwhF4zKFfTs6VhjFpPgNyQKsQ+pIeAK8+lHR6fVCZwKmzDa47Cudo" +
            "Pu4UxgKac0qKaunSMw+D8SqIH3hLy00esjA/92/UzceSXfBmgy8wLzhLWeTPn77jEImYckuxNq2vv+qwqtHFb8E+6UI2GZhL8ciO4+I+LP+EKIoSi8g3IPZv" +
            "1bVqOpmXiXqIJUhA/y2zsQtjds3dWrffrLqVxoVu8p1JSixNzXcdzGu/ry1NB9WbHgLPRR8NUEoCCGT7DALCEm7bkr8lrDtPXfvM2mRg9WnB8A3epRkcXzpA" +
            "AvQmrrlVezMCk4fMA4ztyoO8wZ/uy2xe2xClPBnRZYYJjUVkUbVxIGtKedmX+sHnN2gUIAM10+xTFS5MVvA+603Zhvfsv1XzMJ12sFJwP2nKqtZM7F/jAe6b" +
            "PnVX1W3X9rfWxM85nPdmWDKMkm3NUWOlWSF7YixC95JGKv3R3kOMujZKUKUpdGTWj3jVNBrKTfEYlPEx9OSZpOFd2NXJfUjaIqQY22Pogw1AE86oaYLke5ot" +
            "dEf3zYaTnTxIDeGRd1AYfhsEE2rDgCGCmLJLOKTjEtZUJfj5yuMajWMWZXQgx9McnEikOSytyEbjcUAYwx9Z9a7jhZh4A5w7GesFxvK0ePCaDVX7xahW1kKe" +
            "T/eryQ7jdWUCPTiO4++ltgUaRrYkdJG7MRZBGrsbDtqH8VGHNmdOz0HZB1TEf64hTrJRsVCLY+1JgRNzvq7CPbq7yJCOhY9cgg0QgxdA763TrLuaRsH12FHI" +
            "e+I8x+urPeL5cup7byWSgJ7ZMgIfftRzRB4IICPNqlVqQGHRb9/hLzTrIrwKvqO8Lcjn27qG+8ZKx8K+r+ckUQJdrhe2jn/0I9On6FOsFqg7uZB9HaR7CvRb" +
            "WwkXqFhYX4Nd3YkZWJocueiWCBo1iVPy3CXTNjBRjLdtHWkGSU7cGRoTuieFuwOFIRGBSvjglNIrLC+x9P2/5CBfpMjFLiFWaH8ULvdT+BQnvR5suE55jLoR" +
            "d51KhVL+1yQnkxKtkyPc/trDfdCodxVMGTZivi7zv++CllUWB5G/TmWq/fOzqF2uphlxXF7HcG7qVcfM+N12E7cyZejkecUPOOVefW4CuCEK2K2FQ50ijiAC" +
            "zGCg08h6xiojo+VaWfnzTPiC/plIyjg1onzVXeuGQhM9Z6BE+DctYN3rcrLkRvZU8Ih1LDDbwlBUkSKXBgNfyXA7FMAyN5ilFQGl6KMJKuyq/1omrHIMFpKn" +
            "vjmPJOFwnqcjX+woy4XRlZiKYpiWUxOyGmcOT0LnfhGOAAAAxFbnV43XO08AAcsggIBgALLTKhCxxGf7AgAAAAAEWVo="

        private val GEN_META_260_LISTING = listOf(
            "hello.txt|10|0432ff9a|100555|",
            "hardlink.txt|10|0432ff9a|100555|",
            "data/|0|-|40777|",
            "data/big.bin|61500|4b3910e7|100555|",
            "data/sparse.bin|76728|b85d8841|100555|",
            "data/empty.txt|0|00000000|100555|",
            "data/sub/|0|-|40777|",
            "data/sub/deep.txt|1000|e671e018|100555|",
            "Ünïcode 日本.txt|13|6c14d048|100555|",
            ".hidden|7|878f944b|100555|",
            "link|12|-|120777|data/big.bin",
            "abs|6|-|120777|/tmp/x",
            "up|4|-|120777|../x",
        )

        private const val GEN_VAT_150 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM64//ELRdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G5zXr6KWg4QtDYrIBvgm3Kcx9s6Yi2aC9MUM+ZFNBubVGpZMwCLqRl4h7l+TcSxYu3J6BRMJh8EsA1O8jD+M2Za+8Ws80r" +
            "R56OVpcArbhLjy1Nsw742QoxnCsiUUfpt9Hu92FH9csfE8kFB4eSuBM7xBgTn0JHdx/DHmo6b2bJ8nuC46c5Zfe9zN7pwjjtWuycHW3LAPNrqfEhs0LfrkXp" +
            "fxjndy+9P3CM0ErCGK4XFOEXch4NpeKdwpjH6YGW6XiWm56Ego0MIjz1rmrwJraLBQGwNgFe+eqyWTKvfmYvFZWaVa/wWvzIsYjQlVCDPyF6ipvR152GncMZ" +
            "L6mSszdWuSQtqSDJeYIGNbOGT34IK/JDnAvMfc08TZ3ROtDOpPwpOlLLgMh1jCcCRQxvkCVOs1BpB9OsWGSMcrIftWttmQhAHFzJEnIN1P9jAxF6BHmu1P//" +
            "gI3BncMydkNTXjcnZW6WgCOA6cx8Pi1ytwSIXXW04hS2GReGdd68ufuhmGezuWbVgP85nzSRnnmkjAtjrfKrWWlZGqvtaXfzZrSb06LFv47omQ7mYV1emd4H" +
            "aMjts+CKZShgaSt+DyxyDlX777IHXtN5ZD0+6y/W2HPhWFyXvByApcY+lChmdc6x5yYjqPgGi9n1f9YMU9Wu898IS/8lTdDDRcW3yxAsQj63vj3jwFTEEvc2" +
            "3WdWubb/srgo9gChfJc19rCWfr1MUm+Xqzt78V4jfjKzMmjfZ8SA4J+dxg11Cnwct7zugQFnG2Mk/Ee2JjK9zR7rCj+DNgrNxdZD5n8jtRfcZXorfVmZX+bb" +
            "lINjhcpZ4Wq2GlZFmgl36lBHGzBFEko0uOSckJfXNE5K9GmBhlzN1P3+ozQiQDh1hSbs5IC45cZB4Lhjx9vKU+zgBK3uiqk9lpsT48sVgzp4fSvcNFq7MVHn" +
            "aWS+g6u5Db342P6LlZTCcmuBON7k4F4MvFtR5Afc9JdE/+pNSA1d2AaqmT5BFoMs49qpYwAxfWP8ghWjWWaizD1jjs9LYodc+fRzS61OxsPt1kMSDZV19cd0" +
            "pbmhO2E+aS/Bbrhri2JbRk41g0C792+BSrwcO6he0/qy1s0olHel0HQHvX3xjXOJXJ2xOKKpuD8qvr3Kmn90Upyzlgxk1rdGgrZaIeh09RJuX/OFOTy5Hrxw" +
            "4SAQmSN6BZLtcIC/hQskpxTwc/30xg7NKIMrueKXj/ieBuZtR654CxqXgU2TBf1D/d7FzC5OhewT5hRzPURlaQYYto+UerF78Y/5N7gZsnLMu5Yd1tU9+vN8" +
            "eTFOd7GM+YetUBt9fSaWv/rIetFyGVe23S+rVt3+Q2nhNJaFA6c4Hy2tXgEdjMCVBS4EWN9P5uQ239rCSS6skYfhUCfPTNfXRgngv3jcyLB1zllvI0XTaVks" +
            "E8CJmdY7vIkD4JVuR9xK9TgzIrgkpfrlgMbHCMYnx+4HOHkd+N3OmI0Cs7CeKDmZNGNAbmeMqQccaEg4354UzqnV6lMgNIueZ/1Y/sMcNsBPvotR/UnedwMu" +
            "IDixOeVhypgoj3z0p7WtG5ySA1ovsfqHcsyEdnFn25scyo6qqCkGte+enW03T8mVJlOVNheKhmME2HmBjolw2kp90hBT8laIMiUPz6hxjsZ+ONrIL3YmeXP7" +
            "ykKSSkJW2F/5Ikw1G6E3ne9thkqqYAojndvK4UpEcfhIce7F/fdPDcO9Z+PqexkivAYJyP5E9OAzHBLze4FZefdFbEJt1j2qnjHQya3UTlzcOcDrpjNRrE8S" +
            "1yS/m3hjAt1lvoLsVaYe2o1Sv2LsKPjz9ITPMKvoPmJOZNPNEzee850ILnPMuPl7Q5mMhpmWDSBL9RdJyxEzw4X0C821ncSHuiDcA2LKcanYHtPD8G9q4vwm" +
            "qqvwpTqpAR9iujnBkUxu0GcQA4URI5obTbtD3YJaHBRaMsEavxLbRp0iPCppET9zWvyJWTKIaNu6sUq+lem6wMSaEXR3KYiSpVZyY7PalXww2uczvxS4l1d2" +
            "cEderDkP83xLj/Ksj+5jHZr8TQoLlyff4Z9KZIZAeoRem6XPVLlqSwYp1oISQJXzW4rnVwBMICnuEBGMiXPBkZFVloQWM1vpLqXX8iaBzHSQ60y6dZlfi0ir" +
            "VpCchOpGWnAvfg1U5YQLmGfqceOnm1EOSHFR6dRVGGhYhqGgh1TqUelYkUTpT+BGGD1ybdZQWnbQPmolBJMEmf3mhj70JkYCJjMwzm7FIuvwPg21cV+RcGQi" +
            "/O2tVncV2U1Zt+dHcRONxBuvIav90Zl+oU7uk4wbSg8qlxRyjdxxk6XVZsLZDouOMblrjgtOJbbM8cUVFlzWvZWT8GqfQg4BszXwlX1MOKKnux1JX2cVXRqM" +
            "Oae9yOHSyCVvgXUgghm0u3mp0PcmD8RPTtFeOfYaH0hnc8h176oiHVdxaM0WPdao3al4NvuckPE5LL9XVKOnA8fGbQ/I9CtKBQ/xjPXKardVd98Rufbd1W5a" +
            "ncaxKfxYmTX2o516iMvlh2h0DIVK7WYIRWqXopzUZa0HSRlMMqSfxZjkukRldoh8Oe1EzNmTjlWBmHDILmZnpcL9isAniO9b0Gr5TymB+dvJ24Fnn1MM4a7c" +
            "efvo6aLm6xWDcbt5HL15xpTTBD/WclHrfso+uN4gqNERBHpl1NGERhOQmJGZDCne30BnUUxyGxJMKHQN2DCzk6mtAUH+wmCe9ToVM5zEb0MQ0JbRVVtO1r/q" +
            "KR4qioCZER2EudSY2wggPF2Cr7Mc7ThSrOMzt2IIlTkf5xC2hmecylbN82ucHoObN3omsCJNZF9UqlNOcR4ops7R4eW7nlgs/fCbRGDLwD2LMrNz4AdpGssX" +
            "iZDDrmRg1UAf6pTq2esC56M/MkZoi+DVUOpTAhHACGQbm0an0pPJG3Tf96SpXTud6CeDlnqI5WAwO4T/TzhI3XwkgrPt35Llw3a7OYPg40IDVLAADpIyPuBq" +
            "yQJHhWsngB6IuBelvYrFjBFBuNl7UNzFQAYvdgF8o+gw2ioAU3nxS/S4b7lhyTcXiYrTKpQ9i/ssUZuWA1efYFvZh9F668VViraMLXEJRL++LVQeBWUC2MZ4" +
            "QtjNMOq9vJt26kGARzXs7fVtVsph92BSvUAhdh70AkpdMsR+Jj5iTwFu1gbgLeSb4SbspuyUbpMQIJogEpuCAb+v1l89rxrAl+qw8PxhRn5eme6+zdxNbLBj" +
            "/sohZJsBuPq9KyK+xSEey4uqM05+BwOCnq4MqjdnUPLKZ/ylWmKU92WomdE17kqZNNaqBaxFuKfHo1Yvj4HRolRw4bWPsAv/bdkAdHMA8/XaIsz6Knbvjwo3" +
            "CsebKrhYh+m6l6y1PS6E37zVHPTbK8Vz6aKbgRIbtPsIxh112QV9L8ZVIqP3nzmHXSwqTG9u97b820cNniNEsz7S7yQq+5rjWIPXeE+ren3D3J/d5qKT5gLS" +
            "o4cvZnCde5Nonrr/PiOSGh1eqqRwGw3RPEYuHgi1eLe/iCp5FvwGxzWlwrRSd1O+pVsMlibhqtpko/T8kt7/QaG6qK+eulGiI+L8JqZAMsJenmOVDHh8HJgl" +
            "spVtdjeF51YL1iyB4PKmY10TyPu73TqQ8ieMljEhycQ1byRmU9cDdFJJzaf7PHgIAJT4iyINFaFOgFDgqcMhmlLtP798UWg8Kg4qL/TN31tTYrfeSXNGxuUn" +
            "d+qUiA601ZjbSo+0nNndsGRQCkb2ljCxVgeY9r8dHf68lZMjv07+rr7qCem4TEBWez1rYLVppV7mpiHVzhyktpfhJ1wkxoH40qw9+3qDW2t8XxNs0R2096m2" +
            "lps+1xOY1Iu+lOR8RkzGhgYwWC/3UwQLDoRcsso6BO80tZ8bjpccuoiZlM2fYwMIy80H0JOLXPKoD4U0gnokaMeBQIaE/tgEPSXEmk1K50eZ14OcfuxcQNDx" +
            "HHZJlrdtAL+g5iKhhsCuDH3wBpFBaCOU61mCbebzm1hm3NUHWH4Uu/yVx0ZPHBSuI63NAo3qcRekI7x6YCvH4rqSfIZbAq6Ld4sBq22BAAwA4EoJ1tAiUbLn" +
            "hiTCOS/IA65K584ceZ/Tan/NLYRNtnqq5/rFLuqltbbgkHgIPlKu8nuhare4IVLkO2lilms1/CQHSl5ZL7U4Sv+baxIrWd8geN7r4J6/U6rY2PziseVSrQN4" +
            "9qTPOMOyEyypC7Y4oqtXCokmh8US5Wr8bjIREBjRO6b+llKCdZJogbWpRdnXQi1dA/GhcG2Q3wW5OJ8cyYJXaWl1lxga7qpAGCjxijkvWbyK6iRbDczHdTNc" +
            "+2Dyl2rOxicPBy4VBtAuEWgHO8teh+/4IeiLdhcGfsk0iZrCqRvGA/bwrKzqwZ25+xnGv2Lu57ZecHe8ABLj2Rq77tHF1ATY8nyeYfIQP2ReStv2Fzp17e22" +
            "oWrz3o3u0HhmCqZk6qMFhzAm/XlDVkwuFjKuyRf4zpsDGWUjlcaSBeXcaOQta1Qrp6IwzFzzekoOu0pVWYaB2W5vQHBIBNycLF910ia7VDJjXBEXZd10vLQ3" +
            "bojlFS66s+yRXSijfywV8fGpiSmkxbIsWCjqY/RWIYjWQdb4wKwmTMx51HbXuKWmwjUa15LIabSl+RrsLyTRi38+GDzg1GUxorW4k0MPI69O+CKWch0j3pvc" +
            "5KDS5s/0IuFVFSdMkgcE0Atmce/F/UgzA73LXNMAnvepiOTBkn27W4pQM2ICPFJs6uSA/rwA6C/lnn0MAgQvM4ESWjykx09wre0/oOuPuZwnwkhpmdEN7Ck4" +
            "avPpGF509L3gda+7LaomhQt2pF1Rx0VnjXykk4wETOxtSoj4eC8d3ITSNkC0wxqxA95aOiAJLJWKOVKwiHgZ4uIOs2yiDl0SIU/xlkVZcp3ET+NdXtbwzkMc" +
            "bsS7m3cACj5fbw/db+WofPiZ/mCDj8bBTIgC0P5j4BKyn1mSEDHOHZ0N8TEwCwIUDUfSaL5QwvBPsWgmVPUubWsIJHypnQIOrn+vWoOg5qtmSrTTsNQEXQhs" +
            "+TEZG9obGpxg0B/DlZwr8WvuRYjjUPXAQplQl2jLRf9yCoA59skuYoGdaoMdAHB5CVcBC7C9AE2WUbRB7dkR3SkVzIDo54Q7xXQYBXZv+s3o/QUpzulug8He" +
            "XEvQLKSRTamMSXdFcUgnVwSKEn3AeLX+3LHaaswIEfHwC0jVX4hw4YkJwiEQRLSRzQKOndNFWc2mIp7QFXuSLlE9V6QZdFAVQs1Af8cx9FiqRECP+Z61NH1c" +
            "4kZMAdksGvdvVITcQ70YjBPeEz3HtfGre+R/dOTnaKv01Pa99qiCsrM4wQgHoYfXfnrr0f95s00Qntuhh3EZsBsqEFk68GavSYQ0D9T34VTh5Ph8E6DQBibu" +
            "TPOCiYu6vjMKDUd441i/gybJVp4QNflafeITl1BcGLPZyzdUgheaxa9UTx7Ah22oejEYQlOKs7QBY7q7RhrhH1jgiLPaFsD/CJLFLmTrwdJ5geKc7gZEB5fO" +
            "lRiBW6ouKQXl28N8+wkTl5Pu9reomehTbEvDF6yXN5rwwma99qGuz3fszYKEOSxkqubI0iLmU0eed5waC4etdpzo++E0Yky3KZcjV0AA+GBo3ymE9ioAAdAh" +
            "gKAuADEs7BKxxGf7AgAAAAAEWVo="

        private val GEN_VAT_150_LISTING = listOf(
            "hello.txt|10|0432ff9a|100555|",
            "hardlink.txt|10|0432ff9a|100555|",
            "data/|0|-|40777|",
            "data/big.bin|61500|4b3910e7|100555|",
            "data/sparse.bin|76728|b85d8841|100555|",
            "data/empty.txt|0|00000000|100555|",
            "data/sub/|0|-|40777|",
            "data/sub/deep.txt|1000|e671e018|100555|",
            "data/virtual.bin|5000|3231d139|100555|",
            "Ünïcode 日本.txt|13|6c14d048|100555|",
            ".hidden|7|878f944b|100555|",
            "link|12|-|120777|data/big.bin",
            "abs|6|-|120777|/tmp/x",
            "up|4|-|120777|../x",
        )

        private const val GEN_VAT_200 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM64//ENRdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G525J+J1wWG5j0ObmLVM16m9Rv6Yi2aC9MUM+kKY0tbVGpZMwCLqRl4h7l+TcSxYu3J6BRMJh8EsA1O/bOvorUCdxPHQM5" +
            "I/E5dxNDo6XX9GWpChz6lBRNJreIrbvna/GOWv1whBZRRguHATsjHENhfT32XFnk+BG/ygGhDetuHwwLQuu0G4ub6dMOWfZx7ANyBfyLbmTCHg1aKkXZ1yp7" +
            "VzYmPlyd/aHVaJmC1c2FMRZXKlXSegEy/CJY0y+QCETaAHADi/YYvFpMX+/8smorHrTW/9O2QPDAFIES/pkJ6S29KaA0vDTahPoGJyPAbEf1r/HNfKzG/hqg" +
            "loKNphAeDqlxFw8ps7qJtGVDyZFxSiSEMMm9u0wYY8HYxnrujZMXuDjc9ZC5OCtiV9dq45m07akEluZVOQwq9/WNwWRE+NVViAa9WmT0Mn50FvjUHI7JyO9v" +
            "WAq8LZQyNX8/10tq1x6gr08DXc+tQJv3Rb29hVAnGhVaMtQYedDu5u1zwrOzP5mf/jafNLH7XE3GOqPPNMrTyzurjgosncT7uMljnPLO/otYMChNojPOd3Bx" +
            "w7XgXOi4LKZcq0MGlqBk13L0MftQ0CVsDY9g0oNpWaRMH0f//q0FYc0/WDCg5stcTRvUV3NtpuHI/lI9hoENmgd5toABuYBLYXgp8m4GEEkEWpd18mOdAIAb" +
            "T2TSAscpmCoa1pmTNMslUbAdiCWxrnyxaPuLaALq+t4vslMSFkBm3BR9DuW8dpUWU4SKg0jGKf0p0YPQwLE1G6Cchk68kyY6et+ZZDEnuu0FaGz9kmA87WO6" +
            "G/Kfy9JAy90ZbD38TZ85q5C61rlzNoCIPb8DfQeS1Q1GGd4N2/+G0k50JIM2xC6mJmS53Et/XeBJJByQurtwbl3saNv5XR61F9JCmKa5KKVYEaezpV+EdSUA" +
            "y3bMwAD4z+OGrp8NRpfYqw7vthLkhSDjQD6yUCIUfzEjYgjSnY3J0+iia+O72RWcedUEU+US17S00T4AOX+MUz09VLs2EA54Qyf+ArP8K47yUGcjohq7pUsz" +
            "lGN3mBz7dX6g1LArzKtS/de0AgEuI6Q+bHUjvS36v3jvXmk35NVbfNne1yJVsn50LudZgoin8cfy+cTemkGl/kAQ5mKEAdS/sbEo+U13+FMzpDlNjC8GmAHg" +
            "SiJ7H4VayGwJ1TDVNtuIR57ERJBh+viinrAL5IiZLstjcf29OkfnbiqaQj1+ddfp6zeGr7N//M5PxChLEkFxQCS/73gYHHWN/dmgmb3u6p4o6vRgaDPnRu6I" +
            "//Y/BcQMHpUX+YkMJhldfosIxfHB4+5d+pUqEEWO+lMUP/YcMUFh+6qqUGAM5BpAq0W4oiI1v1GEFst6f/7l7LnjBmrvavrhp3/ldkiGPdKNmtvRLP7VzJV5" +
            "fmiqFX4O62QZcP0i4dl+D23wUkkHfapuK243Kny2GlrRXzFE+gHo9Rz/zqmNckKY+eheulQDjgpuHCcofBM8MWHJgEvqmuLcD0a1m4YgWFbqb87uTgEy8x40" +
            "hd7yBln/nhUV2xwcCJvq1l4SEAz1grXg3Pv2H+zqlYdSw5/ngjfaeUhFHDPyyN+qByGX6AEb1bSnaPmJVGI4Xabbl3AO/gk5LyZGPAu1xHLv5UbJjo5wLZKS" +
            "Qc1e9tAL4LtYLnur3bDCrNZT/NstGG4kZL9Me+Y7SYzVMYEtiVSenAyOePofhJG3/kWo60pgmOWvPBr3bzOll+py82JtFu6UUVzckR26itWiv0qQtkBW8V4L" +
            "64SmwEy2qNBMlPIfthOoyHdwQUdVoVaSqW/kv/TcIRZYtUDrN6SB5ZsOXYWDQ4oyHxvFex9sRvYBDmCXkL8Nrlzl+3uJ6NXXhB1qIG3HvD+drm6A3ACAPfKd" +
            "XO1ARa1UjVM/osVbcCcwRnKhuGI5sqaRVHBEwRZAapZuqMntWjsnoitZcbWqEpKmfcsscXEhNWB9cVyN8SsUynnqKjVqvRDH+aCDv1ld9PeZomZdfRcDv1tM" +
            "2//tfc7lGVonHIiwwjoAHJNw5NI5WmQ/UHeOSI5XgfZUN3Z7Y77etpLy2c4FLzlrU3n+XcCj2qd2AXJxPhdSUuJVo+U4YLZCNMwEZRnEfFuBUxZGBx2DxoRZ" +
            "1RIw0nC9vjchbwkxO8GWjbkP2B36H7GYVH5kyCTirVXkaq9oMj9Nl6xebprD+lNNg0bN4STUI3yUiDkY147XtSV+0C48RMgz65sl/NDkk+o/mTtDBO27S7l1" +
            "y82X2SicAYM9YiGzvOLuxOlix29yKXmkmfOvWgyV2VMS+T8hSSFyMCJoIzKfnmZ/5Aa0jFhtXRUmjohde95ikzmn4ha33/zalPSBtc934vxGtYWCyxzbEaLK" +
            "vBJvswosoM3wmCwRCinZf//KBYVi0ygNr0rradyeWXWo4IAHWaZQP0ZCUM7xxg0KF2MvJC8g7qitHmENHroFoMQUYmmBqWFWwphwcDhAYCwJcw+Nzft/xgRn" +
            "JpSrjYR+FflB7OksjvYDt771R1zoL8h8lneqvu+sLPN3HSqLWBP67s+QEKg/zZipweR5ZKNXGNPuc/DsoXjAC73CLgRvmYzNwGuy4xhyOfMhDvAp0fSCmISJ" +
            "poJx773ve7ZtCQAC4AabUVkPXGcfZDunKXejRgi5qRzhSMhDlwILeFYPI92uokjqxFj7DTmy0Xi8Vj5/WTaW15lMzY5AM6dULqrycrjTWgrHQmxEmd4vO22k" +
            "NWy8Fpvq4pSytCyg3OCEpqr8SODEe2tO4A6k864mdm+hqv0YGqVFunO9RKEuDZjffVHf+J0tr846Tb1UZaL8UFkfnuGQ4YmqcuhxDuZJKDzUHyCMwtgzqE2n" +
            "Fe6jK4xkuezCxgEGM1H1C1wdHhplUhXJobPDVjTHSSop6isDEe/lSXF+7+G/LrTeVpE4l8badUMpbXc/cgnVj9nVwgLj03QMXfCOsy1PHmNW6CW7r5XZJZp3" +
            "8qwdpo56JDccto/iJPnzNkfCsEgZwND3mFQo8Q4uyvdheM8YNntmdB9qUT0NFkBqCjcBpY3cEZfHYxis8PWUOJI601jpD94stIovKE3gKTs5ePB+VzOgVMsC" +
            "Z5Ji3EIsYOLp+Kr0MzTFwUVax/Fn35MLdV3ZhcqJeY7aAXVu2/tVfsHRLqoh6PWtrYV4soe2MvkXxebYdTw4sWeaj9dVphrk0JUBqCVIEV9leWbwcq39bl7C" +
            "SQX8tJAY9wDT3NcknwMfpEKRj0tvt6Lz2aLz2JEUQ5cUBfWFviQMFZIUeOoEyCxgzB36ZlWp4YbatUpAsuWwV31W049wcn/arR8Y9TQTt2OcfNNrK5Y0beDo" +
            "QyflQRDxRchsXbWf7/xlcJB+qaX9hpSe3JQRQnB51vQSodEDKoj+HzmMtylOmv2c9pwOwvO+xugwA2cImwn8NDDjMDMMtbO/h8idyRe+peLONdTE49RUWt3P" +
            "5mfSA8iEVv9QtWvN55KZrRw8lpQ8C4YJI0PK5ieYmPv88jcG/c0x4pYZp4l1pODLld+DGzCBkq0erHoP53ouxUOF/NJfDLqOA1xZs/OEAJhQMJvV0iAYDC9/" +
            "fbR33IBA8/3DHK7+UH40ZmByYlVvdMnUTy+iW/PjvkV9IeKQZIkTebPU9aP68Q+lHRg60R4SAnCMEb6PhNa6G4b+RCWDjV5u68/w+s48Qwfi/GA6ACtrsaDm" +
            "q19VWT45jA+jffzkFcx1DEURpOCAoXh5VvF31RTJJg38FUDlHtcIMfylZBekPMXRSKHsfpCm7KN6A6cHYorA9h+v6jGNDyhQddLoIylTb1N1YN8g9S6VakNW" +
            "W80BCUaDGtvTpqtzL/1vWEi8pfMCGT2aySWnc6JjhRD9mIfGYEsGC6h02LozGR1zB9WdZMFHRzAebH2ohJRdogVLv4QtpftijSLBlfhljTiTLjHVff4a1R+d" +
            "uv7xSuvW6CbsY4D8iHXoBRG5VmG1k3Q6v8CSsfYTmYaWyRpBnuIawZdtGHKieQorwxKzCDsL/CjbsCdXMauNXPJ+nxrABJtIsZKpTKt4Pqo+loukXaI2vIvr" +
            "Aic5jwUhur5Awp2PQUwiaJyhIqEyt5GuNU2VeVXEev3SmzNgeDDAUVvEnLOvrmJduivyF3afVBM6bXgjRGDMALx0/i959yrte8Shi6SyMtu1jP+DBsX6PGNB" +
            "lNbuduXu6Xe6sL6hLfh3FllvdOqUvrmwG+k9CW0riPkQNvoTIJOir5dBLSy/ISlFOaG0YygJq79pS8moAADnP9FMmiCigAq5Rsgpmm2jko/Qd14rdrKocaK8" +
            "sej++wW+hIn1y2ktPP4S6MGB59EbpyKehff+E+OixtGEuLhpIJZT9uPvyBGpiz9g9VNWSEDHPvUCGm0JfqvjV3qKTCbh1poQFOCqer02gUAhZDpRi98CtgTJ" +
            "8G8JCTbTN9VF13jNgoLhZTnFAJuL9iJczDKxJHLJawzp/nRG1MuKlnND7khmDFRoExddtG4+H6KC3lWUne1bSD4P5IHMraZNiNFRAWUFalgtXtcPNCJ8py4N" +
            "H2EC4Q/2prchGlvYI5AhMezFDxCaL+EVuRy/K03AHtc7OKZwGtUIMAwYkON4i/E0d1FmnP532CfQ142A30rt8BBXFL3SqecHJK+lvFlBRJIC5vP3xof2BhTB" +
            "STik7UJNDb0PCNj+vIeoz4YpDg4zlvVBwjbzacrVj3um9mpwSPUDtRwyttnY/yG+DcNC1vQ+EuhQeNoxn7IdDnWiGGnXnFS7/puB3M/Ean8ignHEsoQLpZ4k" +
            "sC4XIiQ2oRmw4l0amLMJcmh5BrVr+FUz3uqmGMaCv9gymP8pwaF0YperC6hjaGnrq+roZUE/RhDVxu9lD6o77fIT/T+y/pAuxC5VoBtpfhdRhEjvlcGJVL6O" +
            "Vxo7ymO9ILnEpSUkDtSgA3ba2oALRXZYF+kPeGQHj6JV4netFTKRbBcXZCBV7fxoRQBt1U3aWE5tq0WZf72tpBqyh2EqeY3VUpA5ZTKScKinmKLdKMtc6d5r" +
            "IAApb0kQPfgHVNTZdEBo6cT3SHW17aFzPgoN7+HK2nKQnPWkDxEbo15m2KfNnmFzC3ReindxtWb05profkGZoDVujX5MD4a+3/4BacbukIUFGAIKqRAbnpGF" +
            "f+fI+veBuGV7L7p73n7eAlY+tdg1IERwy2NMV116QucFSlyK7f5u6WCMRT4S38ZwxXljB+H2PXTsBiu828LSgkuUwLLNkdL4Z29QMg2OBg5I9ASuEFIQQtWU" +
            "EsA07kbTI+Bx5RmTNZss9kS+RKpiNtdvta05nSiv4KcpdvjJFM+YLvIllu23U0O+bQQVLSQZET9KEPvWqKdk8NznCoVoBkljp8+hmJsxPLCyKOyVKyLV2md7" +
            "QYCrI/+JepBHjGC2q9TP2Ycd1XRetjcggsTdjitAJlX1UH5+Eja6qRXf0lXV/G8QU7sVhmyslZgDgy90gdkKnAPqU2kYX23jrnqVCJ+QJFzK201rRcLELjGl" +
            "zWQU1ay9k7NHC0FzETWugN1isxXIJSIfcZymQrOPjgjn/MwiqxP0LkwH1IgIedpEyWxK2fJ61obRQT/YfRg/8jM00rpuKTtD4Mu8XRrc/qN4E4uo//cXzu7s" +
            "zi7DJff9Kjm2+Zo9HEOoaZTpRADW+xYeeMSIYwAB8CGAoC4ABylAFbHEZ/sCAAAAAARZWg=="

        private val GEN_VAT_200_LISTING = listOf(
            "hello.txt|10|0432ff9a|100555|",
            "hardlink.txt|10|0432ff9a|100555|",
            "data/|0|-|40777|",
            "data/big.bin|61500|4b3910e7|100555|",
            "data/sparse.bin|76728|b85d8841|100555|",
            "data/empty.txt|0|00000000|100555|",
            "data/sub/|0|-|40777|",
            "data/sub/deep.txt|1000|e671e018|100555|",
            "data/virtual.bin|5000|3231d139|100555|",
            "Ünïcode 日本.txt|13|6c14d048|100555|",
            ".hidden|7|878f944b|100555|",
            "link|12|-|120777|data/big.bin",
            "abs|6|-|120777|/tmp/x",
            "up|4|-|120777|../x",
        )

        private const val GEN_SPARABLE =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM9///EGBdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G525J+J1wWG5j0ObmLVM16m9Rv6Yi2aC9MUM+kKY0tbVGpZMwCLqRl4h7l+TcSxYu3J6BRMJh8EsA1O/bOvorUCdxPHQM5" +
            "I/E5dxNDo6XX9GWpChz6lBRNJreIrbvna/GOWv1whBZRRguHATsjHENhfT32XFnk+BG/ygGhDetuHwwLQuu0G4ub6dMOWfZx7ANyBfyLbmTCHg1aKkXZ1yp7" +
            "VzYmPlyd/aHVaJmC1c2FMRZXKlXSegEy/CJZKqW+CKdqo8H+PZLwjIlkBhJE/jT0RK56uQQKlPMuQcTE0hnZvq9QwMbg4myoqMQq++ZfwG9vQ8niDgQpHOnS" +
            "r47o6TSYh1GuMyUupU/2zi4OE4oYcgEaKOPJde0leW5QsbRZymSXoF7wYxkSefkvNNYeIbvCCpn1jdgRdCfcd5/kvZmY8Hi5O6drMGkHYUkm3IiF8BmDKz9G" +
            "YCbfjSkTx/B+9OFE5N9w7by07pdHsKmTqg4KOFyi2ZPYvhZzKc/Tqw2yfr/tREPuI/2kjYgjVfw5K2plU8EclxZken7YVsJR3djMc9bGxLJl6S/LAH+AqnRB" +
            "EBMsHsRpo7q0VVFSLOSL3G3u4yLRFtoOSDIQoSrsqv9aJqxyDBaSp745jyThcJ6nI1/sKMuF0ZWYin4qkfIndfcYxXKLcWl9icwyLrcWPc3XZMTQJxnbVf71" +
            "Ste22frfsiz9rRRQmhvnQ7SPHD/a0wl3hCf1zY7tmuOXL9MYHAjoOe6dR6DbOakEdQCeXz8v65ijp99RAO7UKIoxOxUeGNRxnJAZJiZ9ZQDfqdjh+gPlf72g" +
            "p6QQ5efq2jkSl6oAUazFy0m65/UhD4Af/MK1O6w+Y6v1j1f7lfCtckv0aDEAfk/hBTE1wZaUfwZFFUR8plMAPHfs2dcz9rZapzO+3K7eqRgX9I9+7eGUgVvB" +
            "wwRkXKly6biTynsnJFtIZnQxYxBcGaGkBXFadNq+AV1uZ0oXOggrL/yg6lOqqykp9ibC8fJMl4KaY/+e10KeUcTatY5XGdFGqJhrhK4/CORh1vzzW93BemSm" +
            "bGMygbndz5ZOl4EKho4VFoZdwN+zdIdiZgO1vkFiKklAQS32w1TOd3O+rg5QbeTkv5YHRMWIsJ2hlidOn7HpkHHtcaZTy186zSfyL5LI2zqb1QsBu+aqJZn2" +
            "r6lP3MGNf4eBooUgVIt7ZqUE0u3g4QOk2NAuFGAONx0CPkDsHn93F8wPJzfpr9JCfIfIpxUqNyC4V1V21Lb8qrdkOJQarc7GVxtC01GExK1MXNqBKDd4ne6S" +
            "MctDScMjNxKwO/SW9YSvIzHuJko9WxVKF1NOucP49QyaofMLhhqn7FL9AA9QAOnIO2OvHRElnRmRlZWIuVQ1b9CfRz4Hy2l7GBUfY4YouNptl6IJ/PmPWovv" +
            "tKlE0YuqiLKObbFQBlJuNh9zjRKjQMwEhtTUyYd01Z/1xXIQQVuifyur8zliqW0nn+va7asqyLberPBjNjGz32mGhwf3FATJDGnvXfh9/RlENPVKM5OTovNn" +
            "rXHSSeg175fj5aR6taydwFLEEzL/C5taV42ALePaZG+O5CNw5JhKKP7UH2GartTnmaFSv1qTvJCxSFPxLTpScnOAOkZWaiHXn9dF8vymvZc2zr/PVgy8Vlbb" +
            "aj/BPpnsl5EOGO0GO9k4MZoVm736MF2XTmaOET64DSWnwExGwwA6ajkiS9O/8O9T6GX+9FFxZOhG+4W5W495O/F7kPEgpGt9e2HYG6wEIvT3CtYvB6NBgXOl" +
            "+44hkkPqiC6GklhereyCm662nW5wF0TFGAYDZwO0qe+dxU4WxDjVjF8M/xSHAFywXVRIijpFDaDTooMhu0vwrbEoUO6e+2uI0oEIMc2d65lPDIsb6QZemv8F" +
            "5CHXfOU5iwgJOPRW0P5wIz4PY2zMlNo/VzLN2gXucyZZqy7ZIPb3y3wvAP+4Al/wrhpv3uGBDhE2+xzY2BQdWs97Sil4nen7wMh+tAo73sQ30e6RxRpoQYoC" +
            "vcsO7SaCdm5dBsvHc9P3KddNtImltED/gK/izfmDwcIB/pfDP3BjlqjPsQIH1VBVyOCCKxjcMC4GFCSMWKTpWJPqwArzbLhwIilu9I6Hvc7zeMbwMcitJeiS" +
            "8KSfCCaCwuUXxzlGr37IYS1dv+RpS8ykzdRfyDhB9N3UxWJhabPHVi07vBDA9rvSHw8Vr+/etJn0376ymzBb/LY977tLpMxsPndSsdXANDl4g/FCSlV9F5Wf" +
            "x5ZkzRvv2kWCmV7cPu0DOfBX/RldV9Lt7JjjFS4xobl8wX6sn9nk0dY9JOYnidnyDRgYc/PhXizv4kLp9oPlP1saa557pANuShce6CPRD+5dsRhSyKAB/iU7" +
            "JAqAjovqB+IU29WvcvGUQ2lPSE9bYQ0hZv05J6Sazil3qcPp8j8HRRSZDi1JmbjcmHHoEW72+Oc2sX3t5eL75aPhryBCxtTHWVID4KBKv02hqLVTbMsHmG5E" +
            "bgmoZZU9MC4sKRe+L6HcQlxYMs27ZBVYIBTNOvk/LI2+IUa40IcsD5ZewoSNwwQHR5yyJzUtl0Ge1+EYRGs7UZS8bSxrVEcD39eT9eb2b2s4feFZVFJk+kWH" +
            "zLwqFNrv6JBbKpVl+ipWtZxjS5B420lhPw8uSWlXPchENNqZxXuPgBpSHv6f4cL2Q+DxdOes3W0/F4ul0/jCDf6k8i0RK8iJ4PNmuiPR9IJ8sm+nZ+MQY5pI" +
            "acrr2DFTgPSXuomf+BSCEsB6N+hlVHt4BuMxM+imM4VQJyKKQxL8hkNpv243A9QXcspqRv35dKI5TsElRRCGxbh/LAMGKxoicbr2cEqB9S6bMLKE7MDY6Pyj" +
            "jRdSX1sOm79A62azqnK4zksmUNKyxIFXDm3LW6jOFd9fqTWaxJrVYsDuDsO6FiFS+47y6+js9pTwUJ813iUsgF2uIFmQ95jvYoJqjr8uSRaAkngKaq9G7WxX" +
            "CszK74HhtF4JbPi0FYf9L+u80xpzgVNyYEpiGbpMynTcnKzWBmsVQsboR9JZO3vRpTZB36ertZhm1GadEN9msa3g3Se55Qg9HJmhgiiamVbjZXyhE5wSuGP1" +
            "pvNxP0MGPtUDaOF74gLWBbxj54JeWyiv4uEAY/UwPpV/9e4XhR+baIi3aoR+UnksNITrhscYQdpURu6Z/tjG3K8+jnAtu/5yA39wRPBZE8Tsb0joNJy83C+e" +
            "AUJ7pNEz5VRfqjAhbP+6PIuykVaW7q0Sz0dHmNYeV5/9ja1Xb18LaBM6/SXryDKCl7OybdB5dYdFN6LvPKHEZHGU6k5dkNq1vvtaFLCjC6TktHHGJMcdYHK9" +
            "Pe+C/PtSK3SfvcAgqzQ9aSF5vpDw2jyKhJveXyk8AUFmbdI1aIxY9Eoy+l73BfkOMWJVV3Jmt8F6mvIhG5YX/T0b3WQuURyfhYt8FnzgxRd023p+720chkDh" +
            "5VA75hNSjJPYv6OvYqspuxik0s5zkCUD39KOCnzWY8iTUqoFZZyTp7sPrwJCD0RlxywBwGwD2p1fjkMTwYmLhGLn4NY6v16pJOo9RHPY5E/3nG9qNGf7FM3Y" +
            "s3G1SMjXdm39yXslshuy+SvzI7r7P5bklZSWGVcT+rST9TWdKxyrCVnCw6rxy6SWiQD7OZZng6zBA49b0V8eNik10+AZ9+uio5JcTrAPQFjideeAUJwDGlLy" +
            "0aqJwYL1Mnkjk/MRXSTkAqETfJEABisSyvCl5Qfcuji1P2sBPApEQSb2k2F/fA9uXrr1jHFq1nZ2AgUTpZfl7VRl37UeQlVap1SceStPxvFiWOPw4bdWE41N" +
            "y0GbuBW3Eped0gCwOYOibhQSU5c3tYiAx5rY6DKt+RSlvB/piN8BM7jXu9Q52CcYIUiSR8ysdiMvtYzjuYP8P/V43FxepOAr8d9DadoB0a4slgH4XNWTyVIH" +
            "B232+z2d6j9/ubW/lPIlXg9N0S+kX16mknjP6kkPlyrSSxHgbmb2oeygV3ZiySBfWelDTbevmJbhysMj8TQbXhbtpBmct+g+QvOyZqzhXekq2NthS7oMCU1H" +
            "bAoCKcqXj7MG/znkVWb8RdEleatX0sf4SOPIqBS4mc/qOyup8J5aQ0tZX/Ia2EvKSXwdw5zKV13tuigDXE2Ycv5svkAK+VMiuat0gjIyy/UNMilSOKtGIBwr" +
            "4/xhYyirgzzXYpziDph0kREYwImzLBSjGRfUfeUxoq1oT2OqLeOwfU1iPtSMzAG6l+A5hyhGvkD4G9mjb6PyBX5nalZK12xfK34Qt4DahJYZdQBnMzjnWL4k" +
            "EANdo5/uXhybWKjHyvqPiB4UdMBA1Yc+jy98Xcz/n7tJghF75ErZHG/Cxas61n1jpkq0i4QWD2YxLmwhiAbMikaQoKalVF35cPO3AKlBqlTo3Em5cj7miI0F" +
            "9pDbOM9D87T9C+ufSJ08hZ/A9GfvSQ8JaN4E6uIZEIZx8mIMxgkdf/ZqTvz8xVRrHMLU726lL0DMFr0McgLNdYIqEtPbeaOFeyHA/vU/LZMTQEEj/FanZBb7" +
            "OJU7WfxKXzzMhYzNRQuP5TduTpkwwOjh/mbPyNc8zLkM0D+EEnL70VtcoLOpHk/iLpjaaUJPGi+fOKlUahUV8cQ2+h4nU0r8nE4rcoZAIhov9++ntG0xgXkZ" +
            "X2HYybk/+Ics2FNhAkcyyXj9KdM4HDt9BvFxCQsHq3hoJQP3w0zVs5raeZVOvRb6dsoBDo53YsC1EFdv+AOHL3u/2IZfmPDKqrYHYcdQheSmAQ+/CcQcCEH9" +
            "Vld2GQdz8ZL9zPZgahb68tbxFnURDvcyuC6rhmY1PNrsv+TH9zPXj2ZTna1DGSzQWysf87qdnConKmPcpveUekBXLTUBsytnqBd5vtvF+bAnu26HO6wyE6z2" +
            "1BXLwss0u2oysX5xRnEIIwFtE1c0Tx6fvq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1Y+R+dkg74iKr4ZTwWhBwTcnk/WpSg/ivHxy" +
            "+fIuY6/1tF2if2BeH6Lq9dFu6uBtImmDnyv8y5vIa9wbRN90OHz8WGm2lNa8V0yF0SObMVsSRbje1V5tE7w69P9KLsLGACQPiD4ulQgMgbeMalgVaWxP9p6Q" +
            "0P62/vw+bptCCrORhLeOZ3ns+DIWHakr5deJyYQaX10gSCgnlTwwa3z395rCBqVi4vfqk8PbrrRYu0Y6bmjHl05HqdVfrFRnsCQV7ZSGZ2VWrdRcsvi+bQM/" +
            "+V/WCUePahBETGD7kwrh+feU/B01zB0huq41s2k5NFlT1gTNQUWULm879ivrFmO37VsNNmoEWLYfN/kLK4LkRUffJORvaOt4faNQbqX33P90NmEfAtPx4H41" +
            "HniGvHivZZ7nju/QD1t5k49C3aT3jHuSdjcy09id1GVYhLw32zRfGNq/BR83ZTk2z/ZJ03QPkGilP8uHP1YXy6XX6j2ZSDrYogfSH9P7kcmCIpQApvgcNFOV" +
            "B2kAAfwggIBgAKfkVQmxxGf7AgAAAAAEWVo="

        private val GEN_SPARABLE_LISTING = listOf(
            "hello.txt|10|0432ff9a|100555|",
            "hardlink.txt|10|0432ff9a|100555|",
            "data/|0|-|40777|",
            "data/big.bin|61500|4b3910e7|100555|",
            "data/sparse.bin|76728|b85d8841|100555|",
            "data/empty.txt|0|00000000|100555|",
            "data/sub/|0|-|40777|",
            "data/sub/deep.txt|1000|e671e018|100555|",
            "Ünïcode 日本.txt|13|6c14d048|100555|",
            ".hidden|7|878f944b|100555|",
            "link|12|-|120777|data/big.bin",
            "abs|6|-|120777|/tmp/x",
            "up|4|-|120777|../x",
        )

        private const val MKUDFFS_VAT_150 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM6V//A2ddAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G5zXr6KWg4QtDYrIBvgm3Kcx9s6Yi2aobxGZL/4bwmRXBaXIv+kwU2G1FG+0LbLKCoH7pFzVT10oqkGutK8XSh0IuxJjN/" +
            "Si/vY2bHrw0XyAB6WiMAqmpJTBWdGNRpkyB08Kg7uwtp49A5e7xeAINFw4y/YkAgh7TSMg5+S0/KiWJRiYuipJHettWuUSc+Z/wnKr6D1nPfIlr6fW7fmPbK" +
            "tdBqzsY8fMl8mgcl7MQp8w9Hyq8oj1MCzE6UazxSJsgKV4Z0duySfBUrORTshz0oEQWo3B2bU1RTgn8bN0O9/Q/9N1yHWkTh/68i3HY2HLkL4+q8KT1ozGgd" +
            "fkLL5N7ys0uOSpWdbMwTkwsblSoYDrUb6KMv8FTUXNeAV22Qn57aoaUHCGFMyI9K/cM2afLl687ifL6+rEAH7TSGosnM+cPXpvHCGsWeJ57FeM2zjfKQ3FBG" +
            "9et2LuEioekI2vlJ/fi0yrVdyA524hSE/vWgaZ2PGCSzrN1bPIhxJkxbFobd9u/3w8lHOpztOWc362SlwCM2C3udveeWKqO7qKQgBqu8oWX7/Wjg03IndXkz" +
            "sTDrYW2MCEBBAoqs6gFpQfrXSnugP/jCFofLu7Bs+VxKAudTOudJCjSWixlaVTnhvaI+VmV+SPTQdFaDiwIHUAgyJb0nAzAAXJwJ2oYEQtsL1Q+AdW916+NZ" +
            "HU1prn/43XdWP02JEdBtqphnWQU7LB4VzV88H2NTCTBnzRzhc69S/EzyqPqryJvJzihYaaSY1CNDpgw94kpgIguE9FpDdCDS3TT4VtoVESo5yRkzlD/tfDQY" +
            "poKdsYMee9D6UHXS5i3K3DYrRsrKens2mW8rdhc/L/0AQ1Ms1rxM6E5QorUkJ2bnxsYTCVTlqHkK3zBMb28J6xsHhx3vpVSHc8YhKPM/Y/gBI5aFjReuCW0K" +
            "I2K/RboRH0g0sjGnnFewopUcItT2J9DB3Qin1vMDiqI5UkZvo9zS9PUoZU9lX27vUSE8UdT+bwQH+0H7snWQjf6HFLR1yz4c3FUiO7VO65RvmIgPw/ahsxVA" +
            "uGAAAB5OMfzpjaB+AAGDB4DAJQAnnlR9scRn+wIAAAAABFla"

        private val MKUDFFS_VAT_150_LISTING = listOf<String>()

        private const val MKUDFFS_VAT_250 =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM6f//A0ZdAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G525J+J1wWG5j0ObmLVM16m9Rv6Yi2aobxGZL/4bwmRXBaXIv+kwU2G1FG+0LbLKCoLcDO2fDVLcZw7O6hwxoetcswQDzb" +
            "HzkUNu9QiDHt3LJ+lZpniIDpFjLT5Q4LO51HOucKyiB8xCT43v6AyOKqYT4jJJ3NhlP/0B5Ft/f053a56LBMPfoTO4IBWbjpQg5Dd3w1fNLZIiIOcX9U3+St" +
            "91BIRnSdkEN17JmM3suA4KaQ+Ck7Sbil7YTPIbxAu8fXLzjDjGXQz6rk6b1jJFKoenQNX5UWJAz+Ba7hAXus9J25Fk/h9fzcf+4vFKJJ71Rbl+eIk4CJ3WfO" +
            "uQvA3Y0pNd60t/+E1RPAhK85+zQyGMzXAwsdvgyoFaxkyPo1757rvWTUKM4nnoGiP6sJaSgAyOHXYbbxE4LuJtSwzrvSvYyxCMb1iFByforOCjUHk6VBchKo" +
            "AYOsE3PQou8FX6p2vs+Cc3Hz8CYjQMyfWMNXWaoo237YFaxk/4QbHud4t3zdfS8JVIXsKeVKK/PDlo0LIz3UPA6BRjESUgdgecpA0xXP+h3QhyMEirxF6bji" +
            "9QwR2E+DAL9hlsmHhSUk3g+qoJftw/3DNUiHbLGEZJ5AeWpcvcgnkpJ3ujDz2JOxXx5RG94x1zePZ3RWg3nd9ZpwUIAgyKd2eNnzIs2WuOsJ1jIa6bnpaukb" +
            "SS5DH9a8w0darS4q89EcmasXlHSdpDZbqPX937+DdXHmpTBsoFQFpZn8CtWiJi804WEnuNfTCtmHUJ+0XbLJaA+/tURXiT791UMy8zIp68bo/Krzf+J27dnU" +
            "qixruzoUV4STDED7EeS3ge2rG39Mm+5LUrhCdtUkBUaexglc9l1ublA+xjOOl36FP8sGXBDculSaUVueAlRrdKxaO9Amv9xaY1Fz+wrOpGPZposzdayuXf0G" +
            "bSKQfcLq1OEk9JBeI81scq4Pmkz8Xt3TAvVUZUGVaxu4++50qZ6G9HcVpPVq47XKm0F0u7VvG7WEs8YAAADjE7kCC4o+EwAB4gaAgCgA5ZioRrHEZ/sCAAAA" +
            "AARZWg=="

        private val MKUDFFS_VAT_250_LISTING = listOf<String>()

        private const val MKUDFFS_SPARABLE =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM//+tA+ldAABv/f//o7f/Rz5IFXI5YVG4kijmo4YH+e7kHoLTL8U6PAFLsX7JiopNL6MN2X+m44wjEVPgWRjFdYri" +
            "d/dF3wqDSd0lzkOkZMb7/GykU+G525J+J1wWG5j0ObmLVM16m9Rv6Yi2aobxGZL/4bwmRXBaXIv+kwU2G1FG+0LbLKCoLcJPKG1pJibAtuljpFlBqvjh60LW" +
            "7eBRywvDV6w+Q8KYD9gXiGYXg8D5IPucq88qpMZ/0LeP5XMLPZwuqWQ7JckKQO+xwp7VVdA5usYWYyKbO2tRn2CDBCnnMIGjbozuw0lWVbsOQrtjZkrxrCKf" +
            "UGQNfkL/kEupO3E+yTTxP7wbCh8WL8oBodQt/CHIElgW+QFmGiqVTDyz/DfD1EYngGh6T5bqw2S3h+NztgwT8FKLy5mszKeRXjNKQXlp6vKxojlcCRQRFVgb" +
            "3A3ybLXarpf0AdwQvOwzfKx7B0UNSoGPeoskTXykGsgoLjZTaGZ96TcbYvUb3RytOYbRA3JKC5d6kbl9nl9gS6yJZkWMfPZFIflYruCX/Nubomigrd4P73/a" +
            "8VnbtHWcH7W7WgVtNl6wwu4kqF22mU6D5zrZLtVoKQcOzpFDw6c+yjvE3gLTmxZPRx0XT5jik3/OAbN4yvVlUH9OYxRxCp5l3JI/42NaZoZMyLNcY+GbnIES" +
            "O2Ey/l7OCvaKEn4DoSzjdZD4goJU+tUU6MrpV1WArd4FgGRpGTF4XQUEa66+oEdL4R8QxaQbk3z9kGJQ6ciZF9NFiXnNzi5WwJGhsOeDS2AfQ22caBfaT2xz" +
            "7UmK4sBj225MYH1aoenEJCMTRYrgKnXM7DI9y4D4DHPvJBDo2BSYi7MtYW0pZn+sr/4+PKlXp1iPJxbXRh0B9TJNQd37S8w0EPFe5pzrxK1rB48tfSQCK7Wo" +
            "IrHsF5R5m70hYmigkMlE1p0AwwJi5NJUKDfltU0mFvsn2ZnSZ/asU8RtspLnoMjOBwTun96lQsuIP1wAj9A2Rqp/ZYPZ9x4PPSl8i5g1t6357oIkVekKhr4H" +
            "iEnm87UZ4f8sS/9aJqxyDBaSp745jyThcJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj92K/VkA/EJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbp" +
            "ZlJYvul2rFnk5VsFCPnH2q38+1IrdM0eWyBC+d1TPfgpZAk7gMsqbN+1O/DEvS5fqg8+S2ZCkBMO/xCT+HF4WfgLzf+VKEYPqfx83vuaMC5WwI+F84OBwGXE" +
            "JVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcWYbpZlJYvulz4mS+n/96AjkA7HNTp/2+rnwxGp+3jTFucJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj9" +
            "2K/VkA/EJVP49ZE2MQWlsO5vwXBNRwzRkRGqrWAdus6xJxhcUBlaNStb8seH9BnJdVTD1Tk4mXPgYsqGYuEz5S0FdMybIXTBI31hY7PNamXhv8Gk4MDnHYMS" +
            "+vSCFA4vFdBRQvsQbLbJAR+HImuwEGv6s/VQoezxVdj+aHrbOtAeam0W2oooAcEW+LblQBRonGrRlygf5YjKJaFLxKmXq2XUvH723MApiC4bqOVuwaA9k6BE" +
            "eIKC5I+P2S5JGm3T3XBAQYp88vgJkJe3bwPeXYF/w6nH4v9YeI5RpDzNgubMeIbfBRhMJVnFPVyBJsFLmoP2vVMnL2SY0r3ew5ITnjnggOJ8vzJvzSevl1S0" +
            "C1ZFf91mjJ5LuuezAZBSCV3raSmMeg5xoLnkYmu8cjnIzggD8qKbrDoduH7AnkpbrRNMcdRDIx+iHqZZ8LorlLTMPQCxknRJXMRtspLnoMjOBwTun96lQsuI" +
            "P1wAj9BOryYoxgq172fq1XrzPhRTYnasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p" +
            "/Hze+5owLlbAj4Xzg4HAZcQlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zQmGJc6f/xABKwDsc1On/b6u" +
            "fDEan7eNMW5wnqcjX+woy4XRlZiKfiqR8id19xnABphNmP3Yr9WQD8QlU/j1kTYxBaWw7m/BcE1HDNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfa" +
            "rfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p/Hze+5owLlbAj4Xzg4HAZcQlU/j1kTYxBaWw7m/BcE1H" +
            "DNGREaqtYB26zrEnGFxZhulmUli+6XasWeTlWwUI+cfarfz7Uit0zR5bIEL53VM9+ClkCTuAyyps37U78MS9Ll+qDz5LZkKQEw7/EJP4cXhZ+AvN/5UoRg+p" +
            "/Hze+5owLlbAj4Xzg4HAZcQlUQ8/sp//KAF3AOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAGmE2Y/div1ZAPxCVT+PWRNjEFpbDub8Fw" +
            "TUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShG" +
            "D6n8fN77mjAuVsCPhfODgcBlxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt9cMpGcdxJBKxQiEeFPjzD+oGLYT5" +
            "emQEfdV68z4UU2J2rFnk5VsFCOQwuyzDYstkm4k1COihOjOaYbsgY99cDOThHZEkihIRLnc1QOk9hBGzlyq1ejj/629NsgZwkr0vUnHB0huK3k5edyiaCphU" +
            "bteLyog/XzH7yE/oEz1C1SUsfJwSsOtlWAa21Q5YtaNArYkYja944SIf44ACnAAFAH/2EGlWAAAAAIuDrDVgAxtVAAH9EYCAgATBkVsHscRn+wIAAAAABFla"

        private val MKUDFFS_SPARABLE_LISTING = listOf<String>()

    }
}
