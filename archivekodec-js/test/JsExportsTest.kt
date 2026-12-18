package io.github.yuroyami.archivekodec.js

import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JsExportsTest {
    private val hello = "hello".encodeToByteArray()

    @Test
    fun codecsRoundTrip() {
        assertContentEquals(hello, gunzip(gzip(hello)))
        assertContentEquals(hello, inflate(deflate(hello, 0)))
        assertContentEquals(hello, unzlib(zlib(hello, 9)))
        assertContentEquals(hello, unlz4(lz4(hello)))
        assertContentEquals(hello, decompressAny(compress("zlib", hello)))
        assertEquals("gzip", sniff(gzip(hello)))
        assertTrue("deflate" in codecs())
    }

    @Test
    fun theLevelAppliesWhateverTheCaseOfTheName() {
        val data = "level test ".repeat(500).encodeToByteArray()
        for (name in listOf("gzip", "zlib", "deflate")) {
            for (spelling in listOf(name, name.uppercase(), name.replaceFirstChar { it.uppercase() })) {
                assertContentEquals(compress(name, data, 0), compress(spelling, data, 0), spelling)
                assertContentEquals(compress(name, data, 9), compress(spelling, data, 9), spelling)
            }
            assertTrue(compress(name, data, 0).size > compress(name, data, 9).size, name)
        }
    }

    @Test
    fun failuresCarryTheirKind() {
        fun kindOf(block: () -> Unit): Any? = assertFails(block).asDynamic().kind
        assertEquals("limit", kindOf { gunzip(gzip(ByteArray(5000)), 100.0) })
        assertEquals("format", kindOf { open(ByteArray(64) { 0x50 }, "zip") })
        assertEquals("format", kindOf { gunzip(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0)) })
        assertEquals("unsupported", kindOf { compress("no-such-codec", hello) })
        val locked = zip(arrayOf(ZipMember("a.txt", hello)), password = "secret")
        assertEquals("password", kindOf { open(locked).read("a.txt") })
        assertEquals("password", kindOf { open(locked, password = "wrong").read("a.txt") })
        val archive = open(zip(arrayOf(ZipMember("a.txt", hello))))
        archive.close()
        assertEquals("closed", kindOf { archive.read("a.txt") })
        assertEquals(null, kindOf { gunzip(gzip(hello), -1.0) })
    }

    @Test
    fun maxBytesCapsOutput() {
        val packed = gzip(ByteArray(5000))
        assertFailsWith<DecompressionBombException> { gunzip(packed, 4999.0) }
        assertEquals(5000, gunzip(packed, 5000.0).size)
        assertFailsWith<IllegalArgumentException> { gunzip(packed, -1.0) }
        assertFailsWith<IllegalArgumentException> { gunzip(packed, Double.NaN) }
    }

    @Test
    fun zipThenOpen() {
        val archive = open(zip(arrayOf(ZipMember("a.txt", hello), ZipMember("a.txt", ByteArray(3)))))
        assertEquals("zip", archive.format)
        val entries = archive.entries
        assertEquals(listOf("a.txt", "a.txt"), entries.map { it.name })
        assertEquals(5.0, entries[0].size)
        assertEquals(1, entries[1].index)
        // The last of two members with one name wins, as in ArchiveReader.entry(name).
        assertContentEquals(ByteArray(3), archive.read("a.txt"))
        assertContentEquals(hello, archive.readAt(0))
        assertFailsWith<IllegalArgumentException> { archive.read("b.txt") }
        assertFailsWith<IllegalArgumentException> { archive.readAt(2) }
        archive.close()
    }
}
