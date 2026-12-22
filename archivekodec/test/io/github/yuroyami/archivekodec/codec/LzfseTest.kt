package io.github.yuroyami.archivekodec.codec

import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseCodecs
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

/**
 * LZFSE and LZVN, decoded from streams that Apple's `lzfse -encode` (lzfse 1.0) wrote: "hello"
 * (a raw `bvx-` block), [sample] (2000, 1) (an LZVN `bvxn` block), [sample] (16000, 2) (an
 * LZFSE `bvx2` block) and 70,000 zeros (an LZFSE block whose literal payload is empty). The
 * encoder writes those same bytes from the same inputs; LzfseInteropTest compares it with the
 * tool on more.
 */
@OptIn(ExperimentalEncodingApi::class)
class LzfseTest {
    private val raw = Base64.decode(
        "YnZ4LQUAAABoZWxsb2J2eCQ=",
    )
    private val lzvn = Base64.decode(
        "YnZ4btAHAACZAgAA6HN0YXRlIGRpAAjgAG5jZQpsemZzZSBzeW1ib2woB+prb2RlYyBmaW5pACrgHGhlYWRlciBzdHJlYW0gYXJjaGl2ZSBlbnRyb3B5IG1h" +
        "dGNoIHBheWxvYWQgEFxYFAoYRRgMGAblYXBwbGUoV+d3aW5kb3cKKFAgZjiO8yhW5WJsb2NrMHIYOYBFIGzICHJhbPUYb+VsenZuCggFIBA4NfYIX1iICikC" +
        "KBwgmCB8GHQ5CfIgNxgTIDQoohi3OJr05wp0YWJsZQogVyinGX4YMBhRIHEQLjCwKAg4PvUhHyGLED8ZWyghMJEgECCTOOz2MBAwCRDXaHcKOGLyYA0KOZX1" +
        "OPv0OTbzILUZ0yg/GTggFDg99CB2GbghFRg1ISgiJBhlaLQK8Tqa9CAOIH0oyhBUGPZgpQo4kfMwTRi7OkAhQjhuGJkxiiAIGdAYPSi7OeIZ1TBDIMEgiDhn" +
        "8ii3IAc51fQYKRBRIBMpqSBLaV0K9DEvIJUgDhiLIHsYYCGNGD0gGik4GBUgPSAjGFEYSSAgEPIYThgeOh/2KFAieSAXOxb2KSJZPQoYYxBdKOIoSCFeIDgo" +
        "FhiIIFUYIyhiGkIQIBhXGAYoQhgaKK45EvMoFRjZOQPxJOEpWiiFKDAhSiCBIPkYaBhLEKFhrgo6jvMYBjjk9CAoOE/0GA5oJAoYlxgGIi6ZmHZu8TJ+EBQY" +
        "b2iJCvMyNxCiGTAgbSjiGJc5w/UguRhKMcEgTRgWIA0ZcjCIMSgQfhgqGKsoGigIMDMYQjkr8zqw9TArKLQgLRhZO0LxIbwg7TuC8ShKIOcYZhieODrxKrop" +
        "BhBJGXQoQRANOJAYajhl9SEaIAcgzCglILsoLBiKICso3ygs4mFyBgAAAAAAAABidngk",
    )
    private val lzfse = Base64.decode(
        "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",
    )

    private val zeros = Base64.decode(
        "YnZ4MnARAQAEAAAAAB8AcAAAAAAANQAAggAAAD3o8A9PQggAAABAAAAAAOBNeHAOAAAAAAAAAAAAAAAAAAAA4NEHAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAOTT///////////////////////////3//////////////////////8P" +
        "/18BYnZ4JA==",
    )

    @Feature("lzfse", "decode")
    @Test
    fun rawLzvnAndLzfseBlocksDecode() {
        assertEquals("hello", Lzfse.decompress(raw).decodeToString())
        assertContentEquals(sample(2000, 1), Lzfse.decompress(lzvn))
        assertContentEquals(sample(16000, 2), Lzfse.decompress(lzfse))
        assertContentEquals(sample(16000, 2), LzfseCodecs.LZFSE.decompress(lzfse))
        // The first word of a bit stream shorter than 8 bytes reaches back into the block header.
        assertContentEquals(ByteArray(70_000), Lzfse.decompress(zeros))
        // Streams one after another decode as one.
        assertContentEquals("hello".encodeToByteArray() + sample(2000, 1) + sample(16000, 2), Lzfse.decompress(raw + lzvn + lzfse))
    }

    @Feature("lzfse", "decode")
    @Test
    fun aStreamedDecodeWritesWhatAWholeOneReturns() {
        val all = lzfse + lzvn + raw
        val expected = Lzfse.decompress(all)
        for (step in listOf(1, 7, 4096, 65_536)) {
            val out = ByteArrayBuilder(1024)
            val count = Lzfse.decompress(StreamParity.trickle(all, step), { b, o, n -> out.append(b, o, n) }, ArchiveLimits.DEFAULT)
            assertEquals(expected.size.toLong(), count)
            assertContentEquals(expected, out.takeByteArray(), "step $step")
        }
    }

    @Feature("lzfse", "lzvn")
    @Test
    fun rawLzvnDecodes() {
        // The bvxn block's payload: after magic, raw size and payload size, before bvx$.
        val payload = lzvn.copyOfRange(12, lzvn.size - 4)
        assertContentEquals(sample(2000, 1), Lzfse.decompressLzvn(payload))
        assertContentEquals(sample(2000, 1), LzfseCodecs.LZVN.decompress(payload))
        assertFailsWith<ArchiveFormatException> { Lzfse.decompressLzvn(payload + 0) }
        assertFailsWith<ArchiveFormatException> { Lzfse.decompressLzvn(payload.copyOf(payload.size - 8)) }
    }

    @Test
    fun limitsAreChecked() {
        assertFailsWith<DecompressionBombException> { Lzfse.decompress(lzfse, ArchiveLimits { maxUncompressedBytes = 15_999 }) }
        assertContentEquals(sample(16000, 2), Lzfse.decompress(lzfse, ArchiveLimits { maxUncompressedBytes = 16_000 }))
        // A decoder holds a 256 KiB window and a block's payload, declared before it starts.
        val small = ArchiveLimits { maxDecoderMemory = 1L shl 20 }
        assertFailsWith<DecompressionBombException> { Lzfse.decompress(lzfse, small) }
        assertFailsWith<DecompressionBombException> { Lzfse.decompress(StreamParity.trickle(lzfse, 100), { _, _, _ -> }, small) }
    }

    @Test
    fun damageFailsAsAnArchiveException() {
        assertFailsWith<ArchiveFormatException> { Lzfse.decompress("bvx?".encodeToByteArray()) }
        assertFailsWith<ArchiveFormatException> { Lzfse.decompress(ByteArray(0)) }
        for (stream in listOf(raw, lzvn, lzfse)) {
            for (length in 0 until stream.size) {
                assertFailsWith<ArchiveException>("prefix $length") { Lzfse.decompress(stream.copyOf(length)) }
            }
        }
        val random = Random(17)
        repeat(1500) {
            val stream = (if (it % 2 == 0) lzvn else lzfse).copyOf()
            repeat(1 + random.nextInt(3)) { stream[random.nextInt(stream.size)] = random.nextInt(256).toByte() }
            try {
                Lzfse.decompress(stream)
            } catch (_: ArchiveException) {
            }
        }
    }

    @Feature("lzfse", "encode")
    @Test
    fun theEncoderWritesWhatTheToolWrote() {
        // Each fixture is lzfse -encode's output; the encoder picks the same block kinds by size.
        assertContentEquals(raw, Lzfse.compress("hello".encodeToByteArray()))
        assertContentEquals(lzvn, Lzfse.compress(sample(2000, 1)))
        assertContentEquals(lzfse, Lzfse.compress(sample(16000, 2)))
        assertContentEquals(zeros, Lzfse.compress(ByteArray(70_000)))
        assertContentEquals(lzfse, LzfseCodecs.LZFSE.compress(sample(16000, 2)))
        val out = ByteArrayBuilder(1024)
        LzfseCodecs.LZFSE.encoder { b, o, n -> out.append(b, o, n) }.apply { write(sample(16000, 2)); finish() }
        assertContentEquals(lzfse, out.takeByteArray())
    }

    @Feature("lzfse", "encode")
    @Test
    fun whatTheEncoderWritesDecodes() {
        val random = Random(5)
        val inputs = listOf(
            ByteArray(0), byteArrayOf(1), ByteArray(7) { it.toByte() }, ByteArray(8) { it.toByte() },
            sample(4095, 3), sample(4096, 3), random.nextBytes(3000), random.nextBytes(100_000),
            // Over 40,000 literals and 10,000 matches, so several blocks; and matches longer than
            // one (L, M, D) triple holds.
            sample(400_000, 4) + random.nextBytes(50_000) + ByteArray(300_000) + sample(200_000, 4),
        )
        for (data in inputs) {
            assertContentEquals(data, Lzfse.decompress(Lzfse.compress(data), ArchiveLimits.UNBOUNDED), "${data.size} B")
            val raw = Lzfse.compressLzvn(data)
            assertContentEquals(data, Lzfse.decompressLzvn(raw, ArchiveLimits.UNBOUNDED), "${data.size} B as LZVN")
        }
    }

    @Feature("lzfse", "encode")
    /** Sessions slide a window over the input, and write what the array call writes. */
    @Test
    fun sessionsWriteWhatTheArrayCallWrites() {
        val block = sample(300_000, 21) + kotlin.random.Random(6).nextBytes(60_000)
        val long = ByteArray(3_500_000) { block[(it + it / 1_000_003) % block.size] }
        val inputs = listOf(ByteArray(0), sample(7, 1), sample(4000, 2), sample(700_000, 3), long)
        for (codec in listOf(LzfseCodecs.LZFSE, LzfseCodecs.LZVN)) for (input in inputs) {
            val expected = codec.compress(input)
            for (piece in listOf(977, 1 shl 20)) {
                assertContentEquals(expected, session(codec, input, piece), "${codec.id} ${input.size} by $piece")
            }
            assertContentEquals(input, streamed(codec, expected), "${codec.id} ${input.size}")
        }
    }

    /** A match longer than the lookahead is cut, so the bytes may differ, but they decode and stay small. */
    @Test
    fun sessionsCutMatchesThatOutrunTheWindow() {
        val zeros = ByteArray(5_000_000)
        val far = sample(260_000, 9).let { a -> ByteArray(4_000_000) { a[it % a.size] } }
        for (codec in listOf(LzfseCodecs.LZFSE, LzfseCodecs.LZVN)) for (input in listOf(zeros, far)) {
            val packed = session(codec, input, 100_000)
            assertTrue(packed.size <= codec.compress(input).size + 2000, "${codec.id} wrote ${packed.size}")
            assertContentEquals(input, codec.decompress(packed, ArchiveLimits.UNBOUNDED))
            assertContentEquals(input, streamed(codec, packed))
        }
    }

    @Test
    fun aStreamedLzvnDecodeRefusesCutAndTrailingData() {
        val packed = LzfseCodecs.LZVN.compress(sample(200_000, 4))
        assertFailsWith<ArchiveFormatException> { streamed(LzfseCodecs.LZVN, packed + 1) }
        for (cut in listOf(0, 1, packed.size / 2, packed.size - 1)) {
            assertFailsWith<ArchiveFormatException>("cut at $cut") { streamed(LzfseCodecs.LZVN, packed.copyOf(cut)) }
        }
    }

    private fun session(codec: Codec, input: ByteArray, piece: Int): ByteArray {
        val out = ByteArrayBuilder()
        val session = codec.encoder { bytes, offset, length -> out.append(bytes, offset, length) }
        for (at in input.indices step piece) session.write(input, at, minOf(piece, input.size - at))
        session.finish()
        return out.takeByteArray()
    }

    private fun streamed(codec: Codec, packed: ByteArray): ByteArray {
        val out = ByteArrayBuilder()
        var at = 0
        val source = ByteSource { into, offset, length ->
            if (at == packed.size) -1 else minOf(length, packed.size - at, 1009).also { packed.copyInto(into, offset, at, at + it); at += it }
        }
        codec.decompress(source, { bytes, offset, length -> out.append(bytes, offset, length) }, ArchiveLimits.UNBOUNDED)
        return out.takeByteArray()
    }

    @Test
    fun outputIsDeterministic() {
        val random = Random(9)
        val inputs = mapOf(
            "words" to sample(300_000, 6),
            "noise" to random.nextBytes(20_000),
            "mixed" to sample(60_000, 7) + random.nextBytes(5_000) + ByteArray(250_000) + sample(60_000, 7),
        )
        val got = inputs.mapValues { (_, data) ->
            val lzfse = Lzfse.compress(data)
            val lzvn = Lzfse.compressLzvn(data)
            "${lzfse.size}:${Crc32.of(lzfse).toString(16)}/${lzvn.size}:${Crc32.of(lzvn).toString(16)}"
        }
        assertEquals(GOLDEN, got, "golden")
    }

    companion object {
        private val GOLDEN = mapOf(
            "words" to "60302:78c47522/81706:ad4fc980",
            "noise" to "20330:ff7bfaec/20169:5aa469c2",
            "mixed" to "30118:baf9fa1a/39701:121ffd01",
        )

        private val WORDS = listOf(
            "archive", "kodec", "stream", "block", "literal", "match", "distance", "table", "state",
            "symbol", "window", "header", "payload", "entropy", "finite", "lzfse", "lzvn", "apple",
        )

        /** [n] bytes of words picked by a linear congruential generator from [seed]. */
        fun sample(n: Int, seed: Int): ByteArray {
            val out = ByteArrayBuilder(n + 16)
            var x = seed
            while (out.size < n) {
                x = x * 1103515245 + 12345
                val word = WORDS[(x ushr 16) % WORDS.size].encodeToByteArray()
                out.append(word, 0, word.size)
                out.append(byteArrayOf(if (((x ushr 8) and 7) == 0) 10 else 32), 0, 1)
            }
            return out.takeByteArray().copyOf(n)
        }
    }
}
