package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.archive.rpm.RpmWriteOptions
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.rpm.RpmReader
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriter
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriter.Dependency
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriter.Relation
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
import kotlin.test.assertTrue

/**
 * The RPM writer read back by [RpmReader], which
 * checks the header digest and every file's SHA-256: each payload compression, the sorted file
 * list with directories, links, hard links and devices, owners, modes and times, determinism and
 * what it refuses. RpmWriterInteropTest has rpm and rpm2cpio read the same packages.
 */
class RpmWriterTest {
    private val files = listOf(
        "usr/share/tool/readme.txt" to LzxCabinet.sample(40_000, 1),
        "usr/bin/tool" to ByteArray(20_000) { (it * 7 / 3 + it / 900).toByte() },
        "usr/share/tool/ünïcode.txt" to LzxCabinet.sample(30_000, 3),
        "etc/tool.conf" to "key=value\n".encodeToByteArray(),
        "usr/share/tool/empty" to ByteArray(0),
        "usr/share/tool/noise.bin" to Random(3).nextBytes(9_000),
    )

    val pkg = RpmWriter.Package("tool", "1.2", "3") {
        epoch = 1
        summary = "A tool"
        description = "A tool, written by RpmWriter."
        license = "MIT"
        url = "https://example.org/tool"
        requires = listOf(Dependency("bash", Relation.GREATER_OR_EQUAL, "4"), Dependency("coreutils"))
        provides = listOf(Dependency("tool-cli", Relation.EQUAL, "1.2"))
        conflicts = listOf(Dependency("oldtool", Relation.LESS, "2"))
    }

    private fun entries(streamed: Boolean = false): List<EntrySpec> = files.mapIndexed { i, (name, data) ->
        EntrySpec(name) {
            if (streamed) data(ByteSource.of(data), data.size.toLong()) else data(data)
            lastModified = ArchiveTime(1_600_000_000L + 3602L * i)
            mode = if (name == "usr/bin/tool") 0x1ED else 0x1A4
            if (i == 2) { ownerName = "tool"; groupName = "staff" }
        }
    } + listOf(
        EntrySpec("usr/share/tool/") { type = EntryType.DIRECTORY; lastModified = ArchiveTime(1_500_000_000L) },
        EntrySpec("usr/bin/tool-link") { type = EntryType.SYMBOLIC_LINK; linkTarget = "tool" },
        EntrySpec("usr/bin/tool-hard") { type = EntryType.HARD_LINK; linkTarget = "usr/bin/tool" },
        EntrySpec("dev/tooldev") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 10; deviceMinor = 200; mode = 0x1B0 },
        EntrySpec("run/tool.fifo") { type = EntryType.FIFO },
    )

    private fun described(read: List<Pair<ArchiveEntry, ByteArray>>): List<String> = read.map { (entry, data) ->
        "${entry.name} ${entry.size} ${entry.type} ${entry.unixMode} ${entry.linkTarget} ${entry.lastModified} ${data.contentHashCode()}"
    }

    private fun read(rpm: ByteArray): List<Pair<ArchiveEntry, ByteArray>> =
        RpmReader(ByteArrayRandomAccessSource(rpm)).use { r -> r.entries().map { it to r.read(it, ArchiveLimits.DEFAULT) } }

    private val variants = mapOf(
        "gzip" to RpmWriteOptions.DEFAULT,
        "bzip2" to RpmWriteOptions { compression = CodecId.BZIP2 },
        "xz" to RpmWriteOptions { compression = CodecId.XZ },
        "zstd" to RpmWriteOptions { compression = CodecId.ZSTD; level = 3 },
        "store" to RpmWriteOptions { compression = CodecId.STORE },
    )

    @Feature("rpm", "write")
    @Test
    fun eachCompressionReadsBack() {
        val sorted = listOf(
            "dev/tooldev", "etc/tool.conf", "run/tool.fifo", "usr/bin/tool", "usr/bin/tool-hard", "usr/bin/tool-link",
            "usr/share/tool/", "usr/share/tool/empty", "usr/share/tool/noise.bin", "usr/share/tool/readme.txt", "usr/share/tool/ünïcode.txt",
        )
        for ((label, options) in variants) {
            for (streamed in listOf(false, true)) {
                val read = read(RpmWriter.write(pkg, entries(streamed), options))
                val placed = ByteArrayRandomAccessSink()
                val length = RpmWriter.write(pkg, entries(streamed), placed, options)
                assertEquals(placed.size, length, label)
                assertEquals(described(read), described(read(placed.toByteArray())), "$label written with random access")
                assertEquals(sorted, read.map { it.first.name }, "$label: sorted by path")
                val byName = read.associate { it.first.name to it }
                files.forEachIndexed { i, (name, data) ->
                    val (entry, bytes) = byName.getValue(name)
                    assertContentEquals(data, bytes, "$label: $name")
                    assertEquals(ArchiveTime(1_600_000_000L + 3602L * i), entry.lastModified, "$label: $name")
                    assertEquals(0x8000 or (if (name == "usr/bin/tool") 0x1ED else 0x1A4), entry.unixMode, name)
                    assertEquals(if (i == 2) "tool" else "root", entry.ownerName)
                    assertEquals(if (i == 2) "staff" else "root", entry.groupName)
                    assertEquals(options.compression, entry.codec, "$label: $name")
                }
                assertContentEquals(files[1].second, byName.getValue("usr/bin/tool-hard").second, "$label: the hard link")
                val link = byName.getValue("usr/bin/tool-link").first
                assertTrue(link.isSymbolicLink)
                assertEquals("tool", link.linkTarget)
                assertEquals(0xA1FF, link.unixMode)
                val dir = byName.getValue("usr/share/tool/").first
                assertTrue(dir.isDirectory)
                assertEquals(0x41ED, dir.unixMode)
                assertEquals(ArchiveTime(1_500_000_000L), dir.lastModified)
                val device = byName.getValue("dev/tooldev").first
                assertEquals(0x21B0, device.unixMode)
                assertEquals(10L to 200L, device.deviceMajor to device.deviceMinor)
                assertEquals(0x11A4, byName.getValue("run/tool.fifo").first.unixMode)
            }
        }
    }

    @Feature("rpm", "write")
    @Test
    fun outputIsDeterministic() {
        val got = variants.mapValues { (_, options) ->
            val rpm = RpmWriter.write(pkg, entries(), options)
            assertContentEquals(rpm, RpmWriter.write(pkg, entries(streamed = true), options), "streamed")
            "${rpm.size}:${Crc32.of(rpm).toString(16)}"
        }
        assertEquals(GOLDEN, got, "golden")
    }

    @Feature("rpm", "write")
    @Test
    fun anEmptyPackageReadsBack() {
        val rpm = RpmWriter.write(RpmWriter.Package("meta", "1", "1"), emptyList())
        assertEquals(emptyList(), read(rpm))
    }

    @Test
    fun whatRpmCannotHoldIsRefused() {
        val strictly = RpmWriteOptions { strict = true }
        fun refused(spec: EntrySpec, write: RpmWriteOptions = strictly) {
            assertFailsWith<ArchiveFormatException>(spec.toString()) { RpmWriter.write(pkg, listOf(spec), options = write) }
        }
        refused(EntrySpec("a") { uid = 5 })
        refused(EntrySpec("a") { lastAccessed = ArchiveTime(1) })
        refused(EntrySpec("a") { xattrs = mapOf("user.x" to ByteArray(1)) })
        refused(EntrySpec("a") { lastModified = ArchiveTime(-5) })
        // Dropped quietly when not strict.
        assertEquals(ArchiveTime(0), read(RpmWriter.write(pkg, listOf(EntrySpec("a") { uid = 5; lastModified = ArchiveTime(-5) }))).single().first.lastModified)

        val any = RpmWriteOptions.DEFAULT
        refused(EntrySpec("d") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 300 }, any)
        refused(EntrySpec("../a") {}, any)
        refused(EntrySpec("h") { type = EntryType.HARD_LINK; linkTarget = "missing" }, any)
        assertFailsWith<ArchiveFormatException> { RpmWriter.write(pkg, listOf(EntrySpec("a") {}, EntrySpec("a") {})) }
        assertFailsWith<ArchiveFormatException> { RpmWriter.write(pkg, listOf(EntrySpec("a") { data(ByteSource.of(ByteArray(5)), 6) })) }
        assertFailsWith<ArchiveUnsupportedException> { RpmWriter.write(pkg, listOf(EntrySpec("a") { method = CodecId.XZ })) }
        assertFailsWith<IllegalArgumentException> { RpmWriteOptions { compression = CodecId.LZMA } }
        assertFailsWith<IllegalArgumentException> { RpmWriter.Package("a b", "1", "1") }
        assertFailsWith<IllegalArgumentException> { RpmWriter.Package("a", "1-2", "1") }
        assertFailsWith<IllegalArgumentException> { Dependency("x", Relation.EQUAL) }
    }

    private companion object {
        val GOLDEN = mapOf(
            "gzip" to "23197:92c016b2", "bzip2" to "21236:7bfdf650", "xz" to "21053:69d30482",
            "zstd" to "24626:9d15a017", "store" to "103337:fb470978",
        )
    }
}
