package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdDictionary
import io.github.yuroyami.archivekodec.codec.zstd.ZstdOptions
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * zstd dictionaries against the zstd CLI, both ways: `zstd -d -D` reads what ArchiveKodec writes
 * with a dictionary, ArchiveKodec reads what `zstd -D` writes, and a dictionary trained by each
 * compresses the other's samples as well, within 2%.
 *
 * It runs when zstd is on the PATH. With ARCHIVEKODEC_DIFFERENTIAL=1, as in CI's differential
 * job, a missing zstd fails it.
 */
class ZstdDictionaryInteropTest {
    private val zstd: Boolean by lazy {
        val found = System.getenv("PATH").split(File.pathSeparator).any { File(it, "zstd").canExecute() }
        if (!found && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("zstd is not installed")
        found
    }

    // Samples: Canterbury text in 1 to 4 KB pieces, as small records of one kind.
    private val samples: List<ByteArray> by lazy {
        val out = mutableListOf<ByteArray>()
        for (name in listOf("alice29.txt", "lcet10.txt", "cp.html", "fields.c")) {
            val text = javaClass.classLoader.getResource("canterbury/$name")!!.readBytes()
            var start = 0
            var size = 1000
            while (start < text.size) {
                val end = minOf(text.size, start + size)
                out += text.copyOfRange(start, end)
                start = end
                size = 1000 + (size * 7 + 1234) % 3000
            }
        }
        out
    }

    /** Run zstd with [args] and [input] on stdin; returns stdout, failing on a nonzero exit. */
    private fun run(args: List<String>, input: ByteArray = ByteArray(0)): ByteArray {
        val process = ProcessBuilder(listOf("zstd") + args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val writer = Thread { try { process.outputStream.use { it.write(input) } } catch (_: java.io.IOException) {} }.apply { start() }
        val output = process.inputStream.readBytes()
        writer.join()
        check(process.waitFor(300, TimeUnit.SECONDS)) { "zstd ${args.joinToString(" ")} timed out" }
        check(process.exitValue() == 0) { "zstd ${args.joinToString(" ")} exited with ${process.exitValue()}" }
        return output
    }

    private fun withDirectory(block: (File) -> Unit) {
        val dir = createTempDirectory("zstd-dictionary").toFile()
        try { block(dir) } finally { dir.deleteTreeNoFollow() }
    }

    /** Both ways at [levels] with [dictionary]: returns ArchiveKodec's and zstd's total sizes per level. */
    private fun bothWays(dir: File, dictionary: ZstdDictionary, levels: List<Int>, inputs: List<ByteArray>): Map<Int, Pair<Long, Long>> {
        val file = File(dir, "dictionary").apply { writeBytes(dictionary.toByteArray()) }
        val decoder = ZstdCodecs.decoder(dictionary)
        return levels.associateWith { level ->
            var ours = 0L
            var theirs = 0L
            for ((i, data) in inputs.withIndex()) {
                val frame = ZstdCodecs.ZSTD.compress(data, ZstdOptions { this.level = level; this.dictionary = dictionary })
                assertContentEquals(data, run(listOf("-d", "-q", "-c", "-D", file.path), frame), "zstd -d -D, level $level, input $i")
                val reference = run(listOf("-q", "-c", "--ultra", "-$level", "-D", file.path), data)
                assertContentEquals(data, decoder.decompress(reference), "zstd -$level -D, input $i")
                ours += frame.size
                theirs += reference.size
            }
            ours to theirs
        }
    }

    @Test
    fun formattedAndRawDictionariesWorkBothWays() {
        if (!zstd) return
        withDirectory { dir ->
            val sampleFiles = samples.mapIndexed { i, data -> File(dir, "s%04d".format(i)).apply { writeBytes(data) } }
            run(listOf("-q", "--train") + sampleFiles.map { it.path } + listOf("--maxdict=16384", "-o", File(dir, "trained").path))
            val trained = ZstdDictionary.of(File(dir, "trained").readBytes())
            // Within 1% of zstd -D in total at each level; ArchiveKodec is usually smaller.
            for ((level, sizes) in bothWays(dir, trained, listOf(1, 3, 9, 19), samples)) {
                assertTrue(sizes.first * 100 <= sizes.second * 101, "level $level: ${sizes.first} B, zstd ${sizes.second} B")
            }
            val raw = ZstdDictionary.raw(samples.take(10).fold(ByteArray(0)) { a, b -> a + b })
            bothWays(dir, raw, listOf(3, 19), samples.drop(10).take(40))
        }
    }

    @Test
    fun largeAndLongDistanceFramesWorkBothWays() {
        if (!zstd) return
        withDirectory { dir ->
            val text = javaClass.classLoader.getResource("canterbury/lcet10.txt")!!.readBytes()
            val large = text + text.copyOf(200_000) + text
            val dictionary = ZstdDictionary.raw(text.copyOfRange(100_000, 116_384))
            val file = File(dir, "raw").apply { writeBytes(dictionary.toByteArray()) }
            for (level in listOf(1, 3, 19)) {
                for (long in listOf(false, true)) {
                    val frame = ZstdCodecs.ZSTD.compress(large, ZstdOptions { this.level = level; longDistance = long; this.dictionary = dictionary })
                    assertContentEquals(large, run(listOf("-d", "-q", "-c", "--long=27", "-D", file.path), frame), "level $level, long $long")
                }
                val reference = run(listOf("-q", "-c", "--ultra", "-$level", "-D", file.path), large)
                assertContentEquals(large, ZstdCodecs.decoder(dictionary).decompress(reference), "zstd -$level -D")
            }
        }
    }

    @Test
    fun trainedDictionariesCompressAsWellAsZstds() {
        if (!zstd) return
        withDirectory { dir ->
            val sampleFiles = samples.mapIndexed { i, data -> File(dir, "s%04d".format(i)).apply { writeBytes(data) } }
            for (capacity in listOf(4096, 16384)) {
                val theirs = File(dir, "zstd.$capacity")
                run(listOf("-q", "--train") + sampleFiles.map { it.path } + listOf("--maxdict=$capacity", "-o", theirs.path))
                // zstd shuffles the files it trains on; train on them in the same order.
                val ours = File(dir, "ours.$capacity").apply { writeBytes(ZstdDictionary.train(zstdShuffle(samples), capacity).toByteArray()) }
                assertTrue(ours.length() <= capacity)
                fun total(dictionary: File) = samples.sumOf { run(listOf("-q", "-c", "-3", "-D", dictionary.path), it).size.toLong() }
                val withOurs = total(ours)
                val withTheirs = total(theirs)
                assertTrue(withOurs * 100 <= withTheirs * 102, "capacity $capacity: $withOurs B with ours, $withTheirs B with zstd's")
            }
        }
    }

    /** The order `zstd --train` reads its files in: DiB_shuffle, seeded with 0xFD2FB528. */
    private fun <T> zstdShuffle(items: List<T>): List<T> {
        val out = items.toMutableList()
        var seed = 0xFD2FB528.toInt()
        for (i in out.size - 1 downTo 1) {
            seed = (seed * -1640531535 xor -2048144777).rotateLeft(13)
            val j = ((seed ushr 5).toLong() % (i + 1)).toInt()
            out[i] = out[j].also { out[j] = out[i] }
        }
        return out
    }
}
