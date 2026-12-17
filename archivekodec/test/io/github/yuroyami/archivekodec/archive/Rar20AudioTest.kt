package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.rar.RarReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * RAR 2.0 multimedia (audio) compression, which no archive we may check in uses: archives from
 * [Rar20TestWriter], whose output unar 1.10.1 and 7-Zip 23.01 both extract to the same bytes
 * (`Rar20AudioInteropTest` repeats that check where either is installed).
 */
class Rar20AudioTest {
    private val limits = ArchiveLimits { rejectUnsafeNames = false }
    private val text = "RAR 2.0 multimedia compression test line\n".repeat(80).encodeToByteArray()

    /** Two stereo samples, an LZ block of text, then three channels. */
    private val first = signal(20000, 2, 1) + text + signal(9000, 3, 2)
    private val firstBlocks = listOf(Rar20TestWriter.Block(2, 20000), Rar20TestWriter.Block(0, text.size), Rar20TestWriter.Block(3, 9000))
    private val second = signal(6000, 3, 3) + text

    fun single(): ByteArray = Rar20TestWriter.archive(listOf("stereo-text-3ch.raw" to (Rar20TestWriter.pack(first, firstBlocks) to first)), false)

    /** A solid archive whose second member continues the first one's audio block and its codes. */
    fun solid(): ByteArray {
        val stream = Rar20TestWriter.Stream()
        val a = stream.pack(first, firstBlocks)
        val b = stream.pack(second, listOf(Rar20TestWriter.Block(3, 6000, continues = true), Rar20TestWriter.Block(0, text.size)))
        return Rar20TestWriter.archive(listOf("a.raw" to (a to first), "b.raw" to (b to second)), true)
    }

    @Feature("rar", "old-methods")
    @Test
    fun audioBlocksSwitchWithLzBlocks() {
        RarReader(ByteArrayRandomAccessSource(single()), limits).use {
            val entry = it.entries().single()
            assertEquals(first.size.toLong(), entry.size)
            assertContentEquals(first, it.read(entry, limits))
        }
    }

    @Feature("rar", "old-methods")
    @Feature("rar", "solid")
    @Test
    fun aSolidMemberContinuesTheAudioState() {
        RarReader(ByteArrayRandomAccessSource(solid()), limits).use {
            val (a, b) = it.entries()
            assertContentEquals(first, it.read(a, limits))
            assertContentEquals(second, it.read(b, limits))
        }
        // Reading the second member alone decodes the first one on the way.
        RarReader(ByteArrayRandomAccessSource(solid()), limits).use {
            assertContentEquals(second, it.read(it.entries()[1], limits))
        }
    }

    @Feature("rar", "old-methods")
    @Test
    fun damageFailsWithAnArchiveException() {
        val random = Random(20)
        val clean = solid()
        repeat(300) {
            val bytes = clean.copyOf()
            repeat(1 + random.nextInt(4)) { bytes[20 + random.nextInt(bytes.size - 20)] = random.nextInt(256).toByte() }
            try {
                RarReader(ByteArrayRandomAccessSource(bytes), limits).use { r -> for (e in r.entries()) r.read(e, limits) }
            } catch (_: ArchiveException) {
            } catch (t: Throwable) {
                fail("damage $it: $t")
            }
        }
    }

    internal companion object {
        /** A deterministic multi-channel signal: slow waves plus noise, interleaved. */
        fun signal(length: Int, channels: Int, seed: Int): ByteArray {
            val random = Random(seed)
            val phase = IntArray(channels) { random.nextInt(256) }
            return ByteArray(length) { i ->
                val c = i % channels
                phase[c] = (phase[c] + 3 + c) and 0x3FF
                val tri = if (phase[c] < 512) phase[c] else 1023 - phase[c]
                (tri / 4 + random.nextInt(-6, 7) + 64 * c).toByte()
            }
        }
    }
}
