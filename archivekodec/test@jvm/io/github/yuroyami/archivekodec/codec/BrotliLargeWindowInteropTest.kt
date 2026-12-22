package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.codec.brotli.BrotliOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * brotli's large-window streams against the brotli CLI, both ways: ArchiveKodec writes what
 * `brotli -q N --large_window=W` writes, byte for byte, `brotli -d` reads it, and
 * BrotliCodecs.decoder(largeWindow = true) reads the tool's. The inputs are Canterbury text at every
 * quality, and 17 MiB of noise followed by text and a repeat of its start, which only a window
 * over 2^24 reaches back to.
 *
 * It runs when brotli is on the PATH. With ARCHIVEKODEC_DIFFERENTIAL=1, as in CI's differential
 * job, a missing brotli fails it.
 */
class BrotliLargeWindowInteropTest {
    private val brotli: Boolean by lazy {
        val found = System.getenv("PATH").split(File.pathSeparator).any { File(it, "brotli").canExecute() }
        if (!found && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("brotli is not installed")
        found
    }

    private fun canterbury(name: String): ByteArray = javaClass.classLoader.getResource("canterbury/$name")!!.readBytes()

    private fun run(vararg args: String) {
        val process = ProcessBuilder(listOf("brotli", "-f") + args).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes()
        check(process.waitFor(300, TimeUnit.SECONDS)) { "brotli ${args.joinToString(" ")} timed out" }
        check(process.exitValue() == 0) { "brotli ${args.joinToString(" ")} exited with ${process.exitValue()}: ${String(output)}" }
    }

    private val limits = ArchiveLimits { maxDecoderMemory = 1L shl 31 }

    /** Both ways on [input] at [qualities] and [windows]; returns our sizes by quality and window. */
    private fun bothWays(dir: File, name: String, input: ByteArray, qualities: List<Int>, windows: List<Int>): Map<Pair<Int, Int>, Int> {
        val inputFile = File(dir, name).apply { writeBytes(input) }
        val sizes = mutableMapOf<Pair<Int, Int>, Int>()
        for (quality in qualities) for (window in windows) {
            val ours = Codecs.BROTLI.compress(input, BrotliOptions { this.quality = quality; this.window = window; largeWindow = true })
            val reference = File(dir, "$name.br")
            run("-q", "$quality", "--large_window=$window", "-o", reference.path, inputFile.path)
            val theirs = reference.readBytes()
            assertContentEquals(theirs, ours, "$name, quality $quality, window $window")
            assertContentEquals(input, BrotliCodecs.decoder(largeWindow = true).decompress(theirs, limits), "$name, brotli -q $quality --large_window=$window")
            val oursFile = File(dir, "ours.br").apply { writeBytes(ours) }
            val back = File(dir, "ours.out")
            run("-d", "-o", back.path, oursFile.path)
            assertContentEquals(input, back.readBytes(), "brotli -d, $name, quality $quality, window $window")
            sizes[quality to window] = ours.size
        }
        return sizes
    }

    @Test
    fun bothWaysWithTheBrotliTool() {
        if (!brotli) return
        val dir = createTempDirectory("brotli-large-window").toFile()
        try {
            bothWays(dir, "alice", canterbury("alice29.txt"), (2..11).toList(), listOf(25, 30))
            bothWays(dir, "kennedy", canterbury("kennedy.xls"), listOf(3, 4, 5, 9, 10), listOf(26))

            // 17 MiB of noise, text, then the first MiB again: 17 MiB back, past a 2^24 window.
            val text = canterbury("lcet10.txt") + canterbury("plrabn12.txt")
            val noise = Random(2018).nextBytes(17 shl 20)
            val far = noise + text + noise.copyOf(1 shl 20)
            val sizes = bothWays(dir, "far", far, listOf(3, 4, 5, 9), listOf(25, 30))
            val standard = Codecs.BROTLI.compress(far, BrotliOptions { quality = 5; window = 24 })
            assertTrue(sizes.getValue(5 to 25) < standard.size - (1 shl 20) * 9 / 10, "window 25: ${sizes[5 to 25]} B, window 24: ${standard.size} B")
        } finally {
            dir.deleteTreeNoFollow()
        }
    }
}
