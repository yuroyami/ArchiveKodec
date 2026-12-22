package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamReader
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Shrink, Reduce and Implode members written by other tools (testResources@jvm/zip-legacy, see
 * its README): each read whole, streamed and forward, and compared with the size, CRC-32 and
 * SHA-256 of what Info-ZIP UnZip and 7-Zip extract, in expected.tsv. The raw Reduce streams
 * from PKZIP 0.92 and an Implode stream are read wrapped in a ZIP.
 */
class ZipLegacyFixturesTest {
    private val dir = javaClass.classLoader.getResource("zip-legacy/README.md")!!.let { File(it.toURI()).parentFile }

    private class Expected(val method: Int, val flags: Int, val size: Int, val crc: Long, val sha256: String)

    private val expected: Map<Pair<String, String>, Expected> = File(dir, "expected.tsv").readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { line ->
            val f = line.split('\t')
            (f[0] to f[1]) to Expected(f[2].toInt(), f[3].toInt(), f[4].toInt(), f[5].toLong(16), f[6])
        }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun check(what: String, bytes: ByteArray, want: Expected) {
        assertEquals(want.size, bytes.size, "$what size")
        assertEquals(want.crc, Crc32.of(bytes), "$what CRC-32")
        assertEquals(want.sha256, sha256(bytes), "$what SHA-256")
    }

    @Feature("zip", "legacy-methods")
    @Test
    fun membersMatchWhatUnzipAndSevenZipExtract() {
        val zips = expected.keys.map { it.first }.filter { it.endsWith(".zip", ignoreCase = true) }.distinct()
        var members = 0
        for (name in zips) {
            val bytes = File(dir, name).readBytes()
            ZipReader(ByteArrayRandomAccessSource(bytes)).use { reader ->
                val entries = reader.entries().filter { !it.isDirectory }
                assertEquals(expected.keys.count { it.first == name }, entries.size, name)
                for (entry in entries) {
                    val want = expected.getValue(name to entry.name)
                    assertEquals(want.method, entry.zipMethod, "$name ${entry.name} method")
                    val whole = reader.read(entry)
                    check("$name ${entry.name}", whole, want)
                    val streamed = ByteArrayOutputStream()
                    reader.read(entry, ByteSink { b, o, l -> streamed.write(b, o, l) })
                    assertContentEquals(whole, streamed.toByteArray(), "$name ${entry.name} streamed")
                    assertTrue(reader.verify(entry))
                    members++
                }
            }
            val forward = ZipStreamReader(ByteSource.of(bytes))
            while (true) {
                val entry = forward.next() ?: break
                val out = ByteArrayOutputStream()
                forward.read(ByteSink { b, o, l -> out.write(b, o, l) })
                check("$name ${entry.name} forward", out.toByteArray(), expected.getValue(name to entry.name))
            }
            ArchiveKodec.open(bytes).use { facade ->
                for (entry in facade.entries()) check("$name ${entry.name} facade", facade.read(entry), expected.getValue(name to entry.name))
            }
        }
        assertEquals(144, members)
    }

    @Feature("zip", "legacy-methods")
    @Test
    fun rawPkzipReduceAndImplodeStreams() {
        for ((key, want) in expected.filterKeys { it.second == "-" }) {
            val payload = File(dir, key.first).readBytes()
            val zip = ZipLegacyCompressor.zip("x", want.method, want.flags, payload, ByteArray(0), want.size)
            // The helper's CRC-32 is of no data: put the expected one in both headers.
            val crc = ByteArray(4) { (want.crc ushr (8 * it)).toByte() }
            crc.copyInto(zip, 14)
            crc.copyInto(zip, 30 + 1 + payload.size + 16)
            ZipReader(ByteArrayRandomAccessSource(zip)).use { reader -> check(key.first, reader.read(reader.entries().single()), want) }
        }
        // The PKZIP stream whose matches reach before the start reads zeros there.
        val zeros = File(dir, "implode_hamlet_2048.out").readBytes() + ByteArray(1024)
        assertEquals(sha256(zeros), expected.getValue("reduce_zero_reduced.bin" to "-").sha256)
    }
}
