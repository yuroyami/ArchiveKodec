package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.dmg.HfsReader
import io.github.yuroyami.archivekodec.archive.dmg.HfsWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The HFS+ writer (design/stage-6-symmetry.md, step 13e and D9) read back by [HfsReader]:
 * folders, files, resource forks, symbolic and hard links, devices, modes, owners, the four dates
 * and extended attributes, on HFS+ and HFSX with several block sizes; names decomposed and
 * ordered; determinism and what it refuses. HfsWriterInteropTest has `fsck.hfsplus` check the
 * volumes and 7-Zip extract them, and checks the case folding against `fsck.hfsplus`.
 */
class HfsWriterTest {
    private val files = listOf(
        "readme.txt" to LzxCabinet.sample(40_000, 1),
        "Docs/big.bin" to Random(3).nextBytes(300_001),
        "Docs/deep/caf\u00e9 \u00fcber.txt" to LzxCabinet.sample(5_000, 2),
        "empty" to ByteArray(0),
        "one" to byteArrayOf(42),
        "time:table" to "colon".encodeToByteArray(),
    )

    private val resource = ByteArray(1000) { (it * 13).toByte() }

    private fun entries(streamed: Boolean = false): List<EntrySpec> = listOf(
        EntrySpec("Docs/") { type = EntryType.DIRECTORY; mode = 0x1C0; lastModified = ArchiveTime(1_500_000_000L); xattrs = mapOf("user.folder" to byteArrayOf(1, 2, 3)) },
    ) + files.mapIndexed { i, (name, data) ->
        EntrySpec(name) {
            if (streamed) data(ByteSource.of(data), data.size.toLong()) else data(data)
            lastModified = ArchiveTime(1_600_000_000L + 3602L * i)
            created = ArchiveTime(1_400_000_000L + i)
            lastAccessed = ArchiveTime(1_650_000_000L + i)
            statusChanged = ArchiveTime(1_610_000_000L + i)
            mode = 0x1A4 + i
            uid = 501L + i
            gid = 20
        }
    } + listOf(
        EntrySpec("readme.txt:rsrc") { data(resource) },
        EntrySpec("link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "Docs/deep/caf\u00e9 \u00fcber.txt"; lastModified = ArchiveTime(1_700_000_000L) },
        EntrySpec("Docs/hard") { type = EntryType.HARD_LINK; linkTarget = "readme.txt" },
        EntrySpec("hard2") { type = EntryType.HARD_LINK; linkTarget = "readme.txt" },
        EntrySpec("dev/tty") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 4; deviceMinor = 65; mode = 0x1B6 },
        EntrySpec("dev/disk") { type = EntryType.BLOCK_DEVICE; deviceMajor = 1; deviceMinor = 0x10203 },
        EntrySpec("dev/pipe") { type = EntryType.FIFO },
        EntrySpec("tagged") { data(byteArrayOf(7)); xattrs = mapOf("com.apple.FinderInfo" to ByteArray(32) { it.toByte() }, "user.a" to ByteArray(0)) },
    )

    private fun read(volume: ByteArray): List<Pair<ArchiveEntry, ByteArray>> =
        HfsReader(ByteArrayRandomAccessSource(volume)).use { r -> r.entries().map { it to if (it.isDirectory) ByteArray(0) else r.read(it, ArchiveLimits.DEFAULT) } }

    private val variants = mapOf(
        "hfs+" to HfsWriter.Options.DEFAULT,
        "hfsx" to HfsWriter.Options { caseSensitive = true; volumeName = "Case Volume" },
        "512" to HfsWriter.Options { blockSize = 512 },
        "64k" to HfsWriter.Options { blockSize = 65536 },
        "sized" to HfsWriter.Options { size = 4L shl 20 },
    )

    /** The names as HFS+ stores them: decomposed. */
    private val stored = mapOf("Docs/deep/caf\u00e9 \u00fcber.txt" to "Docs/deep/cafe\u0301 u\u0308ber.txt")

    @Feature("hfs", "write")
    @Test
    fun eachVariantReadsBack() {
        for ((label, options) in variants) {
            for (streamed in listOf(false, true)) {
                val volume = HfsWriter.writeEntries(entries(streamed), options)
                if (label == "sized") assertEquals(4 shl 20, volume.size)
                val read = read(volume)
                val byName = read.associate { it.first.name to it }
                val names = read.map { it.first.name }
                for (dir in listOf("Docs/", "Docs/deep/", "dev/")) assertTrue(byName.getValue(dir).first.isDirectory, "$label: $dir")
                files.forEachIndexed { i, (name, data) ->
                    val (entry, bytes) = byName[stored[name] ?: name] ?: error("$label: no $name in $names")
                    assertContentEquals(data, bytes, "$label: $name")
                    assertEquals(ArchiveTime(1_600_000_000L + 3602L * i), entry.lastModified, "$label: $name")
                    assertEquals(ArchiveTime(1_400_000_000L + i), entry.created, "$label: $name")
                    assertEquals(ArchiveTime(1_650_000_000L + i), entry.lastAccessed, "$label: $name")
                    assertEquals(ArchiveTime(1_610_000_000L + i), entry.statusChanged, "$label: $name")
                    assertEquals(0x8000 or (0x1A4 + i), entry.unixMode, "$label: $name")
                    assertEquals(501L + i, entry.uid)
                    assertEquals(20L, entry.gid)
                }
                assertContentEquals(resource, byName.getValue("readme.txt:rsrc").second, label)
                for (hard in listOf("Docs/hard", "hard2")) {
                    val (entry, bytes) = byName.getValue(hard)
                    assertContentEquals(files[0].second, bytes, "$label: $hard")
                    assertEquals(0x81A4, entry.unixMode)
                    assertEquals(501L, entry.uid)
                }
                val docs = byName.getValue("Docs/").first
                assertEquals(0x41C0, docs.unixMode)
                assertEquals(ArchiveTime(1_500_000_000L), docs.lastModified)
                assertContentEquals(byteArrayOf(1, 2, 3), docs.xattrs.getValue("user.folder"))
                val link = byName.getValue("link").first
                assertTrue(link.isSymbolicLink)
                assertEquals("Docs/deep/caf\u00e9 \u00fcber.txt", link.linkTarget)
                assertEquals(0xA1ED, link.unixMode)
                val tty = byName.getValue("dev/tty").first
                assertEquals(0x21B6, tty.unixMode)
                assertEquals(4L, tty.deviceMajor)
                assertEquals(65L, tty.deviceMinor)
                val disk = byName.getValue("dev/disk").first
                assertEquals(0x61A4, disk.unixMode)
                assertEquals(0x10203L, disk.deviceMinor)
                assertEquals(0x11A4, byName.getValue("dev/pipe").first.unixMode)
                val tagged = byName.getValue("tagged").first
                assertEquals(setOf("com.apple.FinderInfo", "user.a"), tagged.xattrs.keys)
                assertContentEquals(ByteArray(32) { it.toByte() }, tagged.xattrs.getValue("com.apple.FinderInfo"))
                // The root's children are listed in catalog order: case folded on HFS+, by code unit on HFSX.
                val root = names.filter { '/' !in it.trimEnd('/') && !it.endsWith(":rsrc") }
                val expected = if (options.caseSensitive) listOf("Docs/", "dev/", "empty", "hard2", "link", "one", "readme.txt", "tagged", "time:table")
                else listOf("dev/", "Docs/", "empty", "hard2", "link", "one", "readme.txt", "tagged", "time:table")
                assertEquals(expected, root, label)
            }
        }
    }

    @Feature("hfs", "write")
    @Test
    fun namesFoldOnHfsPlusAndNotOnHfsx() {
        val pair = listOf(EntrySpec.file("Read.me", byteArrayOf(1)), EntrySpec.file("read.ME", byteArrayOf(2)))
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(pair) }
        assertEquals(2, read(HfsWriter.writeEntries(pair, HfsWriter.Options { caseSensitive = true })).size)
        // Composed and decomposed forms are one name on both.
        val forms = listOf(EntrySpec.file("\u00e9", byteArrayOf(1)), EntrySpec.file("e\u0301", byteArrayOf(2)))
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(forms, HfsWriter.Options { caseSensitive = true }) }
        // HFS+ keeps the OHM, KELVIN and ANGSTROM signs apart from the letters they resemble.
        val signs = listOf("k" to "\u212A", "\u03C9" to "\u2126", "\u00E5" to "\u212B").flatMap { (a, b) -> listOf(EntrySpec.file("x$a", byteArrayOf(1)), EntrySpec.file("x$b", byteArrayOf(2))) }
        assertEquals(6, read(HfsWriter.writeEntries(signs)).size)
        // Ignorable characters are folded away on HFS+.
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(listOf(EntrySpec.file("ab", byteArrayOf()), EntrySpec.file("a\u200Db", byteArrayOf()))) }
        // Many names: catalog B-trees of several levels.
        val many = (0 until 6000).map { EntrySpec.file("d${it % 3}/F-%05d.txt".replace("%05d", it.toString().padStart(5, '0')), ByteArray(it % 3) { 9 }) }
        for (options in listOf(HfsWriter.Options.DEFAULT, HfsWriter.Options { caseSensitive = true })) {
            val read = read(HfsWriter.writeEntries(many, options)).filter { !it.first.isDirectory }
            assertEquals(6000, read.size)
            assertEquals(many.map { it.name }.sorted(), read.map { it.first.name }.sorted())
        }
    }

    @Feature("hfs", "write")
    @Test
    fun outputIsDeterministic() {
        val got = variants.filterKeys { it != "64k" }.mapValues { (_, options) ->
            val volume = HfsWriter.writeEntries(entries(), options)
            assertContentEquals(volume, HfsWriter.writeEntries(entries(streamed = true), options), "streamed")
            val out = ByteArrayBuilder(volume.size)
            val size = HfsWriter.writeEntries(entries(), ByteSink { b, o, l -> out.append(b, o, l) }, options)
            assertEquals(volume.size.toLong(), size)
            assertContentEquals(volume, out.takeByteArray(), "sink")
            "${volume.size}:${Crc32.of(volume).toString(16)}"
        }
        assertEquals(GOLDEN, got, "golden")
    }

    @Test
    fun whatHfsCannotHoldIsRefused() {
        val strictly = ArchiveWriteOptions { strict = true }
        fun refused(spec: EntrySpec, write: ArchiveWriteOptions = strictly) {
            assertFailsWith<ArchiveFormatException>(spec.toString()) { HfsWriter.writeEntries(listOf(spec), options = write) }
        }
        refused(EntrySpec("a") { ownerName = "me" })
        refused(EntrySpec("a") { windowsAttributes = 1 })
        refused(EntrySpec("a") { comment = "c" })
        refused(EntrySpec("a") { lastModified = ArchiveTime(-2_082_844_801L) })
        refused(EntrySpec("a") { lastModified = ArchiveTime(4_294_967_296L - 2_082_844_800L) })
        refused(EntrySpec("a") { xattrs = mapOf("big" to ByteArray(HfsWriter.MAX_INLINE_ATTRIBUTE + 1)) })
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(emptyList(), options = ArchiveWriteOptions { strict = true; comment = "c" }) }
        // Dropped quietly when not strict.
        val loose = read(HfsWriter.writeEntries(listOf(EntrySpec("a") {
            ownerName = "me"; lastModified = ArchiveTime(-2_082_844_801L); xattrs = mapOf("big" to ByteArray(5000), "small" to ByteArray(4))
        })))
        assertNull(loose.single().first.lastModified)
        assertEquals(setOf("small"), loose.single().first.xattrs.keys)
        HfsWriter.writeEntries(listOf(EntrySpec("a") { xattrs = mapOf("max" to ByteArray(HfsWriter.MAX_INLINE_ATTRIBUTE)) }), options = strictly)

        val any = ArchiveWriteOptions.DEFAULT
        refused(EntrySpec("../a") {}, any)
        refused(EntrySpec("/a") {}, any)
        refused(EntrySpec("a//b") {}, any)
        refused(EntrySpec("a\u0000b") {}, any)
        refused(EntrySpec("x".repeat(256)) {}, any)
        HfsWriter.writeEntries(listOf(EntrySpec("x".repeat(255)) {}))
        refused(EntrySpec("h") { type = EntryType.HARD_LINK; linkTarget = "nowhere" }, any)
        refused(EntrySpec("d") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 256 }, any)
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(listOf(EntrySpec("d/") { type = EntryType.DIRECTORY }, EntrySpec("h") { type = EntryType.HARD_LINK; linkTarget = "d" })) }
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(listOf(EntrySpec("a") {}, EntrySpec("a") {})) }
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(listOf(EntrySpec("a") {}, EntrySpec("a/b") {})) }
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(listOf(EntrySpec("a") { data(ByteSource.of(ByteArray(5)), 6) })) }
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(listOf(EntrySpec("a") { data(ByteSource.of(ByteArray(5)), 4) })) }
        assertFailsWith<ArchiveFormatException> { HfsWriter.writeEntries(listOf(EntrySpec("a") { data(ByteArray(1 shl 20)) }), HfsWriter.Options { size = 1L shl 20 }) }
        assertFailsWith<IllegalArgumentException> { HfsWriter.Options { blockSize = 1000 } }
        assertFailsWith<IllegalArgumentException> { HfsWriter.Options { volumeName = "a:b" } }
        assertFailsWith<IllegalArgumentException> { HfsWriter.Options { volumeName = "" } }
    }

    @Test
    fun anEmptyVolumeReadsBack() {
        val volume = HfsWriter.writeEntries(emptyList())
        assertEquals(emptyList(), read(volume).map { it.first.name })
        assertEquals(0x48, volume[1024].toInt())
    }

    private companion object {
        val GOLDEN = mapOf(
            "hfs+" to "413696:df910f97", "hfsx" to "413696:ab273459", "512" to "380416:90c30c9", "sized" to "4194304:af69200b",
        )
    }
}
