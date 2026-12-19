package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.wrapper.Gzip
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Multi-volume archives read through a [VolumeResolver] and [ConcatenatedSource].
 *
 * `sevenZip1..3` is `7z a -v1k -mx=9 set.7z notes.txt random.bin` (7-Zip 23.01): three byte
 * pieces of one solid LZMA2 archive whose encoded header is in the last piece. `splitZ01Gz` and
 * `splitZipGz` (gzipped) are `zip -X -s 64k -n .bin split.zip notes.txt big.bin tail.txt`
 * (Info-ZIP Zip 3.0): `split.z01` starts with the split signature, `big.bin` is stored and runs
 * from disk 0 into disk 1, and `split.zip` holds the rest, the central directory and an end
 * record naming disk 1. `singleSplitZip` is `zip -X -s 64k single.zip tail.txt`: a split
 * archive that fits on one disk, which starts with the split signature too. The members'
 * contents are rebuilt below; `7z x` and `unzip` after `zip -s 0 --out` extract the same bytes.
 */
@OptIn(ExperimentalEncodingApi::class)
class MultiVolumeTest {
    private val notes = (1..300).joinToString("") { "line $it of the volume test\n" }.encodeToByteArray()
    private val random = run {
        var x = 7
        ByteArray(2500) { x = x * 1103515245 + 12345; (x ushr 16).toByte() }
    }
    private val big = ByteArray(70000) { (it % 251).toByte() }
    private val tail = "the last member, on the last disk\n".encodeToByteArray()

    /** Volumes in memory, by index; counts the sources it hands out and the ones closed. */
    private class Volumes(private val parts: List<ByteArray?>) : VolumeResolver {
        var opened = 0
        var closed = 0
        val open: Int get() = opened - closed

        override fun volume(index: Int): RandomAccessSource? {
            val bytes = parts.getOrNull(index) ?: return null
            opened++
            return object : RandomAccessSource by ByteArrayRandomAccessSource(bytes) {
                private var done = false
                override fun close() { if (!done) { done = true; closed++ } }
            }
        }

        override fun name(index: Int): String = "part$index"
    }

    private fun options(volumes: VolumeResolver, limits: ArchiveLimits = ArchiveLimits.DEFAULT) =
        ArchiveOpenOptions { this.volumes = volumes; this.limits = limits }

    private fun sevenZipSet() = listOf(sevenZip1, sevenZip2, sevenZip3)

    private fun checkSevenZip(reader: ArchiveReader) {
        val entries = reader.entries()
        assertEquals(listOf("notes.txt", "random.bin"), entries.map { it.name })
        assertContentEquals(notes, reader.read(entries[0]))
        assertContentEquals(random, reader.read(entries[1]))
        val streamed = ArrayList<Byte>()
        reader.read(entries[1], ByteSink { bytes, offset, length -> for (i in offset until offset + length) streamed += bytes[i] })
        assertContentEquals(random, streamed.toByteArray())
    }

    @Feature("7z", "multi-volume")
    @Test
    fun sevenZipVolumesJoinThroughTheResolver() {
        val volumes = Volumes(sevenZipSet())
        val reader = SevenZipReader(ByteArrayRandomAccessSource(sevenZip1), options(volumes))
        checkSevenZip(reader)
        reader.close()
        assertEquals(0, volumes.open, "closing the reader closes every volume it opened")
        // Detection reads the first volume's signature, and the reader joins the rest.
        val detected = ArchiveKodec.open(ByteArrayRandomAccessSource(sevenZip1), null, options(Volumes(sevenZipSet())))
        assertEquals(ArchiveFormat.SEVEN_ZIP, detected.format)
        checkSevenZip(detected)
        detected.close()
    }

    @Feature("7z", "multi-volume")
    @Test
    fun sevenZipFirstVolumeAloneAsksForAResolver() {
        val error = assertFailsWith<ArchiveFormatException> { SevenZipReader(ByteArrayRandomAccessSource(sevenZip1)).entries() }
        assertTrue(error.message!!.contains("VolumeResolver") && error.message!!.contains(".7z.001"), error.toString())
        assertEquals(12L, error.offset)
    }

    @Feature("7z", "multi-volume")
    @Test
    fun sevenZipMissingVolumeIsNamed() {
        val volumes = Volumes(listOf(sevenZip1, sevenZip2))
        val reader = SevenZipReader(ByteArrayRandomAccessSource(sevenZip1), options(volumes))
        val error = assertFailsWith<ArchiveFormatException> { reader.entries() }
        assertTrue(error.message!!.contains("part2 is missing"), error.toString())
        reader.close()
        assertEquals(0, volumes.open)
    }

    @Feature("7z", "multi-volume")
    @Test
    fun volumeCountFollowsTheLimits() {
        val limits = ArchiveLimits { maxSegments = 2 }
        val reader = SevenZipReader(ByteArrayRandomAccessSource(sevenZip1), options(Volumes(sevenZipSet()), limits))
        assertFailsWith<DecompressionBombException> { reader.entries() }
        reader.close()
    }

    private fun splitZipSet(): List<ByteArray> = listOf(
        Gzip.decompress(splitZipGz, ArchiveLimits.UNBOUNDED),
        Gzip.decompress(splitZ01Gz, ArchiveLimits.UNBOUNDED),
    )

    private fun checkSplitZip(reader: ArchiveReader) {
        val entries = reader.entries()
        assertEquals(listOf("notes.txt", "big.bin", "tail.txt"), entries.map { it.name })
        assertContentEquals(notes, reader.read(entries[0]))
        assertContentEquals(big, reader.read(entries[1]))
        assertContentEquals(tail, reader.read(entries[2]))
    }

    @Feature("zip", "split")
    @Test
    fun splitZipIsOpenedOnItsLastPart() {
        val parts = splitZipSet()
        val volumes = Volumes(parts)
        val reader = ZipReader(ByteArrayRandomAccessSource(parts[0]), options(volumes))
        checkSplitZip(reader)
        reader.close()
        assertEquals(0, volumes.open)
        // The last part does not start like a ZIP; detection finds its end record.
        val detected = ArchiveKodec.open(ByteArrayRandomAccessSource(parts[0]), null, options(Volumes(parts)))
        assertEquals(ArchiveFormat.ZIP, detected.format)
        checkSplitZip(detected)
        detected.close()
    }

    @Feature("zip", "split")
    @Test
    fun aLastPartThatStartsWithZerosIsNotAnEmptyTar() {
        // A split archive's last part can start inside a run of zeros, which detection takes for an
        // empty TAR. Given volumes, which TAR does not read, the ZIP end record decides.
        val parts = splitZipSet()
        val padded = listOf(ByteArray(1024) + parts[0], parts[1])
        assertEquals(ArchiveFormat.TAR, ArchiveKodec.open(ByteArrayRandomAccessSource(padded[0])).use { it.format })
        val error = assertFailsWith<ArchiveFormatException> {
            ArchiveKodec.open(ByteArrayRandomAccessSource(padded[0]), null, options(Volumes(padded))).use { it.entries() }
        }
        assertTrue(error.message!!.contains("ZIP"), error.toString())
        // A TAR of zeros alone stays a TAR, volumes or not.
        ArchiveKodec.open(ByteArrayRandomAccessSource(ByteArray(10240)), null, options(Volumes(listOf(ByteArray(10240))))).use {
            assertEquals(ArchiveFormat.TAR, it.format)
        }
    }

    @Feature("zip", "split")
    @Test
    fun splitZipWithoutAResolverIsRefusedAsBefore() {
        val parts = splitZipSet()
        val error = assertFailsWith<ArchiveUnsupportedException> { ZipReader(ByteArrayRandomAccessSource(parts[0])).entries() }
        assertTrue(error.message!!.contains("multi-disk") && error.message!!.contains("VolumeResolver"), error.toString())
        val first = assertFailsWith<ArchiveFormatException> { ZipReader(ByteArrayRandomAccessSource(parts[1])).entries() }
        assertTrue(first.message!!.contains("first disk of a split archive"), first.toString())
    }

    @Feature("zip", "split")
    @Test
    fun splitZipMissingDiskIsNamed() {
        val parts = splitZipSet()
        val reader = ZipReader(ByteArrayRandomAccessSource(parts[0]), options(Volumes(listOf(parts[0]))))
        val error = assertFailsWith<ArchiveFormatException> { reader.entries() }
        assertTrue(error.message!!.contains("part1 is missing"), error.toString())
        reader.close()
    }

    @Feature("zip", "split")
    @Test
    fun splitArchiveOnOneDiskReadsWithoutAResolver() {
        val reader = ZipReader(ByteArrayRandomAccessSource(singleSplitZip))
        assertEquals(listOf("tail.txt"), reader.entries().map { it.name })
        assertContentEquals(tail, reader.read(reader.entries()[0]))
    }

    @Feature("zip", "split")
    @Test
    fun byteSplitZipJoinsItsParts() {
        val whole = ZipWriter.write(listOf(ZipWriter.FileSpec("notes.txt", notes), ZipWriter.FileSpec("random.bin", random)))
        // Uneven pieces, one of a single byte and one empty, as `split` or a download might leave.
        val cuts = listOf(0, 700, 701, 701, 2000, whole.size)
        val parts = cuts.zipWithNext { a, b -> whole.copyOfRange(a, b) }
        val volumes = Volumes(parts)
        val reader = ArchiveKodec.open(ByteArrayRandomAccessSource(parts[0]), null, options(volumes))
        assertEquals(listOf("notes.txt", "random.bin"), reader.entries().map { it.name })
        assertContentEquals(notes, reader.read(reader.entries()[0]))
        assertContentEquals(random, reader.read(reader.entries()[1]))
        reader.close()
        assertEquals(0, volumes.open)
        val alone = assertFailsWith<ArchiveFormatException> { ZipReader(ByteArrayRandomAccessSource(parts[0])).entries() }
        assertTrue(alone.message!!.contains("VolumeResolver"), alone.toString())
        // A missing last part leaves no end record; the message names the volume asked for.
        val short = ZipReader(ByteArrayRandomAccessSource(parts[0]), options(Volumes(parts.dropLast(1))))
        val error = assertFailsWith<ArchiveFormatException> { short.entries() }
        assertTrue(error.message!!.contains("part4"), error.toString())
        short.close()
    }

    @Test
    fun concatenatedReadsCrossVolumesAndKeepFewOpen() {
        val rng = Random(11)
        val parts = List(30) { rng.nextBytes(if (it % 7 == 3) 0 else rng.nextInt(1, 200)) }
        val whole = parts.fold(ByteArray(0)) { acc, part -> acc + part }
        val volumes = Volumes(parts)
        val joined = ConcatenatedSource(ByteArrayRandomAccessSource(parts[0]), volumes)
        assertEquals(whole.size.toLong(), joined.size)
        assertEquals(30, joined.volumeCount)
        assertEquals(parts[0].size.toLong() + parts[1].size, joined.volumeStart(2))
        assertEquals(5, joined.volumeIndex(5))
        assertTrue(volumes.open <= ConcatenatedSource.MAX_OPEN)
        repeat(500) {
            val offset = rng.nextInt(whole.size)
            val length = rng.nextInt(0, whole.size - offset + 1)
            assertContentEquals(whole.copyOfRange(offset, offset + length), joined.readFully(offset.toLong(), length))
            assertTrue(volumes.open <= ConcatenatedSource.MAX_OPEN)
        }
        assertEquals(-1, joined.read(whole.size.toLong(), ByteArray(4)))
        joined.close()
        assertEquals(0, volumes.open)
        assertFailsWith<ArchiveClosedException> { joined.read(0, ByteArray(1)) }
    }

    @Test
    fun concatenatedFailuresNameTheVolume() {
        val parts = listOf(ByteArray(10), ByteArray(20), ByteArray(30))
        val missing = assertFailsWith<ArchiveFormatException> {
            ConcatenatedSource(ByteArrayRandomAccessSource(parts[0]), Volumes(parts), intArrayOf(0, 1, 5))
        }
        assertTrue(missing.message!!.contains("part5 is missing"), missing.toString())
        val volumes = Volumes(List(50) { ByteArray(1) })
        assertFailsWith<DecompressionBombException> { ConcatenatedSource(ByteArrayRandomAccessSource(ByteArray(1)), volumes, 10) }
        assertEquals(0, volumes.open, "a failed join closes what it opened")
        // A volume that changes size between opening and reading is refused.
        var size = 20
        val changing = object : VolumeResolver {
            override fun volume(index: Int): RandomAccessSource? = when (index) {
                in 1..12 -> ByteArrayRandomAccessSource(ByteArray(if (index == 12) size else 20))
                else -> null
            }
        }
        val joined = ConcatenatedSource(ByteArrayRandomAccessSource(ByteArray(5)), changing)
        size = 21
        val changed = assertFailsWith<ArchiveFormatException> { joined.readFully(joined.size - 1, 1) }
        assertTrue(changed.message!!.contains("volume 12 changed size"), changed.toString())
    }

    private val sevenZip1: ByteArray get() = Base64.decode(
        "N3q8ryccAASUTbqaqQsAAAAAAAAhAAAAAAAAAAj70aTgKicLMV0ANhpKHwigK7FtBp34sqWstIiZLB8E8SQKHPNKYbWTR2Red2vh7rmP4wwUHuqfrpFg17Je" +
        "Lz373DnQESioKXWVIY8BZdvy+80K0kw4f6KXiFtO9Xr8Ju+YvGJg2uVComRWGkwwP+V51jhxqpOwCnc3pE3MH7qVsRNK97EbDNsLM2bx9fd7A2ZyGNOCjQeK" +
        "cIP0EWhiCd6SiXsbpn4Rm3Ku/ocJmfhP5FE0knbpcHzBu2eQ/X8VfYxkwEGWK+JVJjmF9eG2y+IxSHGITGpMcf+yV6oDTrbxxCSps/DrwGbhBvLYJEGi86l1" +
        "XY/vEpukTP2U/3bR590TOnfPZOi5bQnFCe3HXQTqLsRA8TfnhFE7+tvwXmSe4CRBf0WQejhMvpyOd/IvpP2Gj8plTpeFB4jMY9tVsSlHDwg7A6CGArcp7ceR" +
        "KkMuWkETXNUyUc3KAh7BOGW4t3p9PNJ+7RlJl/JYz8Hvf/Z8kqbggoRoixTuS1jwmnBBTdgBvXPZcIKoAW7skX5pflCJm2ujS4wZArGJv6jQsMtmIOQyii3c" +
        "cCtq310UTdXNf37Kfx7/RDRb8+EP/psZpji9NnUBDrZmtY8FrgXD73hyWJkOQbILO8wcNdPR86XGRv11LAk9ffjMZCrbz+5JHcW0PE3Q+TU1x6qy63o/NEH0" +
        "TbR+bSVPEsCOH2hPzbfziUQkO14piVga44RXQZJ9BtqMY47fLUG2b23rpBxPZp2qKSexfwODWdSofaiwgu6901hrnneQ/8QF25IsZmQ6lde2KPo7YO3lsM6T" +
        "QSbsoA5p5LZRktwDCOTLvVyoG23zs8jk2fgvpnjO3t4QAP7VU51QGJe2FlsGKlg1F+Nk66mEOJ0VQYLw6UaRVVGTSqKZ6Zy1OfFkfEleLCd8+IjAe67iouxO" +
        "iRPj0MXfizxJ6Swsk6Afs3YgKIi6Aw6QE6F85aPqJINzkjO7yk+UiDjOuEU5WCrnl/dAD0r78buCPaliItg4Z/f+g0cES/bX1tHTS/JP1jRwd8QZBElE9AM+" +
        "poJjtcIOmeerdnM9OaY726yvp6VyhZsCVyzLiWxz2eAqxVZ9v+xIE9BY/93EbGJ3aEjlHTWEI+eV9U8XnoRh0wV9GGOrD4g61YPEj8l1tBAN8B71JuN+wHXi" +
        "UavIxPvnRyZ9xRgCPWRWN3Scjd1J4MN0T7bBAI4raFCKcYMYhyreSkMyXSoaKI56EDQYgBJFa7MAcGn5uLU4dx+yPEF34DCyOQPr1FYp6H0DaA0rXFsPAk2q" +
        "fL+Kv4rYr9udc2DV5GgYrCDx5lfJ3QkRY8nbszqd1Kvo/A==",
    )
    private val sevenZip2: ByteArray get() = Base64.decode(
        "ru7bhSPXgmPdT6fETTWL4ygsO5IueB8g+/07MH8kMV5aUK0ZznPaoNRiZcAtHv6QAU9PZihDq5DRsVhteVBls3paLzZLXLQaUC3v/yF+j45K7R1er12TXOPt" +
        "Xm8td4nnbW97uE4Ty1sxKPT5nIKTnuzBcIc59Kx72mJSXCEDgapRqI2OP6VOr5CjKXQ/yfuzJdGKvT5dtK11bIrXdSuDanDInNLUcjPJbmZatAO+Qmvzfri3" +
        "mLRShYWdycoZyjB6d18K4BcnvxeRi1tTDhfKyuIznVv76vYObPailzmNGY1eG9AriovX8/yHibNZaDQNWLbY/zsna6SvUxIFH4NFQRH88GTeGtm68VHMzG2m" +
        "kcDQrQVlEMgylrBU9X0F6aP6nIOTKCCaSRqAeuhHZIssDJj5byz5F42KH/l8zwoFfDWw//DuWdLy+ikyhnFCFrciYqhD25yWJeGK43tjbU+6HqrnMylla3NE" +
        "6m74rL1OYkXDI4oK1ECjnDeFXruccpoq215Hf2w8pAekXdZD17I6sGulAJ1Z2lkewvhBVoR7GTf3z1N8qVNzqgafg8RNBRU9XR5GC0yOa4q82lE5zLhZWYd5" +
        "L4OScJcz6YkOQwdmrPUyTq6zYL2OSVtlp4522ne6ORLL9jG4AK9rHTkl1+IdPjlscC33bUcviTsEr3M5e6e5/QzPdh9Orc/MUZiAFty4096J70m2NLJxcmYA" +
        "+5YXdzXjkQxVnpBnEfarjUZ+L0ELSmIu2IU8ovQQNVoS6QJG0UnsBrHlko1pE1eUu21YOJJuULgTJv0jt8D5EPp42pMasxGqtX9GYFMSdJw06HI/FFLOqRwS" +
        "z7wc1XHSpzC43j4BadNkdopUkvLCcedCp/gi7wVO8vaI5UUfeMQ6dzKC7lXB77/k13CSFRlAYA9LJLqLNveDdse3zKOovRKLJl56w4NTSco9sXE9DFUxfbbT" +
        "eRDCJWDvaIM3k0zBlpNoRWfec67DOpv6LKwH5hmNi7gG0J92QT3JHRfSlBUK9wgEqQxOejH4sohqqrULmMV2Fm/5gWN+chtcyzQm/7mBN/B2jkJ5LssK5QuZ" +
        "7WZex90xg3yGraBVvMGuN+DdcL1xQjLkU8QXHUQNb5F4H96JJMuo/JfsZJ4JLlKphhD0BVewjdFD6JauJZb85GZJ0MsxY8l83KQm/jGSutf07t4IAT99EbJf" +
        "wRZx1rzCCa+i48JnP4WvfPnW3zqVIIR5XDWkkB1YlFiRp7p8baUE9Np7xf24vHIXZ8HoC379B34caunOKSMy2ZFvRsy9yP5q4pvv97bMw3dfkC8iV+898xcw" +
        "Sxy4BQ4QhDry4n420YKxKQ+MTdtajcJaUmQJ33OsQKGbow==",
    )
    private val sevenZip3: ByteArray get() = Base64.decode(
        "VZqcW3paX7OJGxGlYOzWJOzJtjBjofT+ZLNI38l4WSyKhA+ZMK14qP9XbglqAsL7shfshoZbgYWSBNvyvQKIS0Mqba+yxn6fASbstp0tbe8qbkSDen7jYMG8" +
        "nwyZI6jSkm16LhiibYRjlHQyGt5XonhBy0GGW/9gBOsnZxNFL1VaH9SrvtjSE0kxlThwg7D/BQLFmLBdLngrA/LlIRc7PJyukAA9R0C0fU3kGIeI0mdmfXIp" +
        "w8tBN/f5He9jNyjAnjKNE+RQws/5yMV+TLt4M2fhc6h0Jn/ZVR20CseLp92TIZ93IulNn0sshM4rhJgr1e2eWij8N1yeKT7grfs6mkd/JOjaBWrmJZJfFk6K" +
        "lxLRM+onJr23dlZ5lNKxwvsRwJwqa7Pdhkf1MHWCPtWknaiNhWpe7tWcBcOVWCzX8phChZFdvTHGGgtyNJdPv4m6WBxIdS/c04Xt31N10i3o8XZaYJFNdCXf" +
        "uMLjIxKYHT9MgxP7ODzwPNXh5qzfSys1+k6+0cTHyagHsnwDuTh1og156qokJfXU4GgLrWxWNmvTqqV1T4rtXsqOPCpaecPcpPrXxRVZtrEimH6PJlQd+wen" +
        "zSJWU2QPKHZzY0oftZSxYSpNyry11X6u1TTLhOsbjnlo7loDsE2WXKsP235TkZiMMIl6PBQDuqZxitDRe43SqyMQMfG5WHSMZxXbVI2BDHYwxmOyoQG2HdR6" +
        "Td+UkfY+2PwJCfSZ/fNozMZR4rwZvW1gf0NmodRlTZmo0u+fY+iRyCcvzmpxL6y5ZQ7HDXcxNQ6/tadMeynq1WLIuqR8TGTP83H7Q73tWHlPQEA+4DyPuMEO" +
        "XN4g9oOWK2HLMkzfbcivlOMVv2gloHVFg7N4iOA37L9PzvbZi80I6sLwZighMRcMCVcqq0PyE51mEBDTMNc4zaO+8SpsY0fFJFJmzXZVNBteLoYEOmGATjr7" +
        "NtdpNRgkflCyAiKmrREocyQeZfMHFFmtwnV4sBBTuAVKq01gbX719b8mna8Psn1klFhiPzcIXWIYOMkAMzOUpdmseZ8xrpF8fEicQEqzQzijRXaYfUnDsGvD" +
        "tJnczgxnt2h3HzBMCRgmE9fcaNBwFxCRsK2fGXePHatro0qjw5lDkqybPpACkgAAAIEzB64P1acaK1ck0/6zcCII0wW2uqPzZw9s/snObj7BnQmMwZ4hqj+B" +
        "x07V0+6vK7mVQbj2xarWRje9JdUZsVsemCugg5s9iEvqLZcUVxWz4AQZ9CQlZKG88zd1KAv1F+IDH4R0GO6nJZOAAAAAFwaLOQEJcAAHCwEAASMDAQEFXQAQ" +
        "AAAMfgoBaQuH9gAA",
    )
    private val splitZ01Gz: ByteArray get() = Base64.decode(
        "H4sIAAAAAAAC/+3Ta1CUVRzH8cdL8miFUpZEZfg8mWaFl3wWyyKkVArzEimasiLXaBFEEQgUUWrbooNZpqQGtCKGmqSoqbiCl9ZS0lRgua33ShFvuArWRLJj" +
        "U9M0TS970fecOb9z5jdzXnxe/McGuMhjAzp07C5JkixluCsT80IPL7e3l6RwT0nq3NbGxiVEzPJKSE6YWz00q/sw947TcgPL3fqt3F6yputgOX++lm2/qs4Z" +
        "1Ojw+7XFUZrWmubT1NLSmvxbss9OH31uac7C5quHfqk7f9wvODI4a/uK2dsaNjZsPD/T1nvlGItfitHheq7XkYD81f5xi3qqlk6WTk2jHB5/3cW2bIt1cVC+" +
        "82rUIosGpooaQ7n+9FktyxmuN0IdHiOL4v+M6x5Rv8d+l022Iami+FZsTRFr/4iA1j4Wa6VhijPW6cOueay1TbRYG7QJRRvONNfeqkps1RbrRS2xaEOqsBsa" +
        "9WGZupS2R73F+vdY0P/o0ssGU6lRijGVGbvFmHYZPWNMu40DYvx7RBQmDMxeNkoURAbuKTxXkdzPR0iaUiGPU0cIT81cIQeqo4WvplTK49UJIkQzV8pBql6k" +
        "a0qVPEmNFHmauUqerMaKMk2xycFqojihmW3yVDVNSDqlWp6mGoWnzlwth6lZwlen1MgR6hIRojPXyFFqjkjXKbVytFog8nTmWtmgrhdlOqVOnq5uESd05jo5" +
        "Tt0pJG+lXo5XrcLT21wvz1IPCl9vxS7PVqtEiLfZLiepx4bvyEzuccXrVPDeElOS2yXlH4vEhZsz1unDV2Xawy/0NQRNGnqgNrjKtfjfP/4XRVLr8ZJ57Zwz" +
        "0EVyLucM7Np3MneGWzvJeVzautDoKK/Q6FipXfsOHW/r5CJ37nL7HXe6du3mdtfd3e+5t4f7fR73P/Bgz4c8eynqw70f6dP30X6PPf6EV/8BAwc9OVjTeQ95" +
        "6umhzzzr85zvML/nXxg+YqT/iy8FjHp59Jix414JfHX8hKCJk16bPCVYPzVkWmhYeERk1OvRbxhipsfGzYifOSthdmJS8pspqXPmps1Ln78g4623je+Y3n0v" +
        "832RtfCDRR9+tPjjJUuzP1m2fMWnObl5n5lX5q8qWP154Zq1675YX/Tlho3FmzZv+Wrrtu0lOyw7S8t27d6z92vrvm++3X+g/LuDh74/fORoRWWVrbqmtq7e" +
        "fuz4iZOnTp/54cefzp5rON944eKly1earjquXW9uufEzdOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQ" +
        "oUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQ" +
        "oUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQ" +
        "oUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh06dOjQoUOHDh069P8H/Sb5/fiPAAABAA==",
    )
    private val splitZipGz: ByteArray get() = Base64.decode(
        "H4sIAAAAAAAC/7tx89btO3fv3X/w8NHjJ0+fPX/x8tXrN2/fvf/w8dPnL1+/ff/x8xcDIxMzCysbOwcnFzcPLx+/gKCQsIiomLiEpJS0jKycvIKikrKKqpq6" +
        "hqaWto6unr6BoZGxiamZuYWllbWNrZ29g6OTs4urm7uHp5e3j6+ff0BgUHBIaFh4RGRUdExsXHxCYlJySmpaekZmVnZObl5+QWFRcUlpWXlFZVV1TW1dfUNj" +
        "U3NLa1t7R2dXd09vX/+EiZMmT5k6bfqMmbNmz5k7b/6ChYsWL1m6bPmKlatWr1m7bv2GjZs2b9m6bfuOnbt279m7b/+Bg4cOHzl67PiJk6dOnzl77vyFi5cu" +
        "X7l67fqNUa+Pen3U66NeH/X6qNdHvT7q9VGvj3p91OujXh/1+qjXR70+6vVRr496fdTrA+j1AG9mFhEGBgYOhmYJpYiLmyd+kgPylMAiDAwliZk5eiUVJdon" +
        "PUJPeOroBZ7wPevrpXsp8MT5YI3GzqUpYunFjAwB3oxMcswIUxYkXZx9l4mBIUWBgYGTAQIYgXhJIwuQzMsvSS0GGQrRxgWWBmk7ePzh/AJBRgYQZmdAgCWN" +
        "HMwMDEmZ6XpJmXnodqG7GGQTxK65Igj3B3izsoHEmYFwEVD2IcgABgDArWdfmRUAAA==",
    )
    private val singleSplitZip: ByteArray get() = Base64.decode(
        "UEsHCFBLAwQUAAAACACDGCJY0bOR8h4AAAAiAAAACAAAAHRhaWwudHh0K8lIVchJLC5RyE3NTUot0lHIz1MogYmlZBZncwEAUEsBAh4DFAAAAAgAgxgiWNGz" +
        "kfIeAAAAIgAAAAgAAAAAAAAAAQAAAKSBBAAAAHRhaWwudHh0UEsFBgAAAAABAAEANgAAAEgAAAAAAA==",
    )
}
