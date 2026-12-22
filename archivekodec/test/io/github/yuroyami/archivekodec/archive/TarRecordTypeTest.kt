package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.tar.TarReader
import io.github.yuroyami.archivekodec.archive.tar.TarStreamReader
import io.github.yuroyami.archivekodec.codec.ByteSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TarRecordTypeTest {
    private fun header(name: String, type: Char, sizeField: ByteArray): ByteArray {
        val h = ByteArray(512)
        name.encodeToByteArray().copyInto(h)
        "0000755".encodeToByteArray().copyInto(h, 100)
        sizeField.copyInto(h, 124)
        h[156] = type.code.toByte()
        "ustar\u000000".encodeToByteArray().copyInto(h, 257)
        for (i in 148 until 156) h[i] = 32
        h.sumOf { it.toInt() and 0xFF }.toString(8).padStart(6, '0').encodeToByteArray().copyInto(h, 148)
        h[154] = 0
        h[155] = 32
        return h
    }

    @Test
    fun linksWithASizeDoNotHideTheFollowingFile() {
        val body = ByteArray(512).also { "DATA".encodeToByteArray().copyInto(it) }
        val real = header("real", '0', "00000000004".encodeToByteArray()) + body
        val hidden = header("hidden.txt", '0', "00000000004".encodeToByteArray()) + body
        for (type in listOf('1', '2')) {
            val bytes = real + header("l", type, "00000002000".encodeToByteArray()) + hidden + ByteArray(1024)
            assertEquals(listOf("real", "l", "hidden.txt"), TarReader(ByteArrayRandomAccessSource(bytes)).entries().map { it.name })
            val stream = TarStreamReader(ByteSource.of(bytes))
            assertEquals(listOf("real", "l", "hidden.txt"), generateSequence { stream.next()?.name }.toList())
        }
    }

    @Test
    fun aHardLinkInAPaxArchiveMayCarryData() {
        val body = ByteArray(512).also { "DATA".encodeToByteArray().copyInto(it) }
        val record = "11 path=ab\n".encodeToByteArray()
        val pax = header("pax", 'x', "00000000013".encodeToByteArray()) + record.copyOf(512)
        val bytes = pax + header("real", '0', "00000000004".encodeToByteArray()) + body +
            header("l", '1', "00000000004".encodeToByteArray()) + body +
            header("last", '0', "00000000004".encodeToByteArray()) + body + ByteArray(1024)
        assertEquals(listOf("ab", "l", "last"), TarReader(ByteArrayRandomAccessSource(bytes)).entries().map { it.name })
    }

    @Test
    fun nonDataTypesDoNotSkipTheFollowingFile() {
        val body = ByteArray(512).also { "DATA".encodeToByteArray().copyInto(it) }
        val regular = header("after.txt", '0', "00000000004".encodeToByteArray()) + body
        val sizes = listOf(
            "00000001000".encodeToByteArray(),
            "77777777777".encodeToByteArray(),
            byteArrayOf(0x80.toByte(), 0, 0, 0, 0x7F, -1, -1, -1, -1, -1, -1, -1),
        )
        for (type in listOf('3', '4', '5', '6')) {
            for (size in sizes) {
                val bytes = header(if (type == '5') "d/" else "special", type, size) + regular + ByteArray(1024)
                val reader = TarReader(ByteArrayRandomAccessSource(bytes))
                val entries = reader.entries()
                // Every type lists: devices and FIFOs with their type and no data, before the file.
                assertEquals(2, entries.size)
                val expected = when (type) {
                    '3' -> EntryType.CHARACTER_DEVICE
                    '4' -> EntryType.BLOCK_DEVICE
                    '6' -> EntryType.FIFO
                    else -> EntryType.DIRECTORY
                }
                assertEquals(expected, entries.first().type)
                assertEquals(0L, entries.first().size)
                val file = entries.last()
                assertEquals("after.txt", file.name)
                assertEquals(4L, file.size)
                assertContentEquals("DATA".encodeToByteArray(), reader.read(file))
                if (type == '5') {
                    assertTrue(entries.first().isDirectory)
                    assertEquals(0L, entries.first().size)
                    assertContentEquals(byteArrayOf(), reader.read(entries.first()))
                }
            }
        }
    }

    private fun block(text: String) = ByteArray(512).also { text.encodeToByteArray().copyInto(it) }

    /** A pax record `length key=value\n`, its length counting itself. */
    private fun paxRecord(key: String, value: String): ByteArray {
        val body = " $key=$value\n"
        var length = body.length + 1
        while ((length.toString() + body).length != length) length = (length.toString() + body).length
        return (length.toString() + body).encodeToByteArray()
    }

    private fun pax(type: Char, record: ByteArray) =
        header("pax", type, record.size.toString(8).padStart(11, '0').encodeToByteArray()) + record.copyOf(512)

    private fun streamNames(bytes: ByteArray): List<String> {
        val reader = io.github.yuroyami.archivekodec.archive.tar.TarStreamReader(io.github.yuroyami.archivekodec.codec.ByteSource.of(bytes))
        return generateSequence { reader.next() }.map { it.name }.toList()
    }

    @Test
    fun aSizeEndsAtItsFirstNul() {
        // GNU tar and Python read "0000001\u00000000" as 1: the digits after the NUL are no part of it.
        val bytes = header("a.txt", '0', "0000001\u00000000".encodeToByteArray()) + block("A") +
            header("evil.sh", '0', "00000000006".encodeToByteArray()) + block("rm -rf") +
            header("c.txt", '0', "00000000001".encodeToByteArray()) + block("C") + ByteArray(1024)
        val entries = TarReader(ByteArrayRandomAccessSource(bytes)).entries()
        assertEquals(listOf("a.txt" to 1L, "evil.sh" to 6L, "c.txt" to 1L), entries.map { it.name to it.size })
        assertEquals(listOf("a.txt", "evil.sh", "c.txt"), streamNames(bytes))
    }

    @Test
    fun unknownTypesAreRegularFilesAndAVolumeLabelIsSkipped() {
        val bytes = header("label", 'V', "00000000000".encodeToByteArray()) +
            header("run.sh", 'Q', "00000000004".encodeToByteArray()) + block("echo") + ByteArray(1024)
        val reader = TarReader(ByteArrayRandomAccessSource(bytes))
        val entry = reader.entries().single()
        assertEquals("run.sh", entry.name)
        assertContentEquals("echo".encodeToByteArray(), reader.read(entry))
        assertEquals(listOf("run.sh"), streamNames(bytes))
    }

    @Test
    fun anEmptyPaxValueDeletesTheKeyword() {
        // A global path is deleted by an empty local one, so the header's own name stands.
        val bytes = pax('g', paxRecord("path", "global.txt")) + pax('x', paxRecord("path", "")) +
            header("own.txt", '0', "00000000001".encodeToByteArray()) + block("A") + ByteArray(1024)
        assertEquals(listOf("own.txt"), TarReader(ByteArrayRandomAccessSource(bytes)).entries().map { it.name })
        assertEquals(listOf("own.txt"), streamNames(bytes))
    }

    @Test
    fun aPartialRecordOfZerosEndsTheArchive() {
        val bytes = header("a.txt", '0', "00000000001".encodeToByteArray()) + block("A") + ByteArray(100)
        assertEquals(listOf("a.txt"), TarReader(ByteArrayRandomAccessSource(bytes)).entries().map { it.name })
    }
}
