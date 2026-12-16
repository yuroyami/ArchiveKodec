package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.wrapper.Gzip
import io.github.yuroyami.archivekodec.wrapper.Zlib
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.lang.reflect.Modifier
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.ZipException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.base.ArchiveFormatException

class WrapperDecodeInteropTest {
    @Feature("deflate", "decode")
    @Feature("zlib", "decode")
    @Feature("gzip", "decode")
    @Test
    fun decodesIndependentJdkStreamsAtEveryLevelAndStrategy() {
        val samples = listOf(
            byteArrayOf(), ByteArray(16_384), ByteArray(32_768) { (it * 37).toByte() },
            "the quick brown fox jumps over the lazy dog ".repeat(2000).encodeToByteArray(),
            ByteArray(32_768).also { java.util.Random(0x108L).nextBytes(it) },
        )
        val firstBlockCounts = IntArray(3)
        for ((sample, data) in samples.withIndex()) for (level in 0..9) {
            for (strategy in listOf(Deflater.DEFAULT_STRATEGY, Deflater.FILTERED, Deflater.HUFFMAN_ONLY)) {
                val label = "sample=$sample level=$level strategy=$strategy"
                val raw = deflate(data, level, strategy, true)
                val firstBlock = (raw[0].toInt() ushr 1) and 3
                assertTrue(firstBlock < 3, label)
                firstBlockCounts[firstBlock]++
                assertContentEquals(data, Inflate.inflate(raw), "raw: $label")
                val zlib = deflate(data, level, strategy, false)
                assertContentEquals(data, Zlib.decompress(zlib), "zlib: $label")
                assertContentEquals(data, Gzip.decompress(zlib), "zlib fallback: $label")
                assertContentEquals(data, Gzip.decompress(gzip(data, level, strategy)), "gzip: $label")
            }
        }
        println("JDK raw first blocks: stored=${firstBlockCounts[0]}, fixed=${firstBlockCounts[1]}, dynamic=${firstBlockCounts[2]}")
        assertEquals(150, firstBlockCounts.sum())
        for (type in firstBlockCounts.indices) assertTrue(firstBlockCounts[type] > 0, "Missing block type $type")
    }

    @Test
    fun consumedCursorAgreesWithJdkInflater() {
        val data = "cursor consumption ".repeat(2000).encodeToByteArray()
        for (level in listOf(0, 1, 6, 9)) {
            val raw = deflate(data, level, Deflater.DEFAULT_STRATEGY, true)
            val input = raw + byteArrayOf(99, 98, 97)
            val inf = Inflater(true)
            try {
                inf.setInput(input)
                val decoded = ByteArray(data.size + 1)
                assertEquals(data.size, inf.inflate(decoded))
                assertTrue(inf.finished())
                val output = Inflate.Output(ArchiveLimits.DEFAULT, input.size)
                assertEquals(inf.bytesRead.toInt(), Inflate.inflateInto(input, 0, input.size, output))
                assertEquals(raw.size, inf.bytesRead.toInt())
                assertContentEquals(data, output.toByteArray())
            } finally {
                inf.end()
            }
        }
    }

    @Feature("gzip", "multi-member")
    @Feature("gzip", "trailer-checks")
    @Test
    fun decodesJdkConcatenatedGzipAndRejectsDamagedHeadersAndTrailers() {
        val first = "first".encodeToByteArray()
        val second = "second".encodeToByteArray()
        val input = gzip(first) + gzip(byteArrayOf()) + gzip(second)
        assertContentEquals(first + second, Gzip.decompress(input))
        assertContentEquals(first + second, GZIPInputStream(ByteArrayInputStream(input)).use { it.readBytes() })
        val good = hex("1f8b08020000000000ff90c9cb48cdc9c9070086a6103605000000")
        assertContentEquals("hello".encodeToByteArray(), GZIPInputStream(ByteArrayInputStream(good)).use { it.readBytes() })
        for (index in listOf(10, good.size - 8, good.size - 4)) {
            val bad = good.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertFailsWith<ArchiveFormatException> { Gzip.decompress(bad) }
            assertFailsWith<ZipException> { GZIPInputStream(ByteArrayInputStream(bad)).use { it.readBytes() } }
        }
    }

    @Test
    fun deprecatedSizeDefaultBridgesAreStaticAndUseTheSharedDefault() {
        val data = ByteArray(5 * 1024 * 1024)
        for ((type, input) in listOf(
            Gzip::class.java to Gzip.compress(data),
            Zlib::class.java to Zlib.compress(data),
        )) {
            // The Java API migration makes these static; recompiling Kotlin callers
            // uses a default bridge without the former object receiver parameter.
            val explicit = type.getMethod("decompress", ByteArray::class.java, Long::class.javaPrimitiveType)
            assertTrue(Modifier.isStatic(explicit.modifiers))
            val bridge = type.getMethod(
                "decompress\$default", ByteArray::class.java,
                Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, Any::class.java,
            )
            val result = bridge.invoke(null, input, 0L, 2, null) as ByteArray
            assertEquals(data.size, result.size)
        }
    }

    @Test
    fun smallOutputCapsRejectBombsWithoutAllocatingTheirExpansion() {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
        if (!bean.isThreadAllocatedMemorySupported) return
        bean.isThreadAllocatedMemoryEnabled = true
        val data = ByteArray(4 * 1024 * 1024)
        val limits = ArchiveLimits { maxUncompressedBytes = 1024 }
        for (codec in listOf(Codecs.DEFLATE, Codecs.GZIP, Codecs.ZLIB)) {
            val input = codec.compress(data)
            repeat(20) { assertFailsWith<DecompressionBombException> { codec.decompress(input, limits) } }
            val thread = Thread.currentThread().threadId()
            val before = bean.getThreadAllocatedBytes(thread)
            assertFailsWith<DecompressionBombException> { codec.decompress(input, limits) }
            val allocated = bean.getThreadAllocatedBytes(thread) - before
            println("${codec.id}: $allocated allocated bytes rejecting ${data.size} output bytes under a 1024-byte cap")
            assertTrue(allocated < 100_000, "${codec.id} allocated $allocated bytes under a 1 KiB output cap")
        }
    }

    @Test
    fun smallRatioCapsRejectBombsWithoutAllocatingTheirExpansion() {
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
        if (!bean.isThreadAllocatedMemorySupported) return
        bean.isThreadAllocatedMemoryEnabled = true
        val data = ByteArray(4 * 1024 * 1024)
        val limits = ArchiveLimits { maxCompressionRatio = 1 }
        for (codec in listOf(Codecs.DEFLATE, Codecs.GZIP, Codecs.ZLIB, Codecs.LZ4)) {
            val input = codec.compress(data)
            repeat(20) { assertFailsWith<DecompressionBombException> { codec.decompress(input, limits) } }
            val thread = Thread.currentThread().threadId()
            val before = bean.getThreadAllocatedBytes(thread)
            assertFailsWith<DecompressionBombException> { codec.decompress(input, limits) }
            val allocated = bean.getThreadAllocatedBytes(thread) - before
            println("${codec.id}: $allocated allocated bytes rejecting ${data.size} output bytes under a 1:1 ratio cap")
            assertTrue(allocated < 100_000, "${codec.id} allocated $allocated bytes under a 1:1 ratio cap")
        }
    }

    private fun deflate(data: ByteArray, level: Int, strategy: Int, raw: Boolean): ByteArray {
        val def = Deflater(level, raw)
        try {
            def.setStrategy(strategy)
            def.setInput(data)
            def.finish()
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var stalled = 0
            while (!def.finished()) {
                val count = def.deflate(buffer)
                stalled = if (count == 0 && !def.finished()) stalled + 1 else 0
                check(stalled < 16) { "JDK Deflater stalled: level=$level strategy=$strategy raw=$raw" }
                bytes.write(buffer, 0, count)
            }
            return bytes.toByteArray()
        } finally {
            def.end()
        }
    }

    private fun gzip(
        data: ByteArray, level: Int = Deflater.DEFAULT_COMPRESSION, strategy: Int = Deflater.DEFAULT_STRATEGY,
    ): ByteArray = ByteArrayOutputStream().also { bytes ->
        object : GZIPOutputStream(bytes) {
            init {
                def.setLevel(level)
                def.setStrategy(strategy)
            }
        }.use { it.write(data) }
    }.toByteArray()

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) {
        s.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }
}
