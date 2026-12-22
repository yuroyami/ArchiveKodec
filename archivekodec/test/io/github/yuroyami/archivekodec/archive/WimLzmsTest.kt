package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.Magic
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.wrapper.Gzip
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * LZMS, solid resources and alternate data streams (Stage 7 step 7), gzipped, from
 * wimlib-imagex 1.14.4 (wimlib's own LZMS compressor):
 *
 * - `lzms`: `wimlib-imagex capture tree lzms.wim --compress=LZMS --chunk-size=32768`;
 * - `solid`: `wimlib-imagex capture tree solid.esd --solid` (one LZMS solid resource in a
 *   64 MiB chunk), then `wimlib-imagex append tree2 solid.esd two --solid --solid-chunk-size=32768`
 *   (a second solid resource of two 32 KiB chunks, and a second image);
 * - `ads`: `wimlib-imagex capture n.img ads.esd --solid` from an NTFS image (mkntfs, then
 *   ntfs-3g's `ntfscp`, with `-N name` for each named stream): file.txt ("main data\n") with
 *   streams alt ("stream one\n"), Zone.Identifier and big (20806 bytes of words), only-streams.txt
 *   (empty, with streams only and an empty empty-stream), and plain.txt (big's bytes again).
 *
 * The tree: hello.txt, text.txt (3131 bytes of words) and its hard link hardlink.txt, random.bin
 * (1200 random bytes), zeros.bin (70000 zeros, three chunks), code.x86 (6006 bytes of calls and
 * RIP-relative loads, for the x86 filter), ramp.pcm (16-bit ramps, for delta matches), docs/readme.txt
 * and its copy, docs/deep/er/leaf.txt, empty.txt, empty-dir/, a non-ASCII name and the symbolic
 * link link-to-hello. tree2: only-in-two.txt and calls.bin (one 1000-byte routine 40 times, its
 * calls relative to each copy). Contents are checked by CRC-32, taken from the source files; every
 * file also equals what `wimlib-imagex apply` (and, for streams, `ntfscat` on an NTFS image it
 * applied to) gives.
 */
@OptIn(ExperimentalEncodingApi::class)
class WimLzmsTest {
    private val lzmsGz = Base64.decode(
        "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",
    )

    private val solidGz = Base64.decode(
        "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",
    )

    private val adsGz = Base64.decode(
        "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",
    )

    private fun wim(gz: ByteArray) = Gzip.decompress(gz, ArchiveLimits.UNBOUNDED)

    private fun reader(bytes: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT) = WimReader(ByteArrayRandomAccessSource(bytes), limits)

    /** CRC-32 of each file of the tree, by name. */
    private val tree = mapOf(
        "hello.txt" to 0x334c37f0L, "text.txt" to 0xfe3ee4aaL, "hardlink.txt" to 0xfe3ee4aaL, "random.bin" to 0x53239e2bL,
        "zeros.bin" to 0xa6a9c8dcL, "code.x86" to 0x91c9102cL, "ramp.pcm" to 0x7e3fab97L, "docs/readme.txt" to 0x94915895L,
        "docs/copy-of-readme.txt" to 0x94915895L, "docs/deep/er/leaf.txt" to 0x0c7fee48L, "empty.txt" to 0L,
        "caf\u00e9 \u65e5\u672c.txt" to 0x6c14d048L, "link-to-hello" to 0L,
    )
    private val directories = setOf("docs/", "docs/deep/", "docs/deep/er/", "empty-dir/")

    private fun readsTree(r: WimReader, prefix: String) {
        val entries = r.entries().associateBy { it.name }
        for ((name, crc) in tree) {
            val entry = entries.getValue(prefix + name)
            assertEquals(crc, Crc32.of(r.read(entry)), entry.name)
            var crcStreamed = Crc32()
            assertEquals(entry.size, r.read(entry, ByteSink { b, o, n -> crcStreamed.update(b, o, n) }, r.limits))
            assertEquals(crc, crcStreamed.value(), entry.name)
            assertEquals(1714979290L, entry.lastModifiedEpochSeconds, entry.name)
        }
        for (name in directories) assertTrue(entries.getValue(prefix + name).isDirectory, name)
        assertEquals("hello.txt", entries.getValue(prefix + "link-to-hello").linkTarget)
    }

    @Feature("sniff", "signatures")
    @Test
    fun sniffsAndOpens() {
        for (gz in listOf(lzmsGz, solidGz, adsGz)) {
            val bytes = wim(gz)
            assertEquals(ArchiveFormat.WIM, Magic.sniff(bytes))
            ArchiveKodec.open(bytes).use { assertTrue(it.entries().isNotEmpty()) }
        }
    }

    @Feature("wim", "lzms")
    @Test
    fun readsLzmsChunks() {
        reader(wim(lzmsGz)).use {
            assertEquals(tree.keys + directories, it.entries().map { e -> e.name }.toSet())
            val zeros = it.entries().single { e -> e.name == "zeros.bin" }
            assertEquals(CodecId("lzms"), zeros.codec)
            assertEquals(70000L, zeros.size)
            assertTrue(zeros.compressedSize < 1000, "${zeros.compressedSize}")
            readsTree(it, "")
        }
    }

    @Feature("wim", "solid")
    @Feature("wim", "images")
    @Test
    fun readsSolidResources() {
        reader(wim(solidGz)).use {
            val names = it.entries().map { e -> e.name }.toSet()
            assertEquals(tree.keys.map { n -> "1/$n" }.toSet() + directories.map { n -> "1/$n" } + setOf("1/", "2/", "2/only-in-two.txt", "2/calls.bin"), names)
            readsTree(it, "1/")
            val entries = it.entries().associateBy { e -> e.name }
            assertEquals(0x26d8f9aeL, Crc32.of(it.read(entries.getValue("2/only-in-two.txt"))))
            val calls = entries.getValue("2/calls.bin")
            assertEquals(40080L, calls.size)
            assertEquals(CodecId("lzms"), calls.codec)
            assertEquals(0x29fea514L, Crc32.of(it.read(calls)))
            // Files of one solid resource share its offset; the two resources differ.
            assertEquals(entries.getValue("1/text.txt").dataOffset, entries.getValue("1/zeros.bin").dataOffset)
            assertTrue(entries.getValue("1/text.txt").dataOffset != calls.dataOffset)
            // readEach gives every file the bytes read gives, in the order the data lies.
            val files = it.entries().filter { e -> !e.isDirectory }
            val seen = HashMap<String, Long>()
            it.readEach(files, object : EntrySinks {
                // Files that share their data are open together.
                val open = HashMap<String, Crc32>()
                override fun open(entry: ArchiveEntry): ByteSink = Crc32().let { crc -> open[entry.name] = crc; ByteSink { b, o, n -> crc.update(b, o, n) } }
                override fun done(entry: ArchiveEntry, written: Long) { seen[entry.name] = open.remove(entry.name)!!.value() }
            })
            for (file in files) assertEquals(Crc32.of(it.read(file)), seen[file.name], file.name)
        }
    }

    @Feature("wim", "streams")
    @Test
    fun listsAlternateDataStreams() {
        reader(wim(adsGz)).use {
            val entries = it.entries()
            assertEquals(
                listOf("file.txt", "file.txt:alt", "file.txt:big", "file.txt:Zone.Identifier", "only-streams.txt",
                    "only-streams.txt:empty-stream", "only-streams.txt:only", "plain.txt"),
                entries.map { e -> e.name },
            )
            val byName = entries.associateBy { e -> e.name }
            assertNull(byName.getValue("file.txt").streamOf)
            for (name in listOf("file.txt:alt", "file.txt:big", "file.txt:Zone.Identifier")) {
                val stream = byName.getValue(name)
                assertEquals("file.txt", stream.streamOf)
                assertEquals(EntryType.FILE, stream.type)
            }
            assertContentEquals("main data\n".encodeToByteArray(), it.read(byName.getValue("file.txt")))
            assertContentEquals("stream one\n".encodeToByteArray(), it.read(byName.getValue("file.txt:alt")))
            assertContentEquals("Zone.Identifier\r\nZoneId=3\r\n".encodeToByteArray(), it.read(byName.getValue("file.txt:Zone.Identifier")))
            val big = it.read(byName.getValue("file.txt:big"))
            assertEquals(20806, big.size)
            assertEquals(0x419859b9L, Crc32.of(big))
            assertContentEquals(big, it.read(byName.getValue("plain.txt")))
            assertEquals(0L, byName.getValue("only-streams.txt").size)
            assertEquals("only-streams.txt", byName.getValue("only-streams.txt:empty-stream").streamOf)
            assertContentEquals(ByteArray(0), it.read(byName.getValue("only-streams.txt:empty-stream")))
            assertContentEquals("stream one\n".encodeToByteArray(), it.read(byName.getValue("only-streams.txt:only")))
        }
    }

    @Test
    fun symbolicLinksListTheirTargets() {
        // link-to-hello's target comes from its reparse data; it has no data of its own.
        reader(wim(lzmsGz)).use {
            val link = it.entries().single { e -> e.name == "link-to-hello" }
            assertTrue(link.isSymbolicLink)
            assertEquals(EntryType.SYMBOLIC_LINK, link.type)
            assertEquals("hello.txt", link.linkTarget)
            assertEquals(0L, link.size)
            assertContentEquals(ByteArray(0), it.read(link))
        }
    }

    @Test
    fun decoderMemoryIsDeclared() {
        // Image 1's solid chunk is 64 MiB: reading it needs 128 MiB. Listing does too, since
        // link-to-hello's target lies in that chunk.
        val small = ArchiveLimits { maxDecoderMemory = 1L shl 20 }
        reader(wim(solidGz), small).use { assertFailsWith<DecompressionBombException> { it.entries() } }
        reader(wim(solidGz)).use {
            val entries = it.entries().associateBy { e -> e.name }
            assertFailsWith<DecompressionBombException> { it.read(entries.getValue("1/hello.txt"), small) }
            // Image 2's chunks are 32 KiB.
            assertEquals(0x29fea514L, Crc32.of(it.read(entries.getValue("2/calls.bin"), small)))
        }
        reader(wim(lzmsGz), ArchiveLimits { maxDecoderMemory = 100_000 }).use {
            assertFailsWith<DecompressionBombException> { it.read(it.entries().single { e -> e.name == "text.txt" }) }
        }
        reader(wim(lzmsGz), ArchiveLimits { maxUncompressedBytes = 60_000 }).use {
            assertFailsWith<DecompressionBombException> { it.read(it.entries().single { e -> e.name == "zeros.bin" }) }
        }
    }

    @Test
    fun damagedDataFailsCleanly() {
        for (gz in listOf(lzmsGz, solidGz, adsGz)) {
            val original = wim(gz)
            val random = Random(original.size)
            repeat(200) {
                val bytes = original.copyOf()
                repeat(1 + random.nextInt(3)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
                try {
                    reader(bytes).use { r -> for (entry in r.entries()) r.read(entry) }
                } catch (_: ArchiveException) {
                    // Damage must surface as an archive error, never another exception or a hang.
                }
            }
        }
    }
}
