package io.github.yuroyami.archivekodec.codec.huffcdic

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * The HUFF/CDIC decoder of MOBI text records (compression type 17480).
 *
 * A book that uses it stores one HUFF record and one or more CDIC records after its text. The
 * HUFF record holds a canonical Huffman code of up to 32 bits. Each code picks a phrase from the
 * CDIC records, and a phrase can itself be HUFF/CDIC data, which is decoded once and kept.
 *
 * ```kotlin
 * val huffCdic = HuffCdic(huffRecord, cdicRecords)
 * val text = huffCdic.decode(textRecord, 0, textRecord.size - trailingEntries)
 * ```
 *
 * An instance keeps the phrases it has decoded, so use it from one thread at a time.
 *
 * [encode] writes the HUFF record, the CDIC records and the text records of a whole book:
 *
 * ```kotlin
 * val encoded = HuffCdic.encode(textRecords)
 * val decoder = HuffCdic(encoded.huff, encoded.cdics)
 * check(decoder.decode(encoded.records[0]).contentEquals(textRecords[0]))
 * ```
 *
 * @param huff the HUFF record, which starts with `HUFF`.
 * @param cdics the CDIC records in book order, each starting with `CDIC`.
 * @param limits the output and ratio ceilings of one [decode] and of one phrase, and with
 * [ArchiveLimits.maxDecoderMemory], the ceiling on the decoded phrases kept in all.
 * @throws ArchiveFormatException if a record has the wrong signature or its tables are cut short or invalid.
 */
public class HuffCdic @Throws(ArchiveFormatException::class) @JvmOverloads public constructor(
    huff: ByteArray,
    cdics: List<ByteArray>,
    private val limits: ArchiveLimits = ArchiveLimits.DEFAULT,
) {
    private val codeLength = IntArray(256)
    private val terminal = BooleanArray(256)
    private val maxCode1 = LongArray(256)
    private val minCode = LongArray(33)
    private val maxCode = LongArray(33)
    private val phrases = ArrayList<ByteArray?>()
    private val plain = ArrayList<Boolean>()
    /** Bytes of the phrases decoded and kept so far, bounded by [ArchiveLimits.maxDecoderMemory]. */
    private var keptBytes = 0L

    init {
        if (huff.size < 24 || !huff.startsWith("HUFF")) throw ArchiveFormatException("huffcdic: no HUFF signature", 0)
        val table1 = s32(huff, 8)
        val table2 = s32(huff, 12)
        if (table1 < 0 || table1 > huff.size - 1024 || table2 < 0 || table2 > huff.size - 256) {
            throw ArchiveFormatException("huffcdic: the HUFF tables pass the end of the record", 8)
        }
        for (i in 0 until 256) {
            val v = u32(huff, table1 + i * 4)
            codeLength[i] = (v and 0x1F).toInt()
            terminal[i] = v and 0x80 != 0L
            if (codeLength[i] == 0 || (codeLength[i] <= 8 && !terminal[i])) {
                throw ArchiveFormatException("huffcdic: entry $i of the HUFF code table is invalid", (table1 + i * 4).toLong())
            }
            maxCode1[i] = (((v ushr 8) + 1) shl (32 - codeLength[i])) - 1
        }
        for (len in 1..32) {
            minCode[len] = u32(huff, table2 + (len - 1) * 8) shl (32 - len)
            maxCode[len] = ((u32(huff, table2 + (len - 1) * 8 + 4) + 1) shl (32 - len)) - 1
        }
        for ((k, cdic) in cdics.withIndex()) {
            if (cdic.size < 16 || !cdic.startsWith("CDIC")) throw ArchiveFormatException("huffcdic: CDIC record $k has no CDIC signature", 0)
            val total = s32(cdic, 8)
            val bits = s32(cdic, 12).coerceIn(0, 30)
            val count = minOf(1 shl bits, total - phrases.size)
            // As Mobipocket readers do, an offset table cut short gives fewer phrases, and a phrase
            // that passes the end of its record is cut there.
            for (j in 0 until count) {
                if (16 + j * 2 + 2 > cdic.size) break
                val offset = 16 + u16(cdic, 16 + j * 2)
                if (offset + 2 > cdic.size) {
                    phrases += ByteArray(0)
                    plain += true
                    continue
                }
                val header = u16(cdic, offset)
                phrases += cdic.copyOfRange(offset + 2, minOf(offset + 2 + (header and 0x7FFF), cdic.size))
                plain += header and 0x8000 != 0
            }
        }
    }

    /** The number of phrases the CDIC records hold. */
    public val phraseCount: Int get() = phrases.size

    /**
     * Decode a whole text record.
     *
     * @throws ArchiveFormatException if a code is past the phrases, or a phrase contains itself or nests more than 32 deep.
     * @throws DecompressionBombException if the output or a phrase exceeds the limits of this decoder.
     */
    @Throws(ArchiveException::class)
    public fun decode(record: ByteArray): ByteArray = decode(record, 0, record.size)

    /**
     * Decode the [length] bytes of [record] that start at [offset]. A text record ends with
     * trailing entries that are not HUFF/CDIC data, so pass the length without them.
     *
     * @throws IllegalArgumentException if [offset] and [length] do not lie inside [record].
     * @throws ArchiveFormatException if a code is past the phrases, or a phrase contains itself or nests more than 32 deep.
     * @throws DecompressionBombException if the output or a phrase exceeds the limits of this decoder.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    public fun decode(record: ByteArray, offset: Int, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset <= record.size && length <= record.size - offset) {
            "invalid HUFF/CDIC slice: offset $offset, length $length, size ${record.size}"
        }
        inFlight = 0
        return unpack(record, offset, length, 0)
    }

    /** Bytes held by the builders of nested phrases still being decoded. */
    private var inFlight = 0L

    private fun unpack(data: ByteArray, offset: Int, size: Int, depth: Int): ByteArray {
        if (depth > MAX_DEPTH) throw ArchiveFormatException("huffcdic: phrases nest more than $MAX_DEPTH deep", offset.toLong())
        val out = ByteArrayBuilder(minOf(size.toLong() * 4 + 16, 1L shl 20).toInt())
        var bitsLeft = size.toLong() * 8
        var pos = 0

        // Eight bytes from p, with zeros past the end.
        fun window(p: Int): Long {
            var x = 0L
            for (k in 0 until 8) x = (x shl 8) or (if (p + k < size) (data[offset + p + k].toLong() and 0xFF) else 0L)
            return x
        }

        var x = window(0)
        var n = 32
        while (true) {
            if (n <= 0) {
                pos += 4
                x = window(pos)
                n += 32
            }
            val code = (x ushr n) and 0xFFFFFFFFL
            val top = (code ushr 24).toInt()
            var len = codeLength[top]
            var max = maxCode1[top]
            if (!terminal[top]) {
                while (len < 32 && code < minCode[len]) len++
                max = maxCode[len]
            }
            n -= len
            bitsLeft -= len
            if (bitsLeft < 0) break
            val r = ((max - code) ushr (32 - len)).toInt()
            if (r !in phrases.indices) {
                throw ArchiveFormatException("huffcdic: code $r is past the ${phrases.size} phrases", offset.toLong() + pos)
            }
            var phrase = phrases[r] ?: throw ArchiveFormatException("huffcdic: phrase $r contains itself", offset.toLong() + pos)
            if (!plain[r]) {
                // A null slot marks the phrase as in progress, so a phrase that contains itself is caught.
                val packed = phrase
                phrases[r] = null
                phrase = try {
                    unpack(packed, 0, packed.size, depth + 1)
                } catch (e: ArchiveException) {
                    phrases[r] = packed
                    throw e
                }
                keptBytes += phrase.size
                if (keptBytes > limits.maxDecoderMemory) {
                    phrases[r] = packed
                    keptBytes -= phrase.size
                    throw DecompressionBombException("huffcdic: decoded phrases exceed the decoder memory limit ${limits.maxDecoderMemory} B")
                }
                phrases[r] = phrase
                plain[r] = true
            }
            val needed = out.size.toLong() + phrase.size
            limits.checkOutputSize(needed)
            limits.checkRatio(size.toLong(), needed)
            if (needed > Int.MAX_VALUE - 8L) throw DecompressionBombException("huffcdic: output exceeds the ByteArray maximum")
            if (depth > 0) {
                // A nested phrase's output is held while the phrases around it decode: it counts
                // with the kept phrases, or 32 frames could each hold up to the ratio limit.
                inFlight += phrase.size
                if (inFlight + keptBytes > limits.maxDecoderMemory) {
                    throw DecompressionBombException("huffcdic: phrases being decoded exceed the decoder memory limit ${limits.maxDecoderMemory} B")
                }
            }
            out.append(phrase)
        }
        if (depth > 0) inFlight -= out.size
        return out.toByteArray()
    }

    /**
     * The records of a book that [encode] wrote: store [huff] and then [cdics] after the text, and
     * each of [records] as the text record of the same index, followed by its trailing entries.
     * The MOBI header names the compression 17480 and the HUFF record's index and the count of
     * HUFF and CDIC records together.
     */
    public class Encoded internal constructor(
        /** The HUFF record: the Huffman code of the phrases. */
        public val huff: ByteArray,
        /** The CDIC records in order: the phrases. */
        public val cdics: List<ByteArray>,
        /** The text records, encoded, in the order given. */
        public val records: List<ByteArray>,
    )

    /** The encoder. */
    public companion object {
        private const val MAX_DEPTH = 32

        /**
         * Encode the text records of a book with one phrase dictionary built for all of them.
         *
         * The phrases are the substrings that save the most, found in [HuffCdicOptions.sampleSize]
         * bytes of the book, plus the 256 single bytes, so any bytes encode. Each record is parsed
         * into phrases of the least total code length, with codes of at most 32 bits. The output
         * depends only on the records and [options].
         *
         * @param records the text records, uncompressed, without trailing entries.
         * @param options the dictionary size and sample.
         */
        @JvmStatic
        @JvmOverloads
        public fun encode(records: List<ByteArray>, options: HuffCdicOptions = HuffCdicOptions.DEFAULT): Encoded =
            HuffCdicEncoder(records, options).encode()
    }

    private fun ByteArray.startsWith(tag: String): Boolean = tag.indices.all { this[it].toInt() == tag[it].code }
    private fun u16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun u32(b: ByteArray, o: Int): Long = ((u16(b, o).toLong()) shl 16) or u16(b, o + 2).toLong()
    private fun s32(b: ByteArray, o: Int): Int = u32(b, o).toInt()
}
