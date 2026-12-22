package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamWriter
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipStreamWriter
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipEncryption
import io.github.yuroyami.archivekodec.archive.zip.ZipReader
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.base.ArchivePasswordException
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What every [ArchiveWriter] promises, whichever format is behind it. */
class EntryConversionTest {
    private val text = "one entry goes from format to format\n".repeat(300).encodeToByteArray()

    /** Makes a writer over [out] for each format that holds folders, files and links, by name. */
    private fun writers(out: ByteArrayRandomAccessSink): Map<String, () -> ArchiveWriter> {
        val sink = { bytes: ByteArray, offset: Int, length: Int -> out.write(out.size, bytes, offset, length) }
        return mapOf(
            "zip" to { ZipStreamWriter(sink) }, "tar" to { TarStreamWriter(sink) }, "cpio" to { CpioStreamWriter(sink) },
            "7z" to { SevenZipStreamWriter(out) }, "iso" to { IsoWriter.writer(out) }, "squashfs" to { SquashfsWriter.writer(out) },
        )
    }

    private val specs: List<EntrySpec> get() {
        val time = ArchiveTime(1_700_000_000)
        return listOf(
            EntrySpec.directory("dir") { mode = 0x1ED; lastModified = time },
            EntrySpec.file("dir/empty", ByteArray(0)) { mode = 0x180; lastModified = time },
            EntrySpec.file("dir/run.sh", text) { mode = 0x1ED; lastModified = time },
            EntrySpec.symbolicLink("link", "dir/run.sh") { mode = 0x1FF; lastModified = time },
        )
    }

    private fun archive(format: String, fill: (ArchiveWriter) -> Unit): ByteArray {
        val out = ByteArrayRandomAccessSink()
        val writer = writers(out).getValue(format)()
        fill(writer)
        writer.finish()
        return out.toByteArray()
    }

    private fun describe(archive: ByteArray): List<String> = ArchiveKodec.open(archive).use { reader ->
        reader.entries().map { entry ->
            val spec = entry.toSpec(reader.open(entry))
            "${spec.name.trimEnd('/')} ${spec.type} ${spec.mode?.toString(8)} ${spec.lastModified?.epochSeconds} ${spec.linkTarget} " +
                if (spec.type == EntryType.FILE) reader.read(entry).contentHashCode() else ""
        }.sorted()
    }

    @Test
    fun entriesKeepTheirMetadataBetweenEveryPairOfFormats() {
        val formats = writers(ByteArrayRandomAccessSink()).keys
        for (from in formats) {
            val first = archive(from) { writer -> specs.forEach(writer::put) }
            val expected = describe(first)
            assertEquals(4, expected.size, from)
            assertTrue(expected.all { " 1700000000 " in it }, "$from: $expected")
            for (to in formats) {
                val second = ArchiveKodec.open(first).use { reader ->
                    archive(to) { writer -> for (entry in reader.entries()) writer.put(entry.toSpec(reader.open(entry))) }
                }
                assertEquals(expected, describe(second), "$from to $to")
            }
        }
    }

    @Test
    fun aCompressedWriterFinishesTheArchiveAndThenTheCompressor() {
        for (codec in listOf(Codecs.GZIP, Codecs.BZIP2, Codecs.XZ, Codecs.ZSTD, Codecs.LZ4)) {
            val out = ByteArrayBuilder(1024)
            val compressor = codec.encoder { b, o, n -> out.append(b, o, n) }
            val writer = CompressedArchiveWriter(TarStreamWriter(compressor), compressor)
            specs.forEach(writer::put)
            writer.finish()
            val size = out.size
            writer.finish()
            assertEquals(size, out.size, "${codec.id}: a second finish writes nothing")
            assertContentEquals(archive("tar") { w -> specs.forEach(w::put) }, codec.decompress(out.takeByteArray()), "${codec.id}")
        }
    }

    @Test
    fun encryptedZipEntriesAreWrittenAsTheirDataIsRead() {
        val password = "correct horse"
        val data = ByteArray(1_000_000) { (it * 31 + it / 257).toByte() }
        for (encryption in listOf(ZipEncryption(password.toCharArray()), ZipEncryption.insecureZipCrypto(password.toCharArray()))) {
            val out = ByteArrayBuilder(1024)
            val writer = ZipStreamWriter({ b, o, n -> out.append(b, o, n) }, ZipWriteOptions { this.encryption = encryption })
            var read = 0
            var behind = 0
            // Sized and unsized, stored and deflated, empty, a folder and a link.
            writer.put(EntrySpec.file("stored", ByteSource { into, offset, length ->
                behind = maxOf(behind, read - out.size)
                val n = minOf(length, data.size - read)
                if (n <= 0) -1 else n.also { data.copyInto(into, offset, read, read + n); read += n }
            }) { method = CodecId.STORE })
            writer.put(EntrySpec.file("deflated", text))
            writer.put(EntrySpec.file("empty", ByteArray(0)))
            writer.put(EntrySpec.directory("dir"))
            writer.put(EntrySpec.symbolicLink("link", "deflated"))
            writer.finish()
            assertTrue(behind <= 256 * 1024, "$encryption held $behind bytes back")
            val zip = out.takeByteArray()
            fun options(word: String) = ArchiveOpenOptions { this.password = ArchivePasswordProvider.of(word) }
            ZipReader(ByteArrayRandomAccessSource(zip), options(password)).use { reader ->
                val entries = reader.entries().associateBy { it.name }
                assertEquals(setOf("stored", "deflated", "empty", "dir/", "link"), entries.keys)
                assertContentEquals(data, reader.read(entries.getValue("stored")))
                assertContentEquals(text, reader.read(entries.getValue("deflated")))
                assertEquals(0, reader.read(entries.getValue("empty")).size)
                assertEquals("deflated", reader.read(entries.getValue("link")).decodeToString())
                assertTrue(entries.getValue("stored").isEncrypted && !entries.getValue("dir/").isEncrypted)
            }
            ZipReader(ByteArrayRandomAccessSource(zip), options("wrong")).use { reader ->
                assertFailsWith<ArchivePasswordException> { reader.read(reader.entries().single { it.name == "deflated" }) }
            }
        }
    }
}
