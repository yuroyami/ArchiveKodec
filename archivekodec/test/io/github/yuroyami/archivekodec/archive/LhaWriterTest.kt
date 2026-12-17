package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.lha.LhaReader
import io.github.yuroyami.archivekodec.archive.lha.LhaWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The LHA writer (design/stage-6-symmetry.md, step 13c and D9) read back by [LhaReader]: each
 * method at each header level, directories and symbolic links, modes, owners and times, the
 * stored fallback, determinism and what it refuses. LhaWriterInteropTest has Lhasa's `lha` and
 * bsdtar test and extract the same archives.
 */
class LhaWriterTest {
    private val files = listOf(
        "readme.txt" to LzxCabinet.sample(40_000, 1),
        "bin/tool.dat" to ByteArray(150_000) { (it * 7 / 3 + it / 900).toByte() },
        "docs/deep/ünïcode.txt" to LzxCabinet.sample(70_000, 3),
        "empty" to ByteArray(0),
        "noise.bin" to Random(7).nextBytes(9_000),
        "runs" to ByteArray(200_000) { if (it % 5000 < 4000) 0 else (it / 7).toByte() },
        "one" to byteArrayOf(42),
    )

    private fun entries(streamed: Boolean = false): List<EntrySpec> = listOf(EntrySpec("docs/") { type = EntryType.DIRECTORY; mode = 0x1C0; lastModified = ArchiveTime(1_500_000_000L) }) +
        files.mapIndexed { i, (name, data) ->
            EntrySpec(name) {
                if (streamed) data(ByteSource.of(data), data.size.toLong()) else data(data)
                lastModified = ArchiveTime(1_600_000_000L + 3602L * i)
                mode = 0x1A4 + i
                uid = 501L + i
                gid = 20
                ownerName = "user$i"
                groupName = "staff"
            }
        } + listOf(
            EntrySpec("link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "docs/deep/ünïcode.txt"; lastModified = ArchiveTime(1_700_000_000L) },
            EntrySpec("bin/up") { type = EntryType.SYMBOLIC_LINK; linkTarget = "../readme.txt"; mode = 0x1ED },
        )

    private fun read(lzh: ByteArray): List<Pair<ArchiveEntry, ByteArray>> =
        LhaReader(ByteArrayRandomAccessSource(lzh)).use { r -> r.entries().map { it to if (it.isDirectory || it.isSymbolicLink) ByteArray(0) else r.read(it, ArchiveLimits.DEFAULT) } }

    private val variants = mapOf(
        "lh5-2" to LhaWriter.Options.DEFAULT,
        "lh6-2" to LhaWriter.Options { method = LhaWriter.LH6 },
        "lh7-2" to LhaWriter.Options { method = LhaWriter.LH7 },
        "lh0-2" to LhaWriter.Options { method = CodecId.STORE },
        "lh5-1" to LhaWriter.Options { headerLevel = 1 },
        "lh7-0" to LhaWriter.Options { method = LhaWriter.LH7; headerLevel = 0 },
    )

    @Feature("lha", "write")
    @Test
    fun eachMethodAndLevelReadsBack() {
        for ((label, options) in variants) {
            val level = options.headerLevel
            for (streamed in listOf(false, true)) {
                val read = read(LhaWriter.writeEntries(entries(streamed), options))
                assertEquals(listOf("docs/") + files.map { it.first } + listOf("link", "bin/up"), read.map { it.first.name }, label)
                val byName = read.associate { it.first.name to it }
                files.forEachIndexed { i, (name, data) ->
                    val (entry, bytes) = byName.getValue(name)
                    assertContentEquals(data, bytes, "$label: $name")
                    assertEquals(ArchiveTime(1_600_000_000L + 3602L * i), entry.lastModified, "$label: $name")
                    assertEquals(0x8000 or (0x1A4 + i), entry.unixMode, "$label: $name")
                    assertEquals(501L + i, entry.uid)
                    assertEquals(20L, entry.gid)
                    if (level > 0) {
                        assertEquals("user$i", entry.ownerName)
                        assertEquals("staff", entry.groupName)
                    } else {
                        assertNull(entry.ownerName)
                    }
                    val expected = when {
                        data.isEmpty() || options.method == CodecId.STORE || name == "noise.bin" || name == "one" -> CodecId.STORE
                        else -> options.method
                    }
                    assertEquals(expected, entry.codec, "$label: $name")
                }
                val docs = byName.getValue("docs/").first
                assertTrue(docs.isDirectory)
                assertEquals(0x41C0, docs.unixMode)
                assertEquals(ArchiveTime(1_500_000_000L), docs.lastModified)
                val link = byName.getValue("link").first
                assertTrue(link.isSymbolicLink)
                assertEquals("docs/deep/ünïcode.txt", link.linkTarget, label)
                assertEquals(0xA1FF, link.unixMode)
                val up = byName.getValue("bin/up").first
                assertEquals("../readme.txt", up.linkTarget, label)
                assertEquals(0xA1ED, up.unixMode)
            }
        }
    }

    @Feature("lha", "write")
    @Test
    fun anEntryChoosesItsMethod() {
        val entries = listOf(
            EntrySpec("a") { data(LzxCabinet.sample(10_000, 4)); method = CodecId.STORE },
            EntrySpec("b") { data(LzxCabinet.sample(10_000, 5)); method = LhaWriter.LH6 },
            EntrySpec("c") { data(LzxCabinet.sample(10_000, 6)); method = LhaWriter.LH7 },
        )
        val read = read(LhaWriter.writeEntries(entries))
        assertEquals(listOf(CodecId.STORE, LhaWriter.LH6, LhaWriter.LH7), read.map { it.first.codec })
        for ((i, pair) in read.withIndex()) assertContentEquals(LzxCabinet.sample(10_000, 4 + i), pair.second)
    }

    @Feature("lha", "write")
    @Test
    fun theEncoderHandlesEdgeCases() {
        val inputs = listOf(
            ByteArray(3) { 7 },
            ByteArray(100_000),
            ByteArray(300_000) { (it % 251).toByte() },
            ByteArray(70_000) { (it ushr 8).toByte() },
            ByteArray(66_000) { if (it < 65_536) (it * 31 ushr 5).toByte() else ((it - 65_536) * 31 ushr 5).toByte() },
            ByteArray(40_000) { (it * 2654435761L ushr 11).toByte() }.let { it + it + it },
        )
        for (method in listOf(LhaWriter.LH5, LhaWriter.LH6, LhaWriter.LH7)) {
            for ((i, data) in inputs.withIndex()) {
                val lzh = LhaWriter.writeEntries(listOf(EntrySpec.file("f", data)), LhaWriter.Options { this.method = method })
                assertContentEquals(data, read(lzh).single().second, "${method.name} input $i")
            }
        }
    }

    @Feature("lha", "write")
    @Test
    fun outputIsDeterministic() {
        val got = variants.mapValues { (_, options) ->
            val lzh = LhaWriter.writeEntries(entries(), options)
            assertContentEquals(lzh, LhaWriter.writeEntries(entries(streamed = true), options), "streamed")
            "${lzh.size}:${Crc32.of(lzh).toString(16)}"
        }
        assertEquals(GOLDEN, got, "golden")
    }

    @Test
    fun whatLhaCannotHoldIsRefused() {
        val strictly = ArchiveWriteOptions { strict = true }
        fun refused(spec: EntrySpec, options: LhaWriter.Options = LhaWriter.Options.DEFAULT, write: ArchiveWriteOptions = strictly) {
            assertFailsWith<ArchiveFormatException>(spec.toString()) { LhaWriter.writeEntries(listOf(spec), options, write) }
        }
        refused(EntrySpec("a") { lastAccessed = ArchiveTime(1) })
        refused(EntrySpec("a") { created = ArchiveTime(1) })
        refused(EntrySpec("a") { windowsAttributes = 1 })
        refused(EntrySpec("a") { xattrs = mapOf("x" to ByteArray(1)) })
        refused(EntrySpec("a") { uid = 70_000 })
        refused(EntrySpec("a") { lastModified = ArchiveTime(-1) })
        refused(EntrySpec("a") { ownerName = "me" }, LhaWriter.Options { headerLevel = 0 })
        assertFailsWith<ArchiveFormatException> { LhaWriter.writeEntries(emptyList(), options = ArchiveWriteOptions { strict = true; comment = "c" }) }
        // Dropped quietly when not strict.
        val loose = read(LhaWriter.writeEntries(listOf(EntrySpec("a") { uid = 70_000; gid = 5; lastModified = ArchiveTime(-1) })))
        assertNull(loose.single().first.uid?.takeIf { it != 0L })
        assertEquals(5L, loose.single().first.gid)

        val any = ArchiveWriteOptions.DEFAULT
        refused(EntrySpec("h") { type = EntryType.HARD_LINK; linkTarget = "a" }, write = any)
        refused(EntrySpec("d") { type = EntryType.CHARACTER_DEVICE }, write = any)
        refused(EntrySpec("p") { type = EntryType.FIFO }, write = any)
        refused(EntrySpec("../a") {}, write = any)
        refused(EntrySpec("a|b") {}, write = any)
        refused(EntrySpec("a\\b") {}, LhaWriter.Options { headerLevel = 1 }, any)
        refused(EntrySpec("x".repeat(222)) {}, LhaWriter.Options { headerLevel = 0 }, any)
        refused(EntrySpec("d/" + "x".repeat(231)) {}, LhaWriter.Options { headerLevel = 1 }, any)
        LhaWriter.writeEntries(listOf(EntrySpec("d/" + "x".repeat(230)) {}), LhaWriter.Options { headerLevel = 1 })
        LhaWriter.writeEntries(listOf(EntrySpec("a\\b") {}))
        assertFailsWith<ArchiveFormatException> { LhaWriter.writeEntries(listOf(EntrySpec("a") {}, EntrySpec("a") {})) }
        assertFailsWith<ArchiveFormatException> { LhaWriter.writeEntries(listOf(EntrySpec("a") { data(ByteSource.of(ByteArray(5)), 6) })) }
        assertFailsWith<ArchiveFormatException> { LhaWriter.writeEntries(listOf(EntrySpec("a") { data(ByteSource.of(ByteArray(5)), 4) })) }
        assertFailsWith<ArchiveUnsupportedException> { LhaWriter.writeEntries(listOf(EntrySpec("a") { method = CodecId.BZIP2 })) }
        assertFailsWith<IllegalArgumentException> { LhaWriter.Options { method = CodecId("lh1") } }
        assertFailsWith<IllegalArgumentException> { LhaWriter.Options { headerLevel = 3 } }
    }

    @Test
    fun anEmptyArchiveIsTheEndMark() {
        assertContentEquals(byteArrayOf(0), LhaWriter.writeEntries(emptyList()))
    }

    private companion object {
        val GOLDEN = mapOf(
            "lh5-2" to "30945:f90f2198", "lh6-2" to "27611:133d3263", "lh7-2" to "27613:cf716839",
            "lh0-2" to "469684:79dac89c", "lh5-1" to "30948:19e5178f", "lh7-0" to "27410:46240291",
        )
    }
}
