package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.fast.FastCodecs
import io.github.yuroyami.archivekodec.codec.lz4.Lz4
import io.github.yuroyami.archivekodec.codec.lz4.Lz4BlockSize
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Dictionary
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import io.github.yuroyami.archivekodec.hex
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Lz4DictionaryTest {
    private val dictionaryText = "The quick brown fox jumps over the lazy dog. Pack my box with five dozen liquor jugs. " +
        "How vexingly quick daft zebras jump! Sphinx of black quartz, judge my vow."
    private val content = ("Sphinx of black quartz, judge my vow; the quick brown fox jumps over the lazy dog; " +
        "pack my box with five dozen liquor jugs.").encodeToByteArray()
    private val dictionary = Lz4Dictionary.of(dictionaryText.encodeToByteArray())

    // liblz4 1.9.4, LZ4F_compressFrame_usingCDict at level 9, linked 64 KiB blocks, a content
    // checksum and dictionary ID 0x12345678 (the lz4 tool writes no ID).
    private val namedFrame = hex("04224d186540785634123f180000000f2500113f3b2074c600173f3b2070c6000f506a7567732e000000003cb340b3")

    // lz4 1.9.4: lz4 -9 -D dictionary, which names no dictionary ID.
    private val unnamedFrame = hex("04224d186440a7180000000f2500113f3b2074c600173f3b2070c6000f506a7567732e000000003cb340b3")

    @Feature("lz4", "dictionary")
    @Test
    fun readsFramesThatNameADictionaryAndFramesThatDoNot() {
        assertContentEquals(content, Lz4.frameDecompress(unnamedFrame, ArchiveLimits.DEFAULT, listOf(dictionary)))
        assertContentEquals(content, FastCodecs.lz4Decoder(dictionary).decompress(namedFrame))
        // A frame naming an ID takes the dictionary with that ID over one without.
        val other = Lz4Dictionary.of("unrelated words, nothing alike".encodeToByteArray())
        val named = Lz4Dictionary.of(dictionaryText.encodeToByteArray(), 0x12345678)
        assertContentEquals(content, FastCodecs.lz4Decoder(other, named).decompress(namedFrame))
        // Streamed, as the core reads members.
        val out = ByteArrayBuilderSink()
        assertEquals(content.size.toLong(), FastCodecs.lz4Decoder(named).decompress(ByteSource.of(namedFrame), out, ArchiveLimits.DEFAULT))
        assertContentEquals(content, out.bytes())
    }

    @Test
    fun missingOrWrongDictionariesFail() {
        val unsupported = assertFailsWith<ArchiveUnsupportedException> { Lz4.frameDecompress(namedFrame) }
        assertTrue(unsupported.message!!.contains("dictionary ID 305419896"), unsupported.toString())
        val wrong = Lz4Dictionary.of(dictionaryText.encodeToByteArray(), 7)
        val format = assertFailsWith<ArchiveFormatException> { FastCodecs.lz4Decoder(wrong).decompress(namedFrame) }
        assertTrue(format.message!!.contains("none of those given"), format.toString())
        assertFailsWith<ArchiveFormatException> { Lz4.frameDecompress(unnamedFrame) }
        // A dictionary too short for a match's offset is malformed data, not a missing dictionary.
        val short = Lz4Dictionary.of(dictionaryText.takeLast(20).encodeToByteArray())
        assertFailsWith<ArchiveFormatException> { FastCodecs.lz4Decoder(short).decompress(unnamedFrame) }
        // The dictionary counts towards the decoder memory limit.
        assertFailsWith<DecompressionBombException> {
            FastCodecs.lz4Decoder(dictionary).decompress(unnamedFrame, ArchiveLimits { maxDecoderMemory = 100 })
        }
    }

    @Feature("lz4", "dictionary-encode")
    @Test
    fun everyLevelAndBlockModeRoundTripsWithADictionary() {
        val text = buildString { var i = 0; while (length < 300_000) append(dictionaryText.split(' ')[(i * 7 + i / 3) % 26]).append(if (i++ % 11 == 0) ".\n" else " ") }
            .encodeToByteArray()
        for (level in Lz4Options.LEVELS) for (linked in listOf(false, true)) for (id in listOf(null, 0L, 0xFFFFFFFFL)) {
            val used = Lz4Dictionary.of(dictionaryText.encodeToByteArray(), id)
            val options = Lz4Options { this.level = level; linkedBlocks = linked; blockSize = Lz4BlockSize.KB_64; dictionary = used }
            for (data in listOf(ByteArray(0), content, text)) {
                val frame = Lz4.frameCompress(data, options)
                assertEquals(id != null, frame[4].toInt() and 1 != 0)
                assertContentEquals(data, FastCodecs.lz4Decoder(used).decompress(frame), "level $level, linked $linked, id $id")
            }
            if (level == 9) assertTrue(Lz4.frameCompress(content, options).size < Lz4.frameCompress(content, options.copy { dictionary = null }).size - 60)
        }
    }

    @Feature("lz4", "dictionary-encode")
    @Test
    fun blocksRoundTripWithADictionary() {
        for (level in listOf(1, 3, 9, 12)) {
            val block = Lz4.blockCompress(content, 0, content.size, dictionary, level)
            assertContentEquals(content, Lz4.blockDecompress(block, 0, block.size, dictionary))
            assertFailsWith<ArchiveFormatException> { Lz4.blockDecompress(block, 0, block.size) }
        }
        // Only the last 64 KiB count, as with lz4 -D.
        val large = ByteArray(100_000) { (it * 31 % 251).toByte() }
        assertEquals(Lz4Dictionary.MAX_SIZE, Lz4Dictionary.of(large).size)
        assertEquals(Lz4Dictionary.of(large.copyOfRange(100_000 - 65_536, 100_000)), Lz4Dictionary.of(large))
        assertFailsWith<IllegalArgumentException> { Lz4Dictionary.of(large, 1L shl 32) }
    }

    private class ByteArrayBuilderSink : ByteSink {
        private val chunks = mutableListOf<ByteArray>()
        override fun write(bytes: ByteArray, offset: Int, length: Int) { chunks += bytes.copyOfRange(offset, offset + length) }
        fun bytes(): ByteArray = chunks.fold(ByteArray(0)) { a, b -> a + b }
    }
}
