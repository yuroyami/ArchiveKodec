package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecRegistry
import io.github.yuroyami.archivekodec.codec.MethodDecoder
import io.github.yuroyami.archivekodec.codec.MethodInput
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * ZIP's legacy methods, Shrink (1), Reduce (2 to 5) and Implode (6), on [ZipLegacyCompressor]'s
 * output: every variant through the random-access reader (whole and streamed), the forward
 * reader and the facade, and corrupt data failing with an [ArchiveException]. Streams written by
 * PKZIP and other tools are in ZipLegacyFixturesTest.
 */
class ZipLegacyMethodsTest {
    private val compressor = ZipLegacyCompressor

    private fun samples(): List<ByteArray> {
        val r = Random(1989)
        val words = listOf("the ", "whale ", "ship ", "Ahab ", "sea ", "and ", "of ", "harpoon ", "\n")
        val text = buildString { while (length < 40_000) append(words[r.nextInt(words.size)]) }.encodeToByteArray()
        val counting = buildString { var i = 1; while (length < 120_000) { append(i++); append('\n') } }.encodeToByteArray()
        return listOf(
            ByteArray(0),
            byteArrayOf(65),
            ByteArray(3000).also { r.nextBytes(it) },
            text,
            counting,
            ByteArray(30_000),
            ByteArray(4000) { if (it % 3 == 0) 144.toByte() else (it % 7).toByte() },
            ByteArray(20_000) { ('a'.code + r.nextInt(4)).toByte() },
        )
    }

    /** The entry's bytes from every reader, which must agree. */
    private fun readEveryWay(zip: ByteArray, what: String): ByteArray {
        val whole = ZipReader(ByteArrayRandomAccessSource(zip)).use { reader ->
            val entry = reader.entries().single()
            val bytes = reader.read(entry)
            val streamed = ByteArrayBuilder()
            reader.read(entry, ByteSink { b, o, l -> streamed.append(b, o, l) })
            assertContentEquals(bytes, streamed.toByteArray(), "$what streamed")
            assertTrue(reader.verify(entry), "$what verify")
            bytes
        }
        val forward = ZipStreamReader(ByteSource.of(zip))
        forward.next()
        val sequential = ByteArrayBuilder()
        forward.read(ByteSink { b, o, l -> sequential.append(b, o, l) })
        assertContentEquals(whole, sequential.toByteArray(), "$what forward")
        ArchiveKodec.open(zip).use { facade -> assertContentEquals(whole, facade.read(facade.entries().single()), "$what facade") }
        return whole
    }

    @Feature("zip", "legacy-methods")
    @Test
    fun shrinkWithCodeSizeStepsAndPartialClears() {
        for ((i, data) in samples().withIndex()) {
            // PKZIP clears when no code is free; the note allows a clear at any time.
            for (clearEvery in listOf(Int.MAX_VALUE, 300)) {
                val zip = compressor.zip("s.txt", 1, 0, compressor.shrink(data, clearEvery), data)
                assertContentEquals(data, readEveryWay(zip, "shrink sample $i clear $clearEvery"))
            }
        }
    }

    @Feature("zip", "legacy-methods")
    @Test
    fun reduceAtEveryFactorAndFollowerSetSize() {
        val samples = samples()
        // Every sample with full follower sets, and the text with sets capped at each index width.
        val cases = samples.indices.map { it to 32 } + listOf(1, 2, 3, 5, 9, 17, 0).map { 3 to it }
        for ((i, followers) in cases) for (factor in 1..4) {
            val data = samples[i]
            val zip = compressor.zip("r.txt", factor + 1, 0, compressor.reduce(data, factor, followers), data)
            assertContentEquals(data, readEveryWay(zip, "reduce sample $i factor $factor followers $followers"))
        }
    }

    @Feature("zip", "legacy-methods")
    @Test
    fun implodeWithEitherWindowAndEitherTreeCount() {
        for ((i, data) in samples().withIndex()) for (flags in listOf(0, 2, 4, 6)) {
            val payload = compressor.implode(data, flags and 2 != 0, flags and 4 != 0)
            val zip = compressor.zip("i.txt", 6, flags, payload, data)
            assertContentEquals(data, readEveryWay(zip, "implode sample $i flags $flags"))
        }
    }

    @Test
    fun entriesNameTheirLegacyCodec() {
        val data = "legacy".encodeToByteArray()
        for ((method, name) in listOf(1 to "shrink", 2 to "reduce", 5 to "reduce", 6 to "implode")) {
            val payload = when (method) {
                1 -> compressor.shrink(data)
                6 -> compressor.implode(data, largeWindow = false, literalTree = false)
                else -> compressor.reduce(data, method - 1)
            }
            ZipReader(ByteArrayRandomAccessSource(compressor.zip("a", method, 0, payload, data))).use { reader ->
                val entry = reader.entries().single()
                assertEquals(CodecId(name), entry.codec)
                assertEquals(method, entry.zipMethod)
            }
        }
    }

    @OptIn(ArchiveKodecImplementationApi::class)
    @Test
    fun aRegistryBindingReplacesTheBuiltInDecoder() {
        val data = "replaced".encodeToByteArray()
        val zip = compressor.zip("a", 6, 4, compressor.implode(data, largeWindow = false, literalTree = true), data)
        var flags = -1
        val custom = object : MethodDecoder {
            override val id = CodecId("my-explode")
            override fun decode(input: MethodInput, sink: ByteSink): Long {
                flags = input.properties[0].toInt()
                sink.write(data, 0, data.size)
                return data.size.toLong()
            }
        }
        ZipReader(ByteArrayRandomAccessSource(zip), ZipReader.METHODS.withMethod("zip", "6", custom)).use { reader ->
            val entry = reader.entries().single()
            assertEquals(CodecId("my-explode"), entry.codec)
            assertContentEquals(data, reader.read(entry))
        }
        // The decoder hears the general purpose flags, as the built-in one does.
        assertEquals(4, flags)
        assertEquals(CodecId("implode"), ZipReader(ByteArrayRandomAccessSource(zip), CodecRegistry.EMPTY).use { it.entries().single().codec })
    }

    @Test
    fun malformedStreamsFail() {
        val text = samples()[3]
        // A tree whose runs give one length, not 64.
        assertFails(compressor.zip("a", 6, 0, byteArrayOf(0x00, 0x00), ByteArray(10)), "a tree has 1 lengths")
        // 64 one-bit codes: an oversubscribed tree.
        assertFails(compressor.zip("a", 6, 0, byteArrayOf(0x03, 0xF0.toByte(), 0xF0.toByte(), 0xF0.toByte(), 0xF0.toByte()), ByteArray(10)), "oversubscribed")
        // Shrink: a first code that is not a byte (0x12C as nine bits).
        assertFails(compressor.zip("a", 1, 0, byteArrayOf(0x2C, 0x01), ByteArray(1)), "not a byte")
        // Shrink: a code size step past 13 bits.
        val steps = ZipLegacyCompressorBits.codes(listOf(65 to 9) + (9..13).flatMap { listOf(256 to it, 1 to it) })
        assertFails(compressor.zip("a", 1, 0, steps, ByteArray(1)), "13 bits")
        // Reduce: a follower set of 33.
        assertFails(compressor.zip("a", 2, 0, byteArrayOf(33), ByteArray(1)), "follower set of 33")
        // Every method, its data cut short.
        for (method in listOf(1, 2, 3, 4, 5, 6)) {
            val payload = when (method) {
                1 -> compressor.shrink(text)
                6 -> compressor.implode(text, largeWindow = true, literalTree = true)
                else -> compressor.reduce(text, method - 1)
            }
            val zip = compressor.zip("a", method, 6, payload.copyOf(payload.size / 2), text)
            assertFailsWith<ArchiveException>("method $method cut") { ZipReader(ByteArrayRandomAccessSource(zip)).use { it.read(it.entries().single()) } }
        }
        // A declared size one short: Reduce and Implode stop there and the CRC-32 fails; Shrink,
        // which ends with its data, passes the size.
        for (method in listOf(1, 2, 6)) {
            val payload = when (method) {
                1 -> compressor.shrink(text)
                6 -> compressor.implode(text, largeWindow = false, literalTree = false)
                else -> compressor.reduce(text, 1)
            }
            val zip = compressor.zip("a", method, 0, payload, text, text.size - 1)
            assertFailsWith<ArchiveException>("method $method short") { ZipReader(ByteArrayRandomAccessSource(zip)).use { it.read(it.entries().single()) } }
        }
    }

    @Test
    fun limitsHold() {
        val data = ByteArray(50_000) { (it % 13).toByte() }
        val zip = compressor.zip("a", 6, 6, compressor.implode(data, largeWindow = true, literalTree = true), data)
        ZipReader(ByteArrayRandomAccessSource(zip)).use { reader ->
            val entry = reader.entries().single()
            assertFailsWith<DecompressionBombException> { reader.read(entry, ArchiveLimits { maxDecoderMemory = 1024 }) }
            assertFailsWith<DecompressionBombException> { reader.read(entry, ArchiveLimits { maxUncompressedBytes = 1000 }) }
        }
    }

    /** Damaged streams of every method fail with an [ArchiveException] and nothing else. */
    @Test
    fun damagedStreamsFailCleanly() {
        val r = Random(6)
        val data = samples()[3].copyOf(8000)
        val streams = listOf(
            1 to compressor.shrink(data), 1 to compressor.shrink(data, 200),
            2 to compressor.reduce(data, 1, 3), 5 to compressor.reduce(data, 4),
        ) + listOf(0, 2, 4, 6).map { 6 to compressor.implode(data, it and 2 != 0, it and 4 != 0) }
        val limits = ArchiveLimits { maxUncompressedBytes = 1L shl 20 }
        repeat(400) { round ->
            val (method, original) = streams[round % streams.size]
            val payload = original.copyOf()
            repeat(1 + r.nextInt(4)) { val i = r.nextInt(payload.size); payload[i] = r.nextInt(256).toByte() }
            val zip = compressor.zip("a", method, round % 4 * 2, payload, data)
            try {
                ZipReader(ByteArrayRandomAccessSource(zip), limits).use { it.read(it.entries().single(), limits) }
            } catch (_: ArchiveException) {
            }
        }
    }

    private fun assertFails(zip: ByteArray, message: String) {
        val error = assertFailsWith<ArchiveFormatException> { ZipReader(ByteArrayRandomAccessSource(zip)).use { it.read(it.entries().single()) } }
        assertTrue(error.message.orEmpty().contains(message), "${error.message} should say $message")
    }
}

/** Codes of given widths, least significant bit first, for hand-made Shrink streams. */
internal object ZipLegacyCompressorBits {
    fun codes(codes: List<Pair<Int, Int>>): ByteArray {
        val out = ByteArrayBuilder()
        var acc = 0L
        var count = 0
        for ((value, width) in codes) {
            acc = acc or (value.toLong() shl count)
            count += width
            while (count >= 8) { out.append(acc.toByte()); acc = acc ushr 8; count -= 8 }
        }
        if (count > 0) out.append(acc.toByte())
        return out.toByteArray()
    }
}
