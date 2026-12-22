package io.github.yuroyami.archivekodec.js

import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.khronos.webgl.Uint8Array

class JsExportsTest {
    private val hello = "hello".encodeToByteArray().toUint8()

    @Test
    fun codecsRoundTrip() {
        assertBytes(hello, gunzip(gzip(hello)))
        assertBytes(hello, inflate(deflate(hello, 0)))
        assertBytes(hello, unzlib(zlib(hello, 9)))
        assertBytes(hello, unlz4(lz4(hello)))
        assertBytes(hello, decompressAny(compress("zlib", hello)))
        assertEquals("gzip", sniff(gzip(hello)))
        assertTrue("deflate" in codecs())
    }

    @Test
    fun theLevelAppliesWhateverTheCaseOfTheName() {
        val data = "level test ".repeat(500).encodeToByteArray().toUint8()
        for (name in listOf("gzip", "zlib", "deflate")) {
            for (spelling in listOf(name, name.uppercase(), name.replaceFirstChar { it.uppercase() })) {
                assertBytes(compress(name, data, 0), compress(spelling, data, 0), spelling)
                assertBytes(compress(name, data, 9), compress(spelling, data, 9), spelling)
            }
            assertTrue(compress(name, data, 0).length > compress(name, data, 9).length, name)
        }
    }

    @Test
    fun theLevelReachesEveryCodecThatHasLevels() {
        // Words in no order: at the highest level, zstd itself stores a text that repeats every 1000 lines in more bytes.
        val random = Random(314)
        val words = List(300) { List(3 + random.nextInt(8)) { 'a' + random.nextInt(26) }.joinToString("") }
        val text = List(20_000) { words[random.nextInt(words.size)] }.joinToString(" ").encodeToByteArray().toUint8()
        for ((name, low, high) in listOf(Triple("zstd", 1, 19), Triple("brotli", 0, 11), Triple("lz4", 1, 9), Triple("xz", 0, 9), Triple("gzip", 1, 12))) {
            val small = compress(name, text, high)
            assertTrue(small.length < compress(name, text, low).length, name)
            assertBytes(text, decompress(name, small), name)
        }
        assertFailsWith<IllegalArgumentException> { compress("zstd", text, 99) }
        assertFailsWith<IllegalArgumentException> { compress("snappy", text, 1) }
        assertFailsWith<IllegalArgumentException> { gzip("text".unsafeCast<Uint8Array>()) }
    }

    @Test
    fun aViewIntoALargerBufferIsReadAsThatView() {
        val whole = Uint8Array(100)
        val part = Uint8Array(whole.buffer, 10, 5)
        assertEquals(5, gunzip(gzip(part)).length)
    }

    @Test
    fun failuresCarryTheirKind() {
        fun kindOf(block: () -> Unit): Any? = assertFails(block).asDynamic().kind
        assertEquals("limit", kindOf { gunzip(gzip(Uint8Array(5000)), 100.0) })
        assertEquals("format", kindOf { open(ByteArray(64) { 0x50 }.toUint8(), "zip") })
        assertEquals("format", kindOf { gunzip(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0).toUint8()) })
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
        val packed = gzip(Uint8Array(5000))
        assertFailsWith<DecompressionBombException> { gunzip(packed, 4999.0) }
        assertEquals(5000, gunzip(packed, 5000.0).length)
        assertFailsWith<IllegalArgumentException> { gunzip(packed, -1.0) }
        assertFailsWith<IllegalArgumentException> { gunzip(packed, Double.NaN) }
    }

    @Test
    fun zipThenOpen() {
        val archive = open(zip(arrayOf(ZipMember("a.txt", hello), ZipMember("a.txt", Uint8Array(3)))))
        assertEquals("zip", archive.format)
        val entries = archive.entries
        assertEquals(listOf("a.txt", "a.txt"), entries.map { it.name })
        assertEquals(5.0, entries[0].size)
        assertEquals(1, entries[1].index)
        // The last of two members with one name wins, as in ArchiveReader.entry(name).
        assertBytes(Uint8Array(3), archive.read("a.txt"))
        assertBytes(hello, archive.readAt(0))
        assertFailsWith<IllegalArgumentException> { archive.read("b.txt") }
        assertFailsWith<IllegalArgumentException> { archive.readAt(2) }
        archive.close()
    }
}
