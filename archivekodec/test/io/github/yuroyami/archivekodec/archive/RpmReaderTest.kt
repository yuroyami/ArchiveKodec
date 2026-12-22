package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.Magic
import io.github.yuroyami.archivekodec.Support
import io.github.yuroyami.archivekodec.archive.rpm.RpmReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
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
import kotlin.test.assertTrue

/**
 * RPM packages that rpmbuild 4.18.2 wrote from one spec (each gzipped here), with
 * `%_binary_payload` w9.gzdio, w9.bzdio, w6.xzdio, w6.lzdio, w19.zstdio and w.ufdio (stored),
 * and one with `%_binary_filedigest_algorithm 1` (MD5 file digests), all with
 * SOURCE_DATE_EPOCH=1577934245: /opt/tiny/hello.txt ("hello, rpm\n"), /opt/tiny/dir/text.txt
 * (120 numbered lines) and its hard link /opt/tiny/dir/hard.txt, the symbolic link
 * /opt/tiny/dir/link -> ../hello.txt, the empty /opt/tiny/empty, the character device
 * /opt/aknull (1, 3) and the ghost /opt/tiny.log, which is in no payload. Each was checked
 * against `rpm2cpio | cpio -idm`. [RpmTestPackage] writes the rest.
 */
@OptIn(ExperimentalEncodingApi::class)
class RpmReaderTest {
    private fun unpack(base64: String): ByteArray = Codecs.GZIP.decompress(Base64.decode(base64), ArchiveLimits.UNBOUNDED)

    private val GZIP = unpack(
        "H4sIAAAAAAAC/+2ZfXBUVxXA734kbZZsk1JRiBQiTSu0zeZ93PflpCQpgSY6UlrsBBxDe+9792VXNrub3U1MKpLEMBBKZFJsqQwM0hhG2lpABenIV20dmv7B" +
        "TOjISAVsWi3y4fIpoaBkfW/fCaEo49jR//Zk7rv3d8895513371335ykXjt71IMscSVDkbZSPsCV8uizigvl3Nq1+vWTLmjegVDhDqueCe1+qy60jPxWnXvD" +
        "A3LdDTzDYc9Jq/ZaJQz8V8cexRx7zznQd4D+POiXWepiIgo8T3RN03WBCaKg8qIuCYouCtiUOIFpBjMlgfDIZJysUZHnMcUEC1g1OE5RCJEk0eCoYRiayWGV" +
        "mppichIlhizrBk85g5dkHVOZy4Tv+7kW7vttS0Pu1RZ942TuzNBOK4YhlJWsZCUrWclKVrKSlaxkJStZyUpWsgI5kXQ63YsyOY1P5U1EhHJmW3UFyuQ1ciQY" +
        "Y1jlThgzmiex8yZu4FPAdwCfBh6HxvIoeVbxA6eAxwOfRU5eZSLwObCfDHwB9CXAw6CfDvwJ+HsY+DroVeAR4JkOe73gr8ax89o6OzUVBs4DXgrsg/G9wONg" +
        "PnYA5zvs2gvsd8a7fgdcAHqI01vosPt+4M858bmfhPgmOPbuIOi/AON7QD8R9C84tXcS6PuBixz2FABPd/x7SsH+Maffg8F/DfAC4FqwXwK8APTdYL8Q9KPx" +
        "fAv0L8D4etC/AbwI+BNnXr3UiccL79trAE8FZsDwvr0mMOTpvGHgh4CT8JyVcL9mYAO4xbm/t9vpv+eHoO937O85AP62AP8Zxm8F/hjGnwc+Bfq/2TwL2flM" +
        "xAc4xDvNzAUt8tdvJouD0YQdHcqf//Xab6CnIokY00NmiBkoHIo0t6JIlMT14L/fqvnl9gVqW8Z96VdVqQ5Ulersfznd2W//uTy3Wtn3/U/FHkcwxrKqKgqV" +
        "MNUopZLGNIEI2OphoipxROREbFBOoArHTI5nvKlSImoY67KpSv8DD0yknI6xoKmmzus81ohJTayrmiabVBOwoBCGeYZlrFFNxDrBmqRpPFVUSaCqJCFFMk2q" +
        "MJUYjNnZV94q1kCBYUWQBJXpssKpmqKLoqSZvIGJKGNKZJNohPGEEWfGAoGyIAuHo4Fka/JfXkLl7Q7SeDSa/P9cxvLjgURcD8Rjjfb90mNyJH0bcVZeZpH6" +
        "bi6Wi3CITp8VbYzFWSLBjDmhMJtLGlliBgKd3VMdamCJ5FjfPBJPhki4hsQNa7Uuns8+pWsLR0nGUaKGtLB5cWaGWmcgMcAFcCmPcEDOZPjxDXaIVwMChIhc" +
        "Y78pty1uOIvt8zcHzvEcOH/zbnkld97mnwqjftxjv1nIRRZHmsPhsR0bCEcbkBGKo6D1uJmlYD8zSrLWZIZYYyzZhsYWSlk0lixzrrb5zU3LSxkqfVwoLm1A" +
        "eiwURQ3PhmJIg81eajAaIpFS5wD4b8R1y/Ogm+bHbcfO9GQ03oaq5s+qrS22I4eo7blpTpqlKtIkTuBUWRSISg2Bp6LCW/tF4+xKYoyz/2FBJYlgWWS6KlNB" +
        "oQYWTWYKjOcpFmGeRWyqmi7zpi5hIkiMWgN1TqfMsFxZm45aR4MhG/bGlTimMM2qZUPC1glANT2zACqcD5F/DNofGVNXOd8Xbs/OIwcjf5hXuJxsS0wwn/5w" +
        "3aX2tfXGE6+8tkV5Zvvd0+8qPr3l3eNK05pXC/cH/KmFR2ru4xNTuq72VK/su/iL5b88NLv3wuZ9Lx5Qdr506vLw0uHLx/ZMOHE48kHd5dTwvjPPPbr0XOPG" +
        "grlHT7z1x58ubjq2+4Pw1FUf9e/6++N76859t+7gifNb00P1Z77dbKY/bksd/sGVbb8+ODwcWn51zzd31e9af6Xg+qHykBpMjby+4vRAeer4vvbyCwPt77c3" +
        "me0V76Vfqnwiv6zixRXXjx++UD5ScOlHBc+WvDHzzLXBPT3Jdyd/bfee2Op93zv59F9arw3s2Lx291Pvbzt68Z2zg0vK6tZv3VvkW+5b61vt2+jr9D3vW+lb" +
        "53twwW/2PhRZ1HTluaN1x/ZP6+jrmNbZ11nlefv3U/35RRMxF3xm8M1NVkdX7uf9DxctGBm/qXO2Z5UDeHtwaPDNlztned75jhvHRmFF7hR/eVErPh8cutrS" +
        "fQMKB4s3VVV2deS6/O70A6PNaUXVuDtYeKi4r6q6a6Cix2k+2rUsN88/vqgE1wR7B4ubvlJpdUzyC0UGHgj2Hir+SdWcrp7cdfe9Vz3no96SDWuW6Wtic8ff" +
        "9dW3amvVB/Ma7v9we8nP+AmTFurT8Nz+AyuPqM9/8cvf/1N1fEP36g33NuPyKY+8PbAufe/AYz++tP/4kpGLl6+Z8vpHKhrS3pWHm9cPWZ9O/wTu+037SRwA" +
        "AA==",
    )
    private val BZIP2 = unpack(
        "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",
    )
    private val XZ = unpack(
        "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",
    )
    private val LZMA = unpack(
        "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",
    )
    private val ZSTD = unpack(
        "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",
    )
    private val STORED = unpack(
        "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",
    )
    private val MD5 = unpack(
        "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",
    )

    private val rpmbuild = listOf(GZIP to "gzip", BZIP2 to "bzip2", XZ to "xz", LZMA to "lzma", ZSTD to "zstd", STORED to "store", MD5 to "gzip")
    private val hello = "hello, rpm\n".encodeToByteArray()
    private val text = (1..120).joinToString("") { "line $it of the words file\n" }.encodeToByteArray()

    private fun read(reader: ArchiveReader, entry: ArchiveEntry): ByteArray {
        val whole = reader.read(entry)
        val out = ByteArrayBuilder(64)
        assertEquals(whole.size.toLong(), reader.read(entry, { b, o, n -> out.append(b, o, n) }, reader.limits))
        assertContentEquals(whole, out.takeByteArray(), "streamed ${entry.name}")
        return whole
    }

    private fun readAll(reader: ArchiveReader): Map<String, ByteArray> {
        val each = HashMap<String, ByteArrayBuilder>()
        val done = HashMap<String, Long>()
        reader.readEach(reader.entries(), object : EntrySinks {
            override fun open(entry: ArchiveEntry): ByteSink = ByteArrayBuilder(64).let { b -> each[entry.name] = b; ByteSink { x, o, n -> b.append(x, o, n) } }
            override fun done(entry: ArchiveEntry, written: Long) {
                done[entry.name] = written
            }
        })
        assertEquals(each.keys, done.keys)
        return each.mapValues { it.value.takeByteArray() }
    }

    @Feature("rpm", "header")
    @Feature("rpm", "compressors")
    @Feature("rpm", "digests")
    @Feature("rpm", "links")
    @Test
    fun everyCompressorReadsTheSamePackage() {
        for ((bytes, codec) in rpmbuild) {
            RpmReader(ByteArrayRandomAccessSource(bytes)).use { rpm ->
                val entries = rpm.entries().associateBy { it.name }
                assertEquals(
                    listOf("opt/aknull", "opt/tiny/", "opt/tiny/dir/", "opt/tiny/dir/hard.txt", "opt/tiny/dir/link", "opt/tiny/dir/text.txt", "opt/tiny/empty", "opt/tiny/hello.txt"),
                    rpm.entries().map { it.name }, codec,
                )
                val textEntry = entries.getValue("opt/tiny/dir/text.txt")
                assertEquals(CodecId(codec), textEntry.codec)
                assertEquals(text.size.toLong(), textEntry.size)
                assertContentEquals(text, read(rpm, textEntry), codec)
                // Both names of the hard link read its data, which the payload holds once.
                assertContentEquals(text, read(rpm, entries.getValue("opt/tiny/dir/hard.txt")), codec)
                assertContentEquals(hello, read(rpm, entries.getValue("opt/tiny/hello.txt")))
                assertContentEquals(ByteArray(0), read(rpm, entries.getValue("opt/tiny/empty")))
                val link = entries.getValue("opt/tiny/dir/link")
                assertTrue(link.isSymbolicLink)
                assertEquals("../hello.txt", link.linkTarget)
                assertContentEquals("../hello.txt".encodeToByteArray(), read(rpm, link))
                val device = entries.getValue("opt/aknull")
                assertEquals(0x21B6, device.unixMode)
                assertEquals(1L, device.deviceMajor)
                assertEquals(3L, device.deviceMinor)
                assertTrue(entries.getValue("opt/tiny/dir/").isDirectory)
                assertEquals(0x41ED, entries.getValue("opt/tiny/dir/").unixMode)
                assertEquals(0x81A4, textEntry.unixMode)
                assertEquals(1_577_934_245L, textEntry.lastModifiedEpochSeconds)
                assertEquals("root", textEntry.ownerName)
                assertEquals("root", textEntry.groupName)
                // One pass reads them all, the hard link's second name included.
                val all = readAll(rpm)
                assertEquals(entries.keys, all.keys)
                assertContentEquals(text, all["opt/tiny/dir/hard.txt"])
                assertContentEquals(text, all["opt/tiny/dir/text.txt"])
                assertContentEquals(hello, all["opt/tiny/hello.txt"])
            }
        }
    }

    @Feature("rpm", "header")
    @Feature("rpm", "stripped-cpio")
    @Feature("rpm", "links")
    @Test
    fun strippedCpioAndOldFileNames() {
        for (stripped in listOf(false, true)) {
            for (oldNames in listOf(false, true)) {
                val what = "stripped=$stripped oldNames=$oldNames"
                val pkg = RpmTestPackage(stripped = stripped, oldNames = oldNames, compressor = "gzip", compress = { Codecs.GZIP.compress(it) })
                pkg.directory("/usr/share/t")
                pkg.file("/usr/share/t/a", text, inode = 50)
                pkg.symlink("/usr/share/t/l", "a")
                pkg.file("/usr/share/t/b", hello)
                pkg.ghost("/usr/share/t/ghost")
                pkg.file("/usr/share/t/c", text, inode = 50)
                pkg.file("/usr/share/t/zero", ByteArray(0))
                RpmReader(ByteArrayRandomAccessSource(pkg.build())).use { rpm ->
                    assertEquals(listOf("usr/share/t/", "usr/share/t/a", "usr/share/t/l", "usr/share/t/b", "usr/share/t/c", "usr/share/t/zero"), rpm.entries().map { it.name }, what)
                    val byName = rpm.entries().associateBy { it.name }
                    assertContentEquals(text, read(rpm, byName.getValue("usr/share/t/a")), what)
                    assertContentEquals(text, read(rpm, byName.getValue("usr/share/t/c")), what)
                    assertContentEquals(hello, read(rpm, byName.getValue("usr/share/t/b")), what)
                    assertEquals("a", byName.getValue("usr/share/t/l").linkTarget)
                    val all = readAll(rpm)
                    assertContentEquals(text, all["usr/share/t/a"], what)
                    assertContentEquals(text, all["usr/share/t/c"], what)
                    assertContentEquals(hello, all["usr/share/t/b"], what)
                    assertEquals(0, all.getValue("usr/share/t/zero").size)
                }
            }
        }
    }

    @Feature("rpm", "digests")
    @Test
    fun digestsAreChecked() {
        // A file whose data does not match its SHA-256.
        val pkg = RpmTestPackage()
        pkg.file("/a", hello, digest = "00".repeat(32))
        pkg.file("/b", text)
        RpmReader(ByteArrayRandomAccessSource(pkg.build())).use { rpm ->
            assertFailsWith<ArchiveFormatException> { rpm.read(rpm.entries()[0]) }
            assertContentEquals(text, rpm.read(rpm.entries()[1]))
        }
        // A main header that does not match the signature header's SHA-256.
        val header = RpmTestPackage().apply { file("/a", hello); headerDigest = "11".repeat(32) }
        assertFailsWith<ArchiveFormatException> { RpmReader(ByteArrayRandomAccessSource(header.build())).entries() }
        // Data changed in a stored payload fails its file digest.
        for ((bytes, data) in listOf(RpmTestPackage().apply { file("/a", hello) }.build() to hello, STORED to text)) {
            val at = (0..bytes.size - data.size).first { bytes.copyOfRange(it, it + data.size).contentEquals(data) }
            val broken = bytes.copyOf().also { it[at] = 'H'.code.toByte() }
            RpmReader(ByteArrayRandomAccessSource(broken)).use { rpm ->
                assertFailsWith<ArchiveFormatException> { rpm.read(rpm.entries().first { it.size == data.size.toLong() }) }
            }
        }
    }

    @Feature("rpm", "other-payloads", Support.Refused)
    @Test
    fun unknownCompressorsAndPayloadFormatsAreRefused() {
        val unknown = RpmTestPackage(compressor = "lzip", compress = { ByteArray(64) { 0x4C } }).apply { file("/a", hello) }.build()
        RpmReader(ByteArrayRandomAccessSource(unknown)).use { rpm -> assertFailsWith<ArchiveUnsupportedException> { rpm.entries() } }
        val drpm = RpmTestPackage().apply { file("/a", hello); extraTags[1124] = RpmTestPackage.STRING to "drpm\u0000".encodeToByteArray() }.build()
        RpmReader(ByteArrayRandomAccessSource(drpm)).use { rpm -> assertFailsWith<ArchiveUnsupportedException> { rpm.entries() } }
    }

    @Feature("sniff", "signatures")
    @Test
    fun sniffsAndOpens() {
        for (bytes in rpmbuild.map { it.first } + RpmTestPackage().apply { file("/a", hello) }.build()) {
            assertEquals(ArchiveFormat.RPM, Magic.sniff(bytes))
            ArchiveKodec.open(bytes).use {
                assertEquals(ArchiveFormat.RPM, it.format)
                assertTrue(it.entries().isNotEmpty())
            }
        }
    }

    @Test
    fun anyDamageFailsAsAnArchiveException() {
        val random = Random(43)
        for ((bytes, _) in rpmbuild) {
            for (length in listOf(0, 4, 95, 96, 120, 400, bytes.size / 2, bytes.size - 1)) {
                assertFailsWith<ArchiveException>("prefix $length") {
                    RpmReader(ByteArrayRandomAccessSource(bytes.copyOf(length))).use { rpm -> rpm.entries().forEach { rpm.read(it) } }
                }
            }
            repeat(80) {
                val broken = bytes.copyOf()
                repeat(1 + random.nextInt(4)) { broken[random.nextInt(broken.size)] = random.nextInt(256).toByte() }
                try {
                    RpmReader(ByteArrayRandomAccessSource(broken)).use { rpm -> rpm.entries().forEach { rpm.read(it) }; readAll(rpm) }
                } catch (_: ArchiveException) {
                }
            }
        }
    }

    @Test
    fun limitsAreChecked() {
        RpmReader(ByteArrayRandomAccessSource(XZ), ArchiveLimits { maxUncompressedBytes = text.size - 1L }).use { rpm ->
            assertFailsWith<DecompressionBombException> { rpm.read(rpm.entries().first { it.name == "opt/tiny/dir/text.txt" }) }
        }
        assertFailsWith<ArchiveException> { RpmReader(ByteArrayRandomAccessSource(GZIP), ArchiveLimits { maxEntries = 3 }).entries() }
        // The headers are held whole, so their size counts against the decoder memory.
        assertFailsWith<DecompressionBombException> { RpmReader(ByteArrayRandomAccessSource(GZIP), ArchiveLimits { maxDecoderMemory = 512 }).entries() }
        // A payload that decodes to more than the header's files allow is a bomb, whatever the limits.
        val bomb = RpmTestPackage(compressor = "gzip", compress = { Codecs.GZIP.compress(it + ByteArray(1 shl 20)) }).apply { file("/a", hello) }.build()
        RpmReader(ByteArrayRandomAccessSource(bomb), ArchiveLimits.UNBOUNDED).use { rpm ->
            assertFailsWith<DecompressionBombException> { rpm.read(rpm.entries().single()) }
        }
        // One long directory shared by many files costs its length once per path built.
        val shared = RpmTestPackage(compressor = "gzip", compress = { Codecs.GZIP.compress(it) }).apply {
            for (i in 0 until 100) file("/" + "d".repeat(10_000) + "/f$i", hello)
        }.build()
        assertEquals(100, RpmReader(ByteArrayRandomAccessSource(shared)).use { it.entries().size })
        assertFailsWith<DecompressionBombException> { RpmReader(ByteArrayRandomAccessSource(shared), ArchiveLimits { maxDecoderMemory = 1 shl 20 }).entries() }
    }

    @Test
    fun namesOutsideUtf8KeepTheirBytes() {
        // RpmTestPackage writes text, so 0xFF bytes replace a marker of the same length.
        val marker = "QQQ".encodeToByteArray()
        val built = RpmTestPackage().apply { file("/aQQQ", hello); symlink("/link", "aQQQ") }.build { part ->
            for (i in 0..part.size - 3) if (part[i] == marker[0] && part[i + 1] == marker[1] && part[i + 2] == marker[2]) part.fill(-1, i, i + 3)
        }
        val raw = byteArrayOf('a'.code.toByte(), -1, -1, -1)
        for ((decoder, name) in listOf(null to "a\uFFFD\uFFFD\uFFFD", ArchiveNameDecoder.CP437 to "a\u00A0\u00A0\u00A0")) {
            RpmReader(ByteArrayRandomAccessSource(built), ArchiveOpenOptions { nameDecoder = decoder }).use { rpm ->
                val (file, link) = rpm.entries()
                assertEquals(name, file.name)
                assertContentEquals(raw, file.nameBytes)
                assertEquals(name, link.linkTarget)
                assertEquals(4, link.size)
                assertContentEquals(raw, rpm.read(link))
            }
        }
    }

    @Test
    fun aStringArrayIsNotReadWhenItsCountIsWrong() {
        for (tag in listOf(1036, 1118)) {
            val bytes = RpmTestPackage().apply { file("/a", hello); extraTags[tag] = 8 to ByteArray(1000) }.build()
            assertFailsWith<ArchiveFormatException>("$tag") { RpmReader(ByteArrayRandomAccessSource(bytes)).entries() }
        }
    }
}
