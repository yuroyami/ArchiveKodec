package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.huffcdic.HuffCdic
import io.github.yuroyami.archivekodec.codec.huffcdic.HuffCdicOptions
import io.github.yuroyami.archivekodec.codec.palmdoc.PalmDoc
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.Feature

class HuffCdicTest {

    @Feature("huffcdic", "decode")
    @Test
    fun eightBitCodesPickPhrasesAndAPhraseMadeOfPhrases() {
        // Every code is eight bits, and its byte is 255 minus the phrase number.
        fun code(vararg phrase: Int) = ByteArray(phrase.size) { (255 - phrase[it]).toByte() }
        val phrases = (0 until 256).map { byteArrayOf(it.toByte()) to true }.toMutableList()
        phrases[1] = code('H'.code, 'i'.code) to false
        val decoder = HuffCdic(flatHuff(), listOf(cdic(phrases, bits = 8)))
        assertEquals(256, decoder.phraseCount)
        assertEquals("xHi!", decoder.decode(code('x'.code, 1, '!'.code)).decodeToString())
        // The phrase is now decoded and kept, so a second record reads the same.
        assertEquals("HiHi", decoder.decode(code(1, 1)).decodeToString())
        val record = byteArrayOf(7) + code('o'.code, 'k'.code) + byteArrayOf(1, 2, 3)
        assertEquals("ok", decoder.decode(record, 1, 2).decodeToString())
    }

    @Feature("huffcdic", "decode")
    @Test
    fun codesOfThreeNineAndTwelveBitsAcrossTwoCdicRecords() {
        // 4 codes of 3 bits, 128 of 9 bits and 1024 of 12 bits fill the code space exactly.
        val lengths = IntArray(4) { 3 } + IntArray(128) { 9 } + IntArray(1024) { 12 }
        val code = MobiCode(lengths)
        val phrases = lengths.indices.map { "<$it>".encodeToByteArray() to true }.toMutableList()
        phrases[200] = code.pack(listOf(0, 1100, 3)) to false
        phrases[201] = code.pack(listOf(200, 200)) to false
        val decoder = HuffCdic(code.huff(), listOf(cdic(phrases.subList(0, 1024), bits = 10, total = phrases.size),
            cdic(phrases.subList(1024, phrases.size), bits = 10, total = phrases.size)))
        assertEquals(lengths.size, decoder.phraseCount)

        val random = Random(5)
        val picks = List(3000) { random.nextInt(lengths.size) } + listOf(201, 0, 1155, 131, 132)
        val expected = StringBuilder()
        for (p in picks) expected.append(
            when (p) {
                200 -> "<0><1100><3>"
                201 -> "<0><1100><3><0><1100><3>"
                else -> "<$p>"
            },
        )
        assertEquals(expected.toString(), decoder.decode(code.pack(picks)).decodeToString())
    }

    @Test
    fun aPhraseThatContainsItselfIsDamage() {
        fun code(vararg phrase: Int) = ByteArray(phrase.size) { (255 - phrase[it]).toByte() }
        val phrases = (0 until 256).map { byteArrayOf(it.toByte()) to true }.toMutableList()
        phrases[1] = code(2) to false
        phrases[2] = code(1) to false
        val decoder = HuffCdic(flatHuff(), listOf(cdic(phrases, bits = 8)))
        assertFailsWith<ArchiveFormatException> { decoder.decode(code(1)) }
        // The failure leaves the phrases as they were.
        assertFailsWith<ArchiveFormatException> { decoder.decode(code(2)) }
        assertEquals("A", decoder.decode(code('A'.code)).decodeToString())
    }

    @Test
    fun aCodePastThePhrasesIsDamage() {
        val phrases = (0 until 16).map { byteArrayOf(it.toByte()) to true }
        val decoder = HuffCdic(flatHuff(), listOf(cdic(phrases, bits = 8)))
        assertEquals(16, decoder.phraseCount)
        assertFailsWith<ArchiveFormatException> { decoder.decode(byteArrayOf(0)) }
    }

    @Test
    fun badRecordsAreRefused() {
        val phrases = listOf(byteArrayOf(1) to true)
        assertFailsWith<ArchiveFormatException> { HuffCdic(ByteArray(24), listOf(cdic(phrases, bits = 8))) }
        assertFailsWith<ArchiveFormatException> { HuffCdic(flatHuff().copyOf(500), listOf(cdic(phrases, bits = 8))) }
        assertFailsWith<ArchiveFormatException> { HuffCdic(flatHuff(), listOf(ByteArray(16))) }
        val shortNonTerminal = flatHuff().also { it[24 + 3] = 8 } // length 8, not terminal
        assertFailsWith<ArchiveFormatException> { HuffCdic(shortNonTerminal, emptyList()) }
    }

    @Test
    fun limitsThrow() {
        fun code(vararg phrase: Int) = ByteArray(phrase.size) { (255 - phrase[it]).toByte() }
        val phrases = (0 until 256).map { ByteArray(1000) to true }
        val decoder = HuffCdic(flatHuff(), listOf(cdic(phrases, bits = 8)), ArchiveLimits { maxUncompressedBytes = 2500 })
        assertEquals(2000, decoder.decode(code(1, 2)).size)
        assertFailsWith<DecompressionBombException> { decoder.decode(code(1, 2, 3)) }
    }

    @Test
    fun theRatioAndTheKeptPhrasesAreLimited() {
        fun code(vararg phrase: Int) = ByteArray(phrase.size) { (255 - phrase[it]).toByte() }
        val phrases = (0 until 256).map { ByteArray(1000) to true }.toMutableList()
        // One byte of code expands to 1000 bytes: past a 100:1 ratio.
        val strict = HuffCdic(flatHuff(), listOf(cdic(phrases, bits = 8)), ArchiveLimits { maxCompressionRatio = 100 })
        assertFailsWith<DecompressionBombException> { strict.decode(code(0)) }
        // Phrases 1 and 2 are each five copies of phrase 0: 5000 bytes kept apiece.
        phrases[1] = code(0, 0, 0, 0, 0) to false
        phrases[2] = code(0, 0, 0, 0, 0) to false
        val decoder = HuffCdic(flatHuff(), listOf(cdic(phrases, bits = 8)), ArchiveLimits { maxDecoderMemory = 6000 })
        assertEquals(5000, decoder.decode(code(1)).size)
        assertFailsWith<DecompressionBombException> { decoder.decode(code(2)) }
        // A failed phrase is not kept, and one already kept still decodes.
        assertEquals(5000, decoder.decode(code(1)).size)
    }

    @Feature("huffcdic", "encode")
    @Test
    fun encodedRecordsReadBackIncludingTheEdgeCases() {
        val noise = Random(11)
        readsBack(emptyList())
        readsBack(listOf(ByteArray(0)))
        readsBack(listOf(byteArrayOf(0x41)))
        readsBack(listOf(byteArrayOf(0)))
        readsBack(listOf(ByteArray(256) { it.toByte() }, ByteArray(512) { (255 - it % 256).toByte() }))
        readsBack(listOf(ByteArray(0), byteArrayOf(-1), ByteArray(0), ByteArray(4096) { 'a'.code.toByte() }))
        // One very long record: text, a long run and noise.
        val long = text(Random(12), 120_000) + ByteArray(70_000) { 0 } + ByteArray(70_000) { noise.nextInt(256).toByte() }
        readsBack(listOf(long))
        // The same book with no phrases besides the single bytes, and with the shortest phrases.
        val book = records(text(Random(13), 30_000))
        readsBack(book, HuffCdicOptions { maxPhrases = 0 })
        readsBack(book, HuffCdicOptions { maxPhraseLength = 2 })
    }

    @Feature("huffcdic", "encode")
    @Test
    fun randomRecordsAndOptionsReadBack() {
        val random = Random(21)
        repeat(40) {
            val alphabet = random.nextInt(1, 257)
            val book = List(random.nextInt(1, 6)) { ByteArray(random.nextInt(0, 3000)) { random.nextInt(alphabet).toByte() } }
            readsBack(book, HuffCdicOptions {
                maxPhrases = random.nextInt(0, 3000)
                maxPhraseLength = random.nextInt(2, 100)
                sampleSize = random.nextInt(1, 20_000)
                compressPhrases = random.nextBoolean()
            })
        }
    }

    @Feature("huffcdic", "encode")
    @Test
    fun aBookOfTextCompressesBetterThanPalmDoc() {
        val raw = text(Random(31), 200_000)
        val book = records(raw)
        val encoded = readsBack(book)
        val huffCdic = encoded.huff.size + encoded.cdics.sumOf { it.size } + encoded.records.sumOf { it.size }
        val palmDoc = book.sumOf { PalmDoc.encode(it).size }
        assertTrue(huffCdic * 4 < palmDoc * 3, "HUFF/CDIC $huffCdic bytes, PalmDOC $palmDoc bytes")
        assertTrue(encoded.records.sumOf { it.size } * 2 < raw.size, "records ${encoded.records.sumOf { it.size }} of ${raw.size} bytes")
    }

    @Feature("huffcdic", "encode-compressed-phrases")
    @Test
    fun phrasesAreStoredAsCodesWhenThatIsSmaller() {
        val book = records(text(Random(41), 100_000))
        val packed = readsBack(book)
        val plain = readsBack(book, HuffCdicOptions { compressPhrases = false })
        assertTrue(packed.cdics.sumOf { codedPhrases(it) } > 0)
        assertEquals(0, plain.cdics.sumOf { codedPhrases(it) })
        assertTrue(packed.cdics.sumOf { it.size } < plain.cdics.sumOf { it.size })
        // The phrases are the same; only how they are stored differs.
        assertContentEquals(plain.records.flatMap { it.toList() }, packed.records.flatMap { it.toList() })
    }

    @Feature("huffcdic", "encode")
    @Test
    fun theRecordsHaveTheLayoutReadersExpect() {
        val encoded = HuffCdic.encode(records(text(Random(51), 20_000)))
        val huff = encoded.huff
        assertEquals(24 + 2 * (1024 + 256), huff.size)
        assertEquals("HUFF", huff.copyOf(4).decodeToString())
        assertEquals(listOf(24, 24, 24 + 1024, 24 + 1280, 24 + 2304), (1..5).map { s32(huff, it * 4) })
        // The little-endian tables repeat the big-endian ones.
        for (i in 0 until 320) assertEquals(s32(huff, 24 + i * 4), s32le(huff, 1304 + i * 4))
        var phrases = 0
        for (cdic in encoded.cdics) {
            assertEquals("CDIC", cdic.copyOf(4).decodeToString())
            assertEquals(16, s32(cdic, 4))
            assertTrue(cdic.size <= 0xFFFF)
            phrases += minOf(1 shl s32(cdic, 12), s32(cdic, 8) - phrases)
        }
        assertEquals(HuffCdic(huff, encoded.cdics).phraseCount, phrases)
    }

    @Feature("huffcdic", "encode")
    @Test
    fun theOutputIsDeterministic() {
        val book = records(text(Random(61), 60_000)) + listOf(ByteArray(0), ByteArray(300) { (it * 7).toByte() })
        val first = HuffCdic.encode(book)
        val sha = Sha256()
        sha.update(first.huff)
        for (c in first.cdics) sha.update(c)
        for (r in first.records) sha.update(r)
        assertEquals(ENCODE_GOLDEN, sha.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
        val second = HuffCdic.encode(book)
        assertContentEquals(first.huff, second.huff)
        assertEquals(first.records.map { it.toList() }, second.records.map { it.toList() })
    }

    @Test
    fun encodeOptionsAreChecked() {
        assertFailsWith<IllegalArgumentException> { HuffCdicOptions { maxPhraseLength = 1 } }
        assertFailsWith<IllegalArgumentException> { HuffCdicOptions { maxPhraseLength = 1025 } }
        assertFailsWith<IllegalArgumentException> { HuffCdicOptions { maxPhrases = -1 } }
        assertFailsWith<IllegalArgumentException> { HuffCdicOptions { sampleSize = 0 } }
        assertEquals(HuffCdicOptions.DEFAULT, HuffCdicOptions.DEFAULT.copy())
        assertEquals(100, HuffCdicOptions.DEFAULT.copy { maxPhrases = 100 }.maxPhrases)
    }

    private fun readsBack(book: List<ByteArray>, options: HuffCdicOptions = HuffCdicOptions.DEFAULT): HuffCdic.Encoded {
        val encoded = HuffCdic.encode(book, options)
        assertEquals(book.size, encoded.records.size)
        val decoder = HuffCdic(encoded.huff, encoded.cdics)
        for ((i, record) in book.withIndex()) assertContentEquals(record, decoder.decode(encoded.records[i]), "record $i of ${book.size}, $options")
        return encoded
    }

    /** The phrases of [cdic] stored as codes rather than bytes. */
    private fun codedPhrases(cdic: ByteArray): Int {
        val count = minOf(1 shl s32(cdic, 12), s32(cdic, 8))
        var coded = 0
        for (j in 0 until count) {
            if (16 + j * 2 + 2 > cdic.size) break
            val offset = 16 + (((cdic[16 + j * 2].toInt() and 0xFF) shl 8) or (cdic[17 + j * 2].toInt() and 0xFF))
            if (cdic[offset].toInt() and 0x80 == 0) coded++
        }
        return coded
    }

    /** Text of [size] bytes from a vocabulary whose word frequencies fall off as in prose. */
    private fun text(random: Random, size: Int): ByteArray {
        val syllables = listOf("th", "e", "an", "d", "in", "g", "er", "o", "re", "s", "at", "ou", "t", "ha", "l", "ing", "on", "ed", "is", "it")
        val vocabulary = List(2000) { w ->
            val word = StringBuilder()
            repeat(1 + w % 4 + random.nextInt(2)) { word.append(syllables[random.nextInt(syllables.size)]) }
            if (w % 37 == 0) word.replaceRange(0, 1, word.substring(0, 1).uppercase()).toString() else word.toString()
        }
        val out = StringBuilder()
        var sentence = 0
        while (out.length < size) {
            // A word's rank is roughly Zipf-distributed: low ranks are much more common.
            val rank = (random.nextInt(1, 2000).toLong() * random.nextInt(1, 2000) / 2000).toInt()
            out.append(vocabulary[rank])
            sentence++
            if (sentence % 13 == 0) out.append(". ") else if (sentence % 7 == 0) out.append(", ") else out.append(' ')
            if (sentence % 120 == 0) out.append("\n\n")
        }
        return out.substring(0, size).encodeToByteArray()
    }

    /** [raw] cut into the 4096-byte text records of a MOBI book. */
    private fun records(raw: ByteArray): List<ByteArray> =
        (0 until (raw.size + 4095) / 4096).map { raw.copyOfRange(it * 4096, minOf(raw.size, it * 4096 + 4096)) }

    /** A HUFF record whose 256 codes are all eight bits long and terminal. */
    private fun flatHuff(): ByteArray {
        val table1 = ByteArray(1024)
        for (i in 0 until 256) u32((255 shl 8) or 0x80 or 8).copyInto(table1, i * 4)
        return "HUFF".encodeToByteArray() + u32(24) + u32(24) + u32(24 + 1024) + ByteArray(8) + table1 + ByteArray(256)
    }

    private fun cdic(phrases: List<Pair<ByteArray, Boolean>>, bits: Int, total: Int = phrases.size): ByteArray {
        val offsets = ByteArray(phrases.size * 2)
        var body = ByteArray(0)
        for ((i, phrase) in phrases.withIndex()) {
            u16(phrases.size * 2 + body.size).copyInto(offsets, i * 2)
            body += u16(phrase.first.size or (if (phrase.second) 0x8000 else 0)) + phrase.first
        }
        return "CDIC".encodeToByteArray() + u32(16) + u32(total) + u32(bits) + offsets + body
    }

    /**
     * A MOBI Huffman code for phrase [lengths]: canonical, with every bit inverted, so shorter codes
     * are larger. The phrase number is the stored maximum of its length minus its code.
     */
    private class MobiCode(private val lengths: IntArray) {
        private val codes = LongArray(lengths.size)
        private val count = IntArray(33)
        private val low = LongArray(33)
        private val storedMax = LongArray(33)

        init {
            for (l in lengths) count[l]++
            var next = 0L
            val first = LongArray(33)
            for (l in 1..32) {
                next = (next + count[l - 1]) shl 1
                first[l] = next
            }
            val base = IntArray(33) { -1 }
            for ((i, l) in lengths.withIndex()) if (base[l] < 0) base[l] = i
            for (l in 1..32) {
                val high = (1L shl l) - 1 - first[l]
                low[l] = if (count[l] > 0) high - count[l] + 1 else 1L shl l
                storedMax[l] = if (count[l] > 0) base[l] + high else 0
            }
            for ((i, l) in lengths.withIndex()) codes[i] = storedMax[l] - i
        }

        fun huff(): ByteArray {
            val table1 = ByteArray(1024)
            for (top in 0 until 256) {
                var entry = -1L
                for ((i, l) in lengths.withIndex()) if (l <= 8 && (top ushr (8 - l)).toLong() == codes[i]) entry = (storedMax[l] shl 8) or 0x80L or l.toLong()
                if (entry < 0) {
                    val l = lengths.indices.filter { lengths[it] > 8 && (codes[it] ushr (lengths[it] - 8)) == top.toLong() }.minOf { lengths[it] }
                    entry = l.toLong()
                }
                u32(entry.toInt()).copyInto(table1, top * 4)
            }
            val table2 = ByteArray(256)
            for (l in 1..32) {
                u32(low[l].toInt()).copyInto(table2, (l - 1) * 8)
                u32(storedMax[l].toInt()).copyInto(table2, (l - 1) * 8 + 4)
            }
            return "HUFF".encodeToByteArray() + u32(24) + u32(24) + u32(24 + 1024) + ByteArray(8) + table1 + table2
        }

        fun pack(phrases: List<Int>): ByteArray {
            val bits = StringBuilder()
            for (p in phrases) bits.append(codes[p].toString(2).padStart(lengths[p], '0'))
            while (bits.length % 8 != 0) bits.append('0')
            return ByteArray(bits.length / 8) { bits.substring(it * 8, it * 8 + 8).toInt(2).toByte() }
        }
    }

    private companion object {
        const val ENCODE_GOLDEN = "a553dc098f77de239fc12a1afb3087ea8671723c866a474f8902bf2772670dd8"

        fun s32(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
        fun s32le(b: ByteArray, o: Int): Int = ((b[o + 3].toInt() and 0xFF) shl 24) or ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o].toInt() and 0xFF)
        fun u32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    }
}
