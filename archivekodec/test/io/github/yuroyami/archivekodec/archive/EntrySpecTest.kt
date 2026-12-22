package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class EntrySpecTest {
    @Test
    fun aSpecOwnsItsBytes() {
        val input = byteArrayOf(1, 2, 3)
        val spec = EntrySpec.file("a", input)
        input.fill(9)
        spec.data!!.fill(8)
        assertNotSame(spec.data, spec.data)
        assertContentEquals(byteArrayOf(1, 2, 3), spec.data)
    }

    @Test
    fun aReusedBuilderCannotChangeWhatItBuilt() {
        val builder = EntrySpec.Builder("a").apply { data(byteArrayOf(1, 2, 3)) }
        val first = builder.build()
        builder.name = "b"
        builder.method = CodecId.STORE
        builder.data(byteArrayOf(4))
        val second = builder.build()
        assertEquals("a", first.name)
        assertEquals(null, first.method)
        assertContentEquals(byteArrayOf(1, 2, 3), first.data)
        assertEquals("b", second.name)
        assertEquals(CodecId.STORE, second.method)
        assertContentEquals(byteArrayOf(4), second.data)
    }

    @Test
    fun aCopyLeavesTheOriginalAlone() {
        val original = EntrySpec.file("a", byteArrayOf(1)) { method = CodecId.STORE; comment = "c" }
        val changed = original.copy { name = "b"; data(byteArrayOf(2)) }
        assertEquals("a", original.name)
        assertContentEquals(byteArrayOf(1), original.data)
        assertEquals("b", changed.name)
        assertEquals(CodecId.STORE, changed.method)
        assertEquals("c", changed.comment)
        assertContentEquals(byteArrayOf(2), changed.data)
        val error = IllegalArgumentException("invalid configuration")
        assertEquals(error, assertFailsWith<IllegalArgumentException> { original.copy { name = "x"; throw error } })
        assertEquals("a", original.name)
    }

    @Test
    fun descriptionsStayShortAndPrintableForAnyName() {
        val payload = ByteArray(1_000_000)
        val surrogate = 0xD800.toChar().toString()
        for (name in listOf("a", "x".repeat(1_000_000), "\n\t\r\\\"\u0000".repeat(1000), "x".repeat(95) + "😀tail", surrogate + "tail")) {
            val spec = EntrySpec.file(name, payload)
            val description = spec.toString()
            assertTrue(description.length < 250, "Description has ${description.length} characters")
            assertTrue("size=1000000" in description, description)
            assertTrue(description.none { it == '\n' || it == '\r' || it == '\u0000' })
            description.encodeToByteArray(throwOnInvalidSequence = true)
            assertEquals(name, spec.name)
        }
        assertTrue("size=unknown" in EntrySpec("s") { data(ByteSource.of(payload)) }.toString())
    }

    @Test
    fun aWriterStoresTheOwnedBytesInBothOfItsMethods() {
        for (method in listOf(CodecId.STORE, CodecId.DEFLATE)) {
            val expected = ByteArray(257) { it.toByte() }
            val input = expected.copyOf()
            val spec = EntrySpec.file("a", input) { this.method = method }
            input.fill(9)
            spec.data!!.fill(8)
            ZipReader(ByteArrayRandomAccessSource(ZipWriter.write(listOf(spec)))).use { reader ->
                val entry = reader.entries().single()
                assertEquals(method, entry.codec)
                assertEquals(expected.size.toLong(), entry.size)
                assertContentEquals(expected, reader.read(entry))
            }
        }
    }
}
