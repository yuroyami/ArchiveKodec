package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.deleteTreeNoFollow
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.codec.huffcdic.HuffCdic
import io.github.yuroyami.archivekodec.codec.huffcdic.HuffCdicOptions
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * HUFF/CDIC against Calibre's MOBI reader (`calibre.ebooks.mobi.huffcdic`, run with
 * `calibre-debug`): the English Canterbury texts as one book in 4096-byte records, with binary
 * records, an empty record and a one-byte record among them, encoded with compressed and with
 * plain phrases, and a book of random sentences whose phrases fill several CDIC records, decode
 * record by record to the input in Calibre too.
 *
 * It runs when calibre-debug is on the PATH. With ARCHIVEKODEC_DIFFERENTIAL=1, as in CI's
 * differential job, a missing Calibre fails it.
 */
class HuffCdicCalibreInteropTest {
    private val calibre: Boolean by lazy {
        val found = System.getenv("PATH").split(File.pathSeparator).any { File(it, "calibre-debug").canExecute() }
        if (!found && System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1") fail("calibre-debug is not installed")
        found
    }

    private val canterbury = javaClass.classLoader.getResource("canterbury/README.md")!!.let { File(it.toURI()).parentFile }

    @Feature("huffcdic", "encode-calibre")
    @Test
    fun calibreReadsWhatTheEncoderWrites() {
        if (!calibre) return println("Skipped the Calibre HUFF/CDIC check: calibre-debug is not installed")
        val text = listOf("alice29.txt", "asyoulik.txt", "lcet10.txt", "plrabn12.txt", "cp.html")
            .map { File(canterbury, it).readBytes() }.reduce { a, b -> a + b }
        val random = Random(7)
        val book = text.toList().chunked(4096) { it.toByteArray() } +
            listOf(ByteArray(0), byteArrayOf(0), random.nextBytes(4096), ByteArray(256) { it.toByte() }, File(canterbury, "kennedy.xls").readBytes().copyOf(4096))
        // 2000 random 40-byte sentences, each six times in random order: a dictionary of plain
        // phrases too large for one CDIC record.
        val sentences = List(2000) { random.nextBytes(40) }
        val shuffled = List(12_000) { sentences[it % 2000] }.shuffled(random)
        val manyPhrases = shuffled.chunked(100) { part -> part.reduce { a, b -> a + b } }
        val runs = listOf(
            book to HuffCdicOptions.DEFAULT,
            book to HuffCdicOptions { compressPhrases = false; maxPhraseLength = 200 },
            manyPhrases to HuffCdicOptions { compressPhrases = false },
        )
        for ((records, options) in runs) {
            val encoded = HuffCdic.encode(records, options)
            if (records === manyPhrases) assertTrue(encoded.cdics.size >= 2, "${encoded.cdics.size} CDIC records")
            val dir = createTempDirectory("archivekodec-huffcdic").toFile()
            try {
                File(dir, "huff").writeBytes(encoded.huff)
                encoded.cdics.forEachIndexed { i, cdic -> File(dir, "cdic%04d".format(i)).writeBytes(cdic) }
                encoded.records.forEachIndexed { i, record -> File(dir, "rec%05d".format(i)).writeBytes(record) }
                File(dir, "read.py").writeText(READ_SCRIPT)
                val process = ProcessBuilder("calibre-debug", "read.py", ".").directory(dir).redirectErrorStream(true).start()
                val log = process.inputStream.bufferedReader().readText()
                assertTrue(process.waitFor(300, TimeUnit.SECONDS), "calibre-debug timed out")
                assertEquals(0, process.exitValue(), log)
                for ((i, record) in records.withIndex()) {
                    val decoded = File(dir, "out%05d".format(i)).readBytes()
                    assertTrue(record.contentEquals(decoded), "record $i of ${records.size} with $options: Calibre read ${decoded.size} bytes, not ${record.size}")
                }
            } finally {
                dir.deleteTreeNoFollow()
            }
        }
    }

    private companion object {
        /** Decode every record with Calibre's HuffReader and write what it gives. */
        const val READ_SCRIPT = """
import glob, os, sys
from calibre.ebooks.mobi.huffcdic import HuffReader
d = sys.argv[-1]
def read(p):
    with open(p, 'rb') as f:
        return f.read()
reader = HuffReader([read(os.path.join(d, 'huff'))] + [read(p) for p in sorted(glob.glob(os.path.join(d, 'cdic*')))])
for p in sorted(glob.glob(os.path.join(d, 'rec*'))):
    with open(os.path.join(d, os.path.basename(p).replace('rec', 'out')), 'wb') as f:
        f.write(reader.unpack(read(p)))
"""
    }
}
