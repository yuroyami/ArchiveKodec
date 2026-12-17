package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * LZFSE against Apple's `lzfse` tool (lzfse 1.0): every Canterbury file, noise, runs and a
 * 3 MB mix (several LZFSE blocks with matches across them) that `lzfse -encode` wrote decode
 * to the input, whole and streamed, and [Lzfse.compress] writes the tool's bytes for each, and
 * for inputs at the block-kind boundaries (8 bytes, 4 KiB) and LZVN streams that do not shrink.
 *
 * It runs when lzfse is on the PATH. With ARCHIVEKODEC_DIFFERENTIAL=1, as in CI's differential
 * job, a missing lzfse fails it.
 */
class LzfseInteropTest {
    private val lzfse: Boolean by lazy {
        val found = System.getenv("PATH").split(File.pathSeparator).any { File(it, "lzfse").canExecute() }
        if (!found && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("lzfse is not installed")
        found
    }

    private val canterbury = javaClass.classLoader.getResource("canterbury/README.md")!!.let { File(it.toURI()).parentFile }

    private fun encode(data: ByteArray): ByteArray {
        val dir = createTempDirectory("archivekodec-lzfse").toFile()
        try {
            File(dir, "in").writeBytes(data)
            val process = ProcessBuilder("lzfse", "-encode", "-i", "in", "-o", "out").directory(dir).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "lzfse timed out")
            assertEquals(0, process.exitValue(), log)
            return File(dir, "out").readBytes()
        } finally {
            dir.deleteTreeNoFollow()
        }
    }

    @Feature("lzfse", "decode")
    @Feature("lzfse", "encode")
    @Test
    fun whatTheToolWritesDecodesAndTheEncoderWritesTheSame() {
        if (!lzfse) return println("Skipped the lzfse check: not installed")
        val random = Random(3)
        val text = canterbury.listFiles()!!.filter { it.name != "README.md" && it.name != "SHA256SUMS" }.sortedBy { it.name }
        val inputs = text.map { it.name to it.readBytes() } + listOf(
            "one byte" to byteArrayOf(7),
            "seven" to ByteArray(7) { it.toByte() },
            "eight" to "abcdefgh".encodeToByteArray(),
            "lzvn" to text.first().readBytes().copyOf(4095),
            "4 KiB" to text.first().readBytes().copyOf(4096),
            "small noise" to random.nextBytes(3000),
            "repeats" to random.nextBytes(5000).let { block -> ByteArray(300_000) { block[it % block.size] } },
            "noise" to random.nextBytes(300_000),
            "zeros" to ByteArray(1_000_000),
            "mix" to text.map { it.readBytes() }.reduce { a, b -> a + b }.let { it + random.nextBytes(20_000) + it },
        )
        for ((name, data) in inputs) {
            val stream = encode(data)
            assertContentEquals(data, Lzfse.decompress(stream, ArchiveLimits.UNBOUNDED), name)
            val out = ByteArrayOutputStream()
            assertEquals(data.size.toLong(), Lzfse.decompress(ByteSource.of(stream), ByteSink { b, o, n -> out.write(b, o, n) }, ArchiveLimits.UNBOUNDED))
            assertContentEquals(data, out.toByteArray(), "$name streamed")
            assertContentEquals(stream, Lzfse.compress(data), "$name encoded as the tool encodes it")
            assertContentEquals(data, Lzfse.decompressLzvn(Lzfse.compressLzvn(data), ArchiveLimits.UNBOUNDED), "$name as raw LZVN")
        }
    }
}
