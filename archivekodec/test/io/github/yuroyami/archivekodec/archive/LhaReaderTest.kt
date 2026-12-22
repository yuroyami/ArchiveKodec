package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.Magic
import io.github.yuroyami.archivekodec.Support
import io.github.yuroyami.archivekodec.archive.lha.LhaReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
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
 * LHA archives from lhasa's test suite (test/archives, ISC license, Copyright (c) 2011-2025
 * Simon Howard; see NOTICE), each checked against lhasa's `lha x`: gpl-2 (18,092 bytes, GPL
 * version 2's text) at -lh5- in a level 0 header and -lh7- in a level 2 header (LHA for Unix
 * 1.14i), 65,536 zeros at -lh1- (lengths/lh1-64k.lzh), LArc 3.33's -lz5- (initial.lzs, a
 * member whose matches reach into the initial ring buffer), level 3 headers (LHA for OS/2
 * 2.08), a symbolic link (LHA for Unix), directories that Amiga LHA 1.22 stored as -lh0-
 * members without a name, an Amiga comment after the name (MorphOS LHA 2.7.17), a -pm2- member
 * (pmarc2/comment.pma, from PMARC2 for MSX-DOS), -lh2- (unlha32; lhasa cannot read it, so the
 * CRC-16 and the text are the check), -lh3- (unlha32), which is refused,
 * and a damaged -pm2- member (regression/evil_pm2.lzh). LhaFixturesTest reads longer -pm1- and
 * -pm2- members.
 */
@OptIn(ExperimentalEncodingApi::class)
class LhaReaderTest {
    private val H0_LH5 = Base64.decode(
        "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" +
        "EDo7+DF2eLF5ZxnZ5M3wyggA",
    )

    private val H2_LH7 = Base64.decode(
        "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",
    )

    private val LH1_64K = Base64.decode(
        "H+UtbGgxLYAFAAAAAAEADpjjPiAACTY1NTM2LkJJTgAAxmMAGIAMIAwgC8AXgDAAYACwAsALgC4AuALgC4AuAKAFACgBQAoAUAKAFACgBQAsAWALAFgCwBYA" +
        "gAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAgAoAoAoAoAoAoAQAgBACAEAIAQAgBACAEAIAQAgBACAEAIAQAgBACAEAIAQAgBACAEAIAQ" +
        "AgBACAEAIAQAgBACAEAIAQAgBACAEAIAQAgBACAEAIAQAgBACAIAQAgBACAEAMAYAwBgDAGAMAYAwBgDAGAMAYAwBgDAGAMAYAwBgDAGAMAYAwBgDAGAMAYA" +
        "wBgDAGAMAYAwBgDAGAMAYAwBgDAGAMAYAwBgDAGAMAYAwBgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAI" +
        "AgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgCAIAgBuA" +
        "AAA=",
    )

    private val LZ5 = Base64.decode(
        "IVItbHo1LYACAACKEAAAAAAAAAAAC2luaXRpYWwuYmluBWAA7v8ADxIPJA82D0gPWg9sDwB+D5APog+0D8YP2A/qD/wPAA4fIB8yH0QfVh9oH3ofjB8Anh+w" +
        "H8If1B/mH/gfCi8cLwAuL0AvUi9kL3YviC+aL6wvAL4v0C/iL/QvBj8YPyo/PD8ATj9gP3I/hD+WP6g/uj/MPwDeP/A/Ak8UTyZPOE9KT1xPAG5PgE+ST6RP" +
        "tk/IT9pP7E8A/k8QXyJfNF9GX1hfal98XwCOX6Bfsl/EX9Zf6F/6XwxvAB5vMG9Cb1RvZm94b4pvnG8Arm/Ab9Jv5G/2bwh/Gn8sfwA+f1B/Yn90f4Z/mH+q" +
        "f7x/AM5/4H/yfwSPFo8ojzqPTI8AXo9wj4KPlI+mj7iPyo/cjwDujwCfEp8knzafSJ9an2yfAH6fkJ+in7Sfxp/Yn+qf/J8ADq8grzKvRK9Wr2iveq+MrwCe" +
        "r7Cvwq/Ur+av+K8Kvxy/AC6/QL9Sv2S/dr+Iv5q/rL8Avr/Qv+K/9L8GzxjPKs88zwBOz2DPcs+Ez5bPqM+6z8zPAN7P8M8C3xTfJt8430rfXN8Abt+A35Lf" +
        "pN+238jf2t/s3wD+3xDvIu8070bvWO9q73zvAI7voO+y78Tv1u/o7/rvDP8AHv8w/0L/VP9m/3j/iv+c//Cu/8D/0v/k9wpUaGX/IGFib3ZlIGn/cyBhIGR1" +
        "bXD/ZWQgY29weSD/b2YgdGhlIGn/bml0aWFsIGj/aXN0b3J5IGL/dWZmZXIKZm//ciB0aGUgLWz/ejUtIChMQXL/YykgYWxnb3L/aXRobS4gVGj/aXMgaXMg" +
        "Z2X/bmVyYXRlZCD/Zm9yIHVzZQr/YXMgYSByZWf/cmVzc2lvbiA/dGVzdC4K",
    )

    private val H3_LFN = Base64.decode(
        "BAAtbGgwLQ4AAAAOAAAA6pbaTiADlzEyUgAAAAcAAAAAew0WAAAAAUxvbmcgRmlsZW5hbWUudHh0FQAAAH8gALABAAAAAOqW2k7aqtpOAAAAAGhlbGxvIHdv" +
        "cmxkIQ0KAA==",
    )

    private val H3_SUBDIR = Base64.decode(
        "BAAtbGhkLQAAAAAAAAAADJnaTiADAAAyTQAAAAcAAAAA7wUFAAAAAQwAAAACc3ViZGly/xUAAAB/AACwAQAAAAAAAAAAAAAAAAAAAAAEAC1saGQtAAAAAAAA" +
        "AAAOmdpOIAMAADJVAAAABwAAAACGpQUAAAABFAAAAAJzdWJkaXL/c3ViZGlyMv8VAAAAfwAAsAEAAAAAAAAAAAAAAAAAAAAABAAtbGgwLQ4AAAAOAAAA6pba" +
        "TiADlzEyXgAAAAcAAAAABZAOAAAAAUhFTExPLlRYVBQAAAACc3ViZGly/3N1YmRpcjL/FQAAAH8gALABAAAAAOqW2k5MqtpOAAAAAGhlbGxvIHdvcmxkIQ0K" +
        "AA==",
    )

    private val SYMLINK = Base64.decode(
        "J5UtbGhkLRMAAAAAAAAAAAAhPCABDnN5bWxpbmt8dGFyZ2V0AABVBQBQ/6EHAFHoA+gDBwBUADs9SwAAAA==",
    )

    private val AMIGA_DIRS = Base64.decode(
        "JPYtbGgwLRYAAAAGAAAAc6crVAABCzAwX0ZpbGUudHh0ijRBCwACTWFpbkRpcv8FAAAr2wAARmlsZTAxI6UtbGgwLR0AAAAGAAAAc6crVAABCkZpbGUwMS50" +
        "eHSKNEESAAJNYWluRGly/zAxX0Rpcv8FAADGUwAARmlsZTAxGUwtbGgwLRwAAAAAAAAAU6crVAABAAAAQRcAAk1haW5EaXL/MDJfRW1wdHlEaXL/BQAADzEA" +
        "ACOlLWxoMC0dAAAABgAAAHOnK1QAAQpGaWxlMDEudHh0ijRBEgACTWFpbkRpcv8wM19EaXL/BQAAwREAAEZpbGUwMST6LWxoMC0WAAAABgAAAHOnK1QAAQsw" +
        "NF9GaWxlLnR4dIo0QQsAAk1haW5EaXL/BQAAwCMAAEZpbGUwMQA=",
    )

    private val METADATA = Base64.decode(
        "QQAtbGgwLR0AAAAdAAAAMATjWgAAK21ldGFkYXRhLnR4dABUaGlzIGlzIGEgY29tbWVudCBvbiB0aGUgZmlsZS640VRoaXMgaXMgYSBmaWxlIHdpdGggbWV0" +
        "YWRhdGEKAA==",
    )

    private val LH2 = Base64.decode(
        "UAAtbGgyLRAFAAAlCwAAm+6LYSACV9FNBwBGtgMAAA4AAUxJQ0VOU0UuTUlUGwBBJWofRU3W1wGVOyxFTdbXAZU7LEVN1tcBBgAA0J4IAAAYLCnyCIbw7wgW" +
        "k++ZG+nV7MQz287NBzM0PTbaK+A41aWzoXfb6fXGuEtZ3gO5uUX4DOxZOqKundyMu1bFKLhjLPry0KcKooSqYaSabHJhJasJxR8IlUznysR0oVSdmgvj5T2p" +
        "OWKCZmj9ZcG6JeJW0V2KaJxnbeiVpYKVRlYFT1+uRruycNllmAtDjqeY8KVZo2QvA9w7e+RSGemXB7AJM53ExXC0F5GrArqSOyaDc1NEiSNALSM/eel/SiDw" +
        "zBJ7UGAvCOQ1Y8hSM0tcPR8r0J8b3qIP+4CBc6Ih/gWuowfPHFgHARy0ETWJWzpox4J8UDiUNcT7aYeZ++iHPfyf/A7/7fFq5snenHw+jPK0A9k4idaKovzQ" +
        "lYTut/L71r+5Z7+ZXgTyAcWFm4fmj53dvhY/sH9auhxTt9Rr+19/JDavpzJcTUtr2R8UfG6uUQomgVhIFRG1ODO232S8o8IG8We3alO6gfTfVONb4exT6iL0" +
        "fZglU/Mip8tmtVdhvDpi5LHFiwRvOQbqXyKbbNXcXhpH5eheNwQuVVCk5aUNXPlGYWXa467EzMMZ1urUbn3vImNlEpkOqP1Stji6vBJrJ6E5dFUWmbE+tyda" +
        "3qx7TDkLSj3VNdh1OEpKat2VJkXjjN8XfORZiHOlL1CaJGk7KxTwMlV4Do5ttezCzTd4V2okqcNiGs/H7KwtwpdT7KRhmpt8v7r9TdffhGP+wfbR2qqo+swH" +
        "rCg+5Ymuei9zIiJ0R1Zc8GomxAWToPzRAVQJRL+P9Cf3jLl4Eao71QGFlnXzUxddEj9s0mV8w4UKD1U96GjuLRRDnDEpZJcE+p7772a03IP8BQS8vu1aIPOL" +
        "xjORC91+/ZFg+prMeRLihnuDPFWoNS+3DJLSz+ZURL2G42Ka0LsDSJo++Oos6tpLP0IOjbJlOgJl4OpCETGqnuJoXvTRF/xMOQT7C+c3k4lnBm1PSzVie2rN" +
        "Jbz6ppD6h1OJJtBvskB7Zj7z51drFwmPHRBZN4LNzU2zg7gr79h0wfGGiuK7sDwcj/TncUPe6NnSnR6nAlrzwnqRy9PO68o6AGl86bPnXpIf871pqZJuu9Is" +
        "A8SPPVbHfdtOGEBOTtfftv/tfa0TgLYfbfpYe+OWqs+/+RX3YlgU0F17hxri1hEdqOwHXr7Dh8MB0YBNdBdsA23YwnN4WQ3TbbAxSv1gABSzybCrMzm45fCW" +
        "ZcoGv6AJM9YoRQEXR4/15q5aKH2Ycgdk9S40eUsylut3Z559MNsNfD2+aG6+esuhUhWqi+dLXDNwthl7qztZN1yVj9V72RjtgEd2eMjD+AHjobwGe/yfakgX" +
        "+geGRSvBTjVcuvNblTzf/3ahO6Z8fkJm3pTfIx+3WssQgZCUqIr6p6YW6HF66EXO07o2eHzPWv3/ucQazmWtLv9+OJunqAy+i5eYodC6lPHf3dEBYaxZ04/e" +
        "7brbSCZNx4tPZ4+/NHGbtYRcS9M4uOnJp81MjVLV+EmDnF/rOLxYRxhKjCr9xL/yM/O0IJtpqk+4kcENwD54+K7vtY6kT8dMswN2ZMcPV+GmJ14yhZ2nB7Av" +
        "kq5h7+me79Pddtyl/tYgZC9Z4iufHJh1sc9yX6Ce7/vKTWu71AUb33v1TYuN2qrEyzMcz/637Gr/kNt3j/ILqfKSqwoROq5GK9cn8y5h+GivdO3hRL1hE/Uh" +
        "d8/AXH3cp2x5Zu/U/LOiZ6ZZSDsbgKbmLCoA",
    )

    private val LH3 = Base64.decode(
        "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",
    )

    private val PM2 = Base64.decode(
        "F+4tcG0yLRMAAAAAEAAAAAAAACAAAUEAAHwAAAAAAAAAAAAAAAAAAAAAAAAA",
    )

    private val PM2_COMMENT = Base64.decode(
        "UH8tcG0yLRYAAACAAAAAAAAAACAACUhFTExPLlRYVISXVGhpcyBpcyBhIGNvbW1lbnQgYXR0YWNoZWQgdG8gdGhlIGZpbGUgaGVsbG8udHh0LuyoBwAAAAAA" +
            "+AAQMZA+i8k6FZWD8gAAGhoaGhoaGhoaGhoaGhoaGhoaGhoaGho=",
    )
    private val gpl2Crc = 0x4e46f4a1L

    private fun read(reader: ArchiveReader, entry: ArchiveEntry): ByteArray {
        val whole = reader.read(entry)
        val out = ByteArrayBuilder(64)
        assertEquals(whole.size.toLong(), reader.read(entry, { b, o, n -> out.append(b, o, n) }, reader.limits))
        assertContentEquals(whole, out.takeByteArray(), "streamed ${entry.name}")
        return whole
    }

    private fun single(bytes: ByteArray): Pair<ArchiveEntry, ByteArray> =
        LhaReader(ByteArrayRandomAccessSource(bytes)).use { lha -> lha.entries().single().let { it to read(lha, it) } }

    @Feature("lha", "lh4-lh7")
    @Feature("lha", "headers")
    @Test
    fun lh5AndLh7MembersDecode() {
        for ((bytes, codec) in listOf(H0_LH5 to "lh5", H2_LH7 to "lh7")) {
            val (entry, data) = single(bytes)
            assertEquals("gpl-2", entry.name)
            assertEquals(CodecId(codec), entry.codec)
            assertEquals(18_092, data.size)
            assertEquals(gpl2Crc, Crc32.of(data))
            assertEquals(0x8124, entry.unixMode)
            assertEquals(1_262_304_000L, entry.lastModifiedEpochSeconds)
        }
    }

    @Feature("lha", "lh1")
    @Test
    fun lh1MembersDecode() {
        val (entry, data) = single(LH1_64K)
        assertEquals("65536.BIN", entry.name)
        assertEquals(CodecId("lh1"), entry.codec)
        assertContentEquals(ByteArray(65_536), data)
    }

    @Feature("lha", "larc")
    @Test
    fun lz5MembersDecodeFromTheInitialRingBuffer() {
        val (entry, data) = single(LZ5)
        assertEquals("initial.bin", entry.name)
        assertEquals(CodecId("lz5"), entry.codec)
        assertEquals(4234, data.size)
        assertEquals(0xfc5d56b6L, Crc32.of(data))
    }

    @Feature("lha", "headers")
    @Feature("lha", "links")
    @Test
    fun levelThreeHeadersDirectoriesAndLinks() {
        assertEquals("Long Filename.txt" to "hello world!\r\n", single(H3_LFN).let { it.first.name to it.second.decodeToString() })
        LhaReader(ByteArrayRandomAccessSource(H3_SUBDIR)).use { lha ->
            val entries = lha.entries()
            assertEquals(listOf("subdir/", "subdir/subdir2/", "subdir/subdir2/HELLO.TXT"), entries.map { it.name })
            assertTrue(entries[0].isDirectory && entries[1].isDirectory)
            assertEquals("hello world!\r\n", read(lha, entries[2]).decodeToString())
        }
        val (link, target) = single(SYMLINK)
        assertEquals("symlink", link.name)
        assertTrue(link.isSymbolicLink)
        assertEquals("target", link.linkTarget)
        assertEquals("target", target.decodeToString())
        LhaReader(ByteArrayRandomAccessSource(AMIGA_DIRS)).use { lha ->
            val entries = lha.entries()
            assertEquals(
                listOf("MainDir/00_File.txt", "MainDir/01_Dir/File01.txt", "MainDir/02_EmptyDir/", "MainDir/03_Dir/File01.txt", "MainDir/04_File.txt"),
                entries.map { it.name },
            )
            assertTrue(entries[2].isDirectory)
            for (entry in entries.filter { !it.isDirectory }) assertEquals("File01", read(lha, entry).decodeToString())
        }
        val (commented, text) = single(METADATA)
        assertEquals("metadata.txt", commented.name)
        assertEquals("This is a comment on the file.", commented.comment)
        assertEquals("This is a file with metadata\n", text.decodeToString())
    }

    @Feature("lha", "lh2")
    @Test
    fun lh2MembersDecode() {
        // The MIT license (2,853 bytes) that UNLHA32 2.67a packed with -jm5; lhasa cannot read it.
        val (entry, data) = single(LH2)
        assertEquals("LICENSE.MIT", entry.name)
        assertEquals(2853, data.size)
        assertEquals(0x2cfe6fc4L, Crc32.of(data))
        assertTrue(data.decodeToString().startsWith("The MIT License (MIT)"))
    }

    @Feature("lha", "lh3", Support.Refused)
    @Test
    fun lh3MembersAreRefused() {
        LhaReader(ByteArrayRandomAccessSource(LH3)).use { lha ->
            val entry = lha.entries().single()
            assertFailsWith<ArchiveUnsupportedException> { lha.read(entry) }
        }
    }

    @Feature("lha", "pm")
    @Test
    fun pmarcMembers() {
        // "hello world" and spaces to 128 bytes, then PMarc's ^Z padding, as lhasa's lha x extracts it.
        val (entry, data) = single(PM2_COMMENT)
        assertEquals("HELLO.TXT", entry.name)
        assertEquals(CodecId("pm2"), entry.codec)
        assertEquals(128, data.size)
        assertEquals(0x906330c5L, Crc32.of(data))
        assertTrue(data.decodeToString().startsWith("hello world"))
        // A -pm2- code tree with more codes than its tables hold (GHSA-j2m3-h278-rrg9) is damage.
        LhaReader(ByteArrayRandomAccessSource(PM2)).use { lha ->
            assertFailsWith<ArchiveFormatException> { lha.read(lha.entries().single()) }
        }
    }

    @Feature("sniff", "signatures")
    @Test
    fun sniffsAndOpens() {
        for (bytes in listOf(H0_LH5, H2_LH7, LH1_64K, LZ5, H3_LFN, SYMLINK, AMIGA_DIRS)) {
            assertEquals(ArchiveFormat.LHA, Magic.sniff(bytes))
            ArchiveKodec.open(bytes).use { assertEquals(ArchiveFormat.LHA, it.format) }
        }
    }

    @Test
    fun damageFailsACheck() {
        // A changed byte of member data fails its CRC-16.
        val data = H0_LH5.copyOf()
        data[1000] = (data[1000] + 1).toByte()
        LhaReader(ByteArrayRandomAccessSource(data)).use { lha ->
            assertFailsWith<ArchiveFormatException> { lha.read(lha.entries().single()) }
        }
        // A changed header byte fails the level 0 header checksum or the level 2 header CRC-16.
        for (bytes in listOf(H0_LH5, H2_LH7)) {
            val header = bytes.copyOf()
            header[15] = (header[15] + 1).toByte()
            assertFailsWith<ArchiveFormatException> { LhaReader(ByteArrayRandomAccessSource(header)).entries() }
        }
        // A member cut short lists, then fails to read.
        LhaReader(ByteArrayRandomAccessSource(H0_LH5.copyOf(3000))).use { lha ->
            assertFailsWith<ArchiveException> { lha.read(lha.entries().single()) }
        }
    }

    @Test
    fun anyDamageFailsAsAnArchiveException() {
        val random = Random(23)
        for (bytes in listOf(H0_LH5, H2_LH7, LH1_64K, LZ5, H3_SUBDIR, SYMLINK, LH2)) {
            for (length in listOf(0, 1, 21, 22, 30, bytes.size / 2)) {
                try {
                    LhaReader(ByteArrayRandomAccessSource(bytes.copyOf(length))).use { lha -> lha.entries().forEach { lha.read(it) } }
                } catch (_: ArchiveException) {
                }
            }
            repeat(150) {
                val broken = bytes.copyOf()
                repeat(1 + random.nextInt(4)) { broken[random.nextInt(broken.size)] = random.nextInt(256).toByte() }
                try {
                    LhaReader(ByteArrayRandomAccessSource(broken)).use { lha -> lha.entries().forEach { lha.read(it) } }
                } catch (_: ArchiveException) {
                }
            }
        }
    }

    @Test
    fun limitsAreChecked() {
        LhaReader(ByteArrayRandomAccessSource(H0_LH5), ArchiveLimits { maxUncompressedBytes = 18_091 }).use { lha ->
            assertFailsWith<DecompressionBombException> { lha.read(lha.entries().single()) }
        }
        // A -lh7- member keeps a ring buffer larger than 32 KiB, declared before decoding.
        LhaReader(ByteArrayRandomAccessSource(H2_LH7), ArchiveLimits { maxDecoderMemory = 32_768 }).use { lha ->
            assertFailsWith<DecompressionBombException> { lha.read(lha.entries().single()) }
        }
    }

    @Feature("lha", "headers")
    @Test
    fun utf16NamesTakeThePlaceOfTheOthers() {
        // A level 2 header as UNLHA32 writes it: 0x01 and 0x02 hold names with '_' for what the
        // code page lacks, 0x44 and 0x45 the UTF-16 names (0xFFFF between directories).
        fun u16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
        fun u32(v: Int) = u16(v) + u16(v ushr 16)
        fun utf16(text: String) = text.flatMap { u16(it.code).toList() }.toByteArray()
        fun ext(type: Int, data: ByteArray) = u16(3 + data.size) + byteArrayOf(type.toByte()) + data
        val extended = ext(0x01, "___.txt".encodeToByteArray()) + ext(0x02, byteArrayOf('d'.code.toByte(), 0xFF.toByte(), '_'.code.toByte(), 0xFF.toByte())) +
            ext(0x44, utf16("\u30C6\u30B9\u30C8.txt")) + ext(0x45, utf16("d\uFFFF\u00E9\uFFFF"))
        val header = "-lh0-".encodeToByteArray() + u32(0) + u32(0) + u32(1_700_000_000) + byteArrayOf(0x20, 2) + u16(0) + byteArrayOf('U'.code.toByte())
        val length = 2 + header.size + extended.size + 2
        val archive = u16(length) + header + extended + u16(0) + byteArrayOf(0)
        val (entry, data) = single(archive)
        assertEquals("d/\u00E9/\u30C6\u30B9\u30C8.txt", entry.name)
        assertEquals(0, data.size)
    }

    @Feature("lha", "sfx")
    @Test
    fun selfExtractingArchivesAreReadPastTheirStub() {
        // An executable stub, holding a method-like string that is no header, then the archive.
        val stub = ByteArray(40_000) { (it * 31 + 7).toByte() }
        stub[0] = 'M'.code.toByte(); stub[1] = 'Z'.code.toByte()
        "xx-lh5-".encodeToByteArray().copyInto(stub, 1000)
        stub[1020] = 2
        for (archive in listOf(H0_LH5, H2_LH7)) {
            val (plain, data) = single(archive)
            val (found, foundData) = single(stub + archive)
            assertEquals(plain.name, found.name)
            assertEquals(plain.dataOffset + stub.size, found.dataOffset)
            assertContentEquals(data, foundData)
        }
        assertFailsWith<ArchiveFormatException> { LhaReader(ByteArrayRandomAccessSource(stub)).use { it.entries() } }
    }
}
