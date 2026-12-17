package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.codec.fast.FastCodecs
import io.github.yuroyami.archivekodec.codec.lz4.Lz4
import io.github.yuroyami.archivekodec.codec.lz4.Lz4BlockSize
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Dictionary
import io.github.yuroyami.archivekodec.codec.lz4.Lz4Options
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * LZ4 dictionaries against the lz4 CLI, both ways: `lz4 -d -D` reads what ArchiveKodec writes
 * with a dictionary, at every level, with independent and linked blocks and with and without a
 * dictionary ID, and ArchiveKodec reads what `lz4 -D` writes. With the dictionary, output is
 * within 1% of lz4's.
 *
 * It runs when lz4 is on the PATH. With ARCHIVEKODEC_DIFFERENTIAL=1, as in CI's differential
 * job, a missing lz4 fails it.
 */
class Lz4DictionaryInteropTest {
    private val lz4: Boolean by lazy {
        val found = System.getenv("PATH").split(File.pathSeparator).any { File(it, "lz4").canExecute() }
        if (!found && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("lz4 is not installed")
        found
    }

    private fun canterbury(name: String): ByteArray = javaClass.classLoader.getResource("canterbury/$name")!!.readBytes()

    private fun run(vararg args: String) {
        val process = ProcessBuilder(listOf("lz4", "-q", "-f") + args).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes()
        check(process.waitFor(300, TimeUnit.SECONDS)) { "lz4 ${args.joinToString(" ")} timed out" }
        check(process.exitValue() == 0) { "lz4 ${args.joinToString(" ")} exited with ${process.exitValue()}: ${String(output)}" }
    }

    @Test
    fun bothWaysWithTheLz4Tool() {
        if (!lz4) return
        val dir = createTempDirectory("lz4-dictionary").toFile()
        try {
            val alice = canterbury("alice29.txt")
            val lcet10 = canterbury("lcet10.txt")
            val html = canterbury("cp.html")
            // A dictionary of the text before each input; the first is longer than 64 KiB.
            val sets = listOf(
                alice.copyOf(100_000) to alice.copyOfRange(100_000, alice.size),
                lcet10.copyOf(200_000) to lcet10.copyOfRange(200_000, lcet10.size),
                html.copyOf(12_000) to html.copyOfRange(12_000, html.size),
            )
            var ours = 0L
            var theirs = 0L
            for ((i, set) in sets.withIndex()) {
                val (content, input) = set
                val dictionaryFile = File(dir, "dictionary$i").apply { writeBytes(content) }
                val inputFile = File(dir, "input$i").apply { writeBytes(input) }
                for (level in listOf(1, 2, 3, 9, 12)) for (linked in listOf(false, true)) for (id in listOf(null, 0xDEADBEEFL)) {
                    val dictionary = Lz4Dictionary.of(content, id)
                    val frame = Lz4.frameCompress(input, Lz4Options {
                        this.level = level; linkedBlocks = linked; blockSize = Lz4BlockSize.KB_64; contentChecksum = true; this.dictionary = dictionary
                    })
                    val frameFile = File(dir, "ours.lz4").apply { writeBytes(frame) }
                    val back = File(dir, "ours.out")
                    run("-d", "-D", dictionaryFile.path, frameFile.path, back.path)
                    assertContentEquals(input, back.readBytes(), "lz4 -d -D, set $i, level $level, linked $linked, ID $id")

                    val reference = File(dir, "theirs.lz4")
                    run(*(listOf("-$level", "-B4") + (if (linked) listOf("-BD") else listOf()) +
                        listOf("-D", dictionaryFile.path, inputFile.path, reference.path)).toTypedArray())
                    assertContentEquals(input, FastCodecs.lz4Decoder(dictionary).decompress(reference.readBytes()), "lz4 -$level -D, set $i, linked $linked")
                    if (id == null) {
                        ours += frame.size
                        theirs += reference.length()
                    }
                }
            }
            assertTrue(ours < theirs * 1.01, "ours $ours B, lz4's $theirs B")
        } finally {
            dir.deleteTreeNoFollow()
        }
    }
}
