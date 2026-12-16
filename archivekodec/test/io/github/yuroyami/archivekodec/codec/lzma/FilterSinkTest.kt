package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * Stage 2 step 8: each 7z filter run over a stream in pieces writes what the whole-array filter
 * writes, whatever the piece sizes, over data dense with the opcodes the filters convert.
 */
class FilterSinkTest {
    private val methods = mapOf(
        "03" to { d: ByteArray, _: Int -> delta(d, 4) },
        "03030103" to { d: ByteArray, s: Int -> Bcj.x86Decode(d, s) },
        "05" to { d: ByteArray, s: Int -> Bcj.powerPcDecode(d, s); Unit },
        "06" to { d: ByteArray, s: Int -> Bcj.ia64Decode(d, s); Unit },
        "07" to { d: ByteArray, s: Int -> Bcj.armDecode(d, s); Unit },
        "08" to { d: ByteArray, s: Int -> Bcj.armThumbDecode(d, s); Unit },
        "09" to { d: ByteArray, s: Int -> Bcj.sparcDecode(d, s); Unit },
        "0a" to { d: ByteArray, s: Int -> Bcj.arm64Decode(d, s); Unit },
    )

    private fun delta(d: ByteArray, distance: Int) {
        for (i in distance until d.size) d[i] = (d[i] + d[i - distance]).toByte()
    }

    /** Bytes where the filters' opcodes are common: E8/E9, 0xEB, 0xF0/0xF8, 0x48, 0x40, 0x94. */
    private fun sample(random: Random, size: Int): ByteArray {
        val hot = intArrayOf(0xE8, 0xE9, 0xEB, 0xF0, 0xF8, 0x48, 0x49, 0x40, 0x7F, 0x94, 0x90, 0x00, 0xFF, 0x01)
        return ByteArray(size) { if (random.nextInt(3) == 0) hot[random.nextInt(hot.size)].toByte() else random.nextInt().toByte() }
    }

    @Test
    fun piecesWriteWhatTheWholeFilterWrites() {
        val random = Random(154)
        for ((method, whole) in methods) {
            for (round in 0 until 12) {
                val size = if (round < 4) random.nextInt(0, 40) else random.nextInt(1, 300_000)
                val start = if (method == "03") 0 else 16 * random.nextInt(0, 1000)
                val properties = if (method == "03") byteArrayOf(3) else if (start == 0) ByteArray(0) else ByteArray(4) { (start ushr (8 * it)).toByte() }
                val data = sample(random, size)
                val expected = data.copyOf().also { whole(it, start) }
                val out = ByteArrayBuilder(size + 16)
                val sink = FilterSink.of(method, properties, ByteSink { b, o, n -> out.append(b, o, n) })!!
                var at = 0
                while (at < size) {
                    val n = minOf(size - at, 1 + random.nextInt(if (random.nextBoolean()) 7 else 90_000))
                    sink.write(data, at, n)
                    at += n
                }
                sink.finish()
                assertContentEquals(expected, out.takeByteArray(), "$method, $size bytes, round $round")
            }
        }
    }
}
