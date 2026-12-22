package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.archive.ar.ArReader
import io.github.yuroyami.archivekodec.archive.ar.ArStreamWriter
import io.github.yuroyami.archivekodec.archive.ar.ArWriteOptions
import io.github.yuroyami.archivekodec.archive.ar.ArWriter
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.Feature

class ArWriterTest {
    private fun read(files: List<EntrySpec>): Pair<List<String>, List<ByteArray>> {
        val reader = ArReader(ByteArrayRandomAccessSource(ArWriter.write(files)))
        try {
            val entries = reader.entries()
            return entries.map { it.name } to entries.map { reader.read(it) }
        } finally {
            reader.close()
        }
    }

    @Test
    fun emptyArchiveIsExactlyTheMagic() {
        assertContentEquals("!<arch>\n".encodeToByteArray(), ArWriter.write(emptyList()))
        assertEquals(emptyList(), read(emptyList()).first)
    }

    @Feature("ar", "write")
    @Test
    fun shortMembersUseFixedHeadersAndNewlinePadding() {
        val files = listOf(plainFile("odd", byteArrayOf(1, 2, 3)), plainFile("empty", byteArrayOf()))
        val archive = ArWriter.write(files)
        assertEquals(132, archive.size)
        assertEquals("odd/            ", archive.decodeToString(8, 24))
        assertEquals("0           ", archive.decodeToString(24, 36))
        assertEquals("0     0     100644  3         `\n", archive.decodeToString(36, 68))
        assertEquals(10, archive[71].toInt())
        assertEquals("empty/          ", archive.decodeToString(72, 88))
        val (names, bodies) = read(files)
        assertEquals(listOf("odd", "empty"), names)
        assertContentEquals(byteArrayOf(1, 2, 3), bodies[0])
        assertContentEquals(byteArrayOf(), bodies[1])
    }

    @Feature("ar", "write")
    @Test
    fun longUnicodeAndSpaceNamesRoundTripWithoutNormalization() {
        val names = listOf("123456789012345", "1234567890123456", "12345678901234567", "雪雪雪雪雪", "雪雪雪雪雪雪", " leading", "trailing ", "inner space", "#1")
        val files = names.mapIndexed { index, name -> plainFile(name, ByteArray(index) { index.toByte() }) }
        val (restored, bodies) = read(files)
        assertEquals(names, restored)
        for (i in files.indices) assertContentEquals(files[i].data!!, bodies[i])
    }

    @Feature("ar", "write")
    @Test
    fun duplicateNamesKeepOrderAndReuseOnlyTheNameTable() {
        val name = "a-long-duplicate-member-name"
        val files = listOf(plainFile(name, byteArrayOf(1)), plainFile(name, byteArrayOf(2)))
        val archive = ArWriter.write(files)
        assertEquals("//              ", archive.decodeToString(8, 24))
        val tableSize = archive.decodeToString(56, 66).trim().toInt()
        assertEquals(name.encodeToByteArray().size + 2, tableSize)
        val (names, bodies) = read(files)
        assertEquals(listOf(name, name), names)
        assertContentEquals(byteArrayOf(1), bodies[0])
        assertContentEquals(byteArrayOf(2), bodies[1])
    }

    @Test
    fun everyHeaderStartsEvenForOddNameTablesAndBodies() {
        for (name in listOf("1234567890123456", "12345678901234567")) {
            val archive = ArWriter.write(listOf(plainFile(name, byteArrayOf(1)), plainFile("last", byteArrayOf(2, 3))))
            var at = 8
            var records = 0
            while (at < archive.size) {
                assertEquals(0, at % 2)
                assertEquals("`\n", archive.decodeToString(at + 58, at + 60))
                val size = archive.decodeToString(at + 48, at + 58).trim().toInt()
                if (size % 2 == 1) assertEquals(10, archive[at + 60 + size].toInt())
                at += 60 + size + size % 2
                records++
            }
            assertEquals(archive.size, at)
            assertEquals(3, records)
        }
    }

    @Test
    fun metadataUsesDecimalFieldsAndOctalModeIncludingFieldBoundaries() {
        val file = plainFile("meta", byteArrayOf()) {
            modificationTime = 999_999_999_999L
            uid = 999_999
            gid = 123_456
            mode = 0xFFF
        }
        val archive = ArWriter.write(listOf(file))
        assertEquals("999999999999999999123456107777  0         `\n", archive.decodeToString(24, 68))
        assertContentEquals(archive, ArWriter.write(listOf(file)))
    }

    @Test
    fun metadataThatFitsNoFieldIsRefusedBeforeAnyByte() {
        val refused = listOf<EntryFields.() -> Unit>(
            { modificationTime = -1 }, { modificationTime = 1_000_000_000_000L }, { uid = 1_000_000 }, { gid = 1_000_000 },
        )
        for (fields in refused) {
            assertFailsWith<ArchiveFormatException> { ArWriter.write(listOf(plainFile("meta", byteArrayOf(), fields))) }
            val stream = ArStreamWriter { _, _, _ -> error("nothing may be written") }
            assertFailsWith<ArchiveFormatException> { stream.put(plainFile("meta", byteArrayOf(), fields)) }
        }
    }

    @Test
    fun streamedAndBufferedArchivesHoldTheSameBytes() {
        val files = listOf(plainFile("a.o", ByteArray(3) { 1 }), plainFile("a-name-past-sixteen-bytes.o", ByteArray(4) { 2 }), plainFile("empty", ByteArray(0)))
        for (style in ArWriter.NameStyle.entries) {
            val options = ArWriteOptions { nameStyle = style; symbols = mapOf("a.o" to listOf("one"), "empty" to listOf("two")) }
            val out = ByteArrayBuilder(256)
            val size = ArWriter.write(files, { b, o, n -> out.append(b, o, n) }, options)
            assertEquals(out.size.toLong(), size)
            assertContentEquals(ArWriter.write(files, options), out.takeByteArray(), style.name)
        }
        val stream = ByteArrayBuilder(256)
        ArStreamWriter { b, o, n -> stream.append(b, o, n) }.apply { files.forEach { put(it) }; finish(); finish() }
        assertContentEquals(ArWriter.write(files, ArWriteOptions { nameStyle = ArWriter.NameStyle.BSD }), stream.takeByteArray())
    }

    @Test
    fun optionsThatContradictTheWriterAreRefused() {
        val file = listOf(plainFile("a.o", byteArrayOf(1)))
        assertFailsWith<IllegalArgumentException> { ArWriteOptions { thin = true; nameStyle = ArWriter.NameStyle.BSD } }
        assertFailsWith<IllegalArgumentException> { ArWriteOptions { symbols = mapOf("a.o" to listOf("")) } }
        assertFailsWith<ArchiveFormatException> { ArWriter.write(file, ArWriteOptions { symbols = mapOf("b.o" to listOf("x")) }) }
        assertFailsWith<IllegalArgumentException> { ArStreamWriter({ _, _, _ -> }, ArWriteOptions { thin = true }) }
        assertFailsWith<IllegalArgumentException> { ArStreamWriter({ _, _, _ -> }, ArWriteOptions { symbols = mapOf("a.o" to listOf("x")) }) }
    }

    @Test
    fun namesRejectPathsReservedIndicesControlsAndMalformedUnicode() {
        val names = listOf(".", "..", "a/b", "../x", "a\\b", "C:x", "a\u0000b", "a\nb", "a\rb", "a\tb", "a\u007fb", "\uD800", "\uDC00",
            "__.SYMDEF", "__.SYMDEF SORTED", "__.SYMDEF_64", "__.SYMDEF_64 SORTED", "/SYM64")
        for (name in names) {
            val error = assertFailsWith<ArchiveFormatException>(name) { ArWriter.write(listOf(plainFile(name, byteArrayOf()))) }
            assertEquals(name, error.entryName)
        }
    }

    @Test
    fun anImpossibleHeaderCountFailsBeforeTraversingTheList() {
        val files = object : AbstractList<EntrySpec>() {
            override val size = 50_000_000
            override fun get(index: Int): EntrySpec = error("must reject before reading members")
        }
        assertFailsWith<ArchiveSizeException> { ArWriter.write(files) }
    }

    @Test
    fun bsdNamesRoundTripInlineAndInTheField() {
        val long = "a-member-name-longer-than-sixteen.o"
        val files = listOf(
            plainFile("short.o", "odd".encodeToByteArray()),
            plainFile(long, "even".encodeToByteArray()),
            plainFile("with space", "x".encodeToByteArray()),
        )
        val bsd = ArWriter.write(files, ArWriteOptions { nameStyle = ArWriter.NameStyle.BSD })
        val text = bsd.decodeToString()
        assertTrue("#1/${long.length}" in text && "//" !in text)
        assertTrue(ArWriter.write(files).decodeToString().contains("//"))
        ArReader(ByteArrayRandomAccessSource(bsd)).use { reader ->
            val entries = reader.entries()
            assertEquals(listOf("short.o", long, "with space"), entries.map { it.name })
            assertEquals(listOf(3L, 4L, 1L), entries.map { it.size })
            assertContentEquals("even".encodeToByteArray(), reader.read(entries[1]))
            assertContentEquals("x".encodeToByteArray(), reader.read(entries[2]))
        }
    }
}
