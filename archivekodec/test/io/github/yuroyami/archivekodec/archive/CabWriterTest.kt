package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The CAB writer (design/stage-6-symmetry.md, step 7) read back by [CabReader]: stored, MSZIP and
 * LZX folders, files across folders, cabinet sets, determinism and what it refuses.
 * CabWriterInteropTest has cabextract and gcab read the same cabinets.
 */
class CabWriterTest {
    private val files = listOf(
        "readme.txt" to LzxCabinet.sample(40_000, 1),
        "bin/tool.dat" to ByteArray(20_000) { (it * 7 / 3 + it / 900).toByte() },
        "docs/ünïcode.txt" to LzxCabinet.sample(70_000, 3),
        "empty" to ByteArray(0),
        "noise.bin" to noise(9_000),
    )

    private fun entries(configure: EntrySpec.Builder.(Int) -> Unit = {}) = files.mapIndexed { i, (name, data) ->
        EntrySpec(name) { data(data); lastModified = ArchiveTime(1_600_000_000L + 3602L * i); configure(i) }
    }

    private fun read(cab: ByteArray, volumes: VolumeResolver? = null): List<Pair<ArchiveEntry, ByteArray>> {
        val reader = if (volumes == null) CabReader(ByteArrayRandomAccessSource(cab)) else CabReader(ByteArrayRandomAccessSource(cab), ArchiveOpenOptions { this.volumes = volumes })
        return reader.use { r -> r.entries().map { it to r.read(it, ArchiveLimits.DEFAULT) } }
    }

    private fun assertFiles(read: List<Pair<ArchiveEntry, ByteArray>>, label: String) {
        assertEquals(files.map { it.first }, read.map { it.first.name }, label)
        for ((i, pair) in read.withIndex()) assertContentEquals(files[i].second, pair.second, "$label: ${pair.first.name}")
    }

    @Feature("cab", "write")
    @Test
    fun eachMethodReadsBack() {
        val methods = listOf(
            CabWriter.Options { method = CodecId.STORE },
            CabWriter.Options.DEFAULT,
            CabWriter.Options { methodOptions = LevelOptions(9) },
            CabWriter.Options { method = CodecId.LZX },
            CabWriter.Options { method = CodecId.LZX; methodOptions = LzxOptions { windowBits = 15; level = 1 } },
            CabWriter.Options { method = CodecId.LZX; methodOptions = LzxOptions { windowBits = 17; e8Translation = true } },
        )
        for (options in methods) {
            val cab = CabWriter.writeEntries(entries(), options)
            val read = read(cab)
            assertFiles(read, "$options")
            for ((i, pair) in read.withIndex()) {
                assertEquals(1_600_000_000L + 3602L * i, pair.first.lastModifiedEpochSeconds, "time of ${pair.first.name}")
                assertEquals(0x20, pair.first.windowsAttributes)
            }
            assertEquals(ArchiveFormat.CAB, ArchiveKodec.sniff(cab))
        }
    }

    /** Entries choose their folder's method; a method change or [CabWriter.Options.folderSize] starts a folder. */
    @Feature("cab", "write")
    @Test
    fun filesGoAcrossFolders() {
        val mixed = entries { i -> method = listOf(CodecId.STORE, CodecId.DEFLATE, CodecId.DEFLATE, CodecId.LZX, CodecId.LZX)[i] }
        val cab = CabWriter.writeEntries(mixed)
        assertEquals(3, u16(cab, 26), "folders")
        assertEquals(listOf(0, 1, 3), (0 until 3).map { u16(cab, 36 + 8 * it + 6) and 0xF })
        assertFiles(read(cab), "mixed")
        // 50,000 bytes per folder: readme.txt; tool.dat; ünïcode.txt, larger, alone; the empty file and noise.bin.
        val split = CabWriter.writeEntries(entries(), CabWriter.Options { folderSize = 50_000 })
        assertEquals(4, u16(split, 26), "folders")
        assertFiles(read(split), "split")
        // A file larger than folderSize gets a folder of its own; an empty folder takes the next file.
        assertEquals(4, u16(CabWriter.writeEntries(entries(), CabWriter.Options { folderSize = 1 }), 26))
    }

    @Feature("cab", "write")
    @Test
    fun namesTimesAndAttributesAreStored() {
        val cab = CabWriter.writeEntries(listOf(
            EntrySpec.file("dir/a.txt", byteArrayOf(1)) { windowsAttributes = 0x01 or 0x02 or 0x04 },
            EntrySpec.file("run.sh", byteArrayOf(2)) { mode = 0x1ED },
            EntrySpec.file("old", byteArrayOf(3)) { lastModified = ArchiveTime(0) },
            EntrySpec.directory("dir"),
            EntrySpec.file("日本.txt", byteArrayOf(4)),
        ))
        val read = read(cab)
        assertEquals(listOf("dir/a.txt", "run.sh", "old", "日本.txt"), read.map { it.first.name })
        assertEquals(listOf(0x07, 0x20, 0x20, 0x20), read.map { it.first.windowsAttributes })
        assertEquals(listOf(315_532_800L, 315_532_800L, 315_532_800L, 315_532_800L), read.map { it.first.lastModifiedEpochSeconds })
        // The stored name uses a backslash; the UTF-8 and execute attributes are CAB's own bits.
        assertTrue("dir\\a.txt" in cab.decodeToString())
        val name = "run.sh".encodeToByteArray()
        val record = (0..cab.size - name.size).first { at -> name.indices.all { cab[at + it] == name[it] } } - 16
        assertEquals(0x60, u16(cab, record + 14))
    }

    @Feature("cab", "write")
    @Test
    fun outputIsDeterministic() {
        val golden = mapOf(
            "store" to CabWriter.Options { method = CodecId.STORE },
            "mszip" to CabWriter.Options.DEFAULT,
            "lzx" to CabWriter.Options { method = CodecId.LZX },
            "lzx-15" to CabWriter.Options { method = CodecId.LZX; methodOptions = LzxOptions { windowBits = 15 } },
            "folders" to CabWriter.Options { folderSize = 50_000 },
        ).mapValues { (_, options) -> CabWriter.writeEntries(entries(), options).let { "${it.size}:${Crc32.of(it).toString(16)}" } }
        val set = CabWriter.writeSet(entries(), CabWriter.Options { method = CodecId.LZX; cabinetSize = 20_000 })
            .joinToString(" ") { (name, bytes) -> "$name=${bytes.size}:${Crc32.of(bytes).toString(16)}" }
        assertEquals(GOLDEN, golden + ("set" to set))
        // The sink form writes the same bytes.
        val sink = ByteArrayRandomAccessSink()
        assertEquals(golden.getValue("mszip").substringBefore(':').toLong(), CabWriter.writeEntries(entries(), sink))
        assertContentEquals(CabWriter.writeEntries(entries()), sink.toByteArray())
    }

    @Feature("cab", "write-spanning")
    @Test
    fun setsSplitAtTheCabinetSize() {
        for ((method, size) in listOf(CodecId.STORE to 30_000L, CodecId.DEFLATE to 12_000L, CodecId.LZX to 5_000L, CodecId.LZX to 1024L)) {
            val options = CabWriter.Options { this.method = method; cabinetSize = size; setId = 4242; cabinetNames = CabWriter.CabinetNames { "part${it + 1}.cab" } }
            val set = CabWriter.writeSet(entries(), options)
            assertTrue(set.size > 1, "$method $size")
            assertEquals(set.indices.map { "part${it + 1}.cab" }, set.map { it.first })
            val byName = set.toMap()
            val volumes = object : VolumeResolver {
                override fun volume(index: Int): RandomAccessSource? = null
                override fun volumeNamed(name: String): RandomAccessSource? = byName[name]?.let(::ByteArrayRandomAccessSource)
            }
            for ((k, cabinet) in set.withIndex()) {
                val bytes = cabinet.second
                assertTrue(bytes.size <= size, "${cabinet.first}: ${bytes.size}")
                val flags = u16(bytes, 30)
                assertEquals(if (k > 0) 1 else 0, flags and 1)
                assertEquals(if (k < set.size - 1) 2 else 0, flags and 2)
                assertEquals(4242, u16(bytes, 32))
                assertEquals(k, u16(bytes, 34))
                // Every cabinet of the set lists the whole set's files through the resolver.
                assertFiles(read(bytes, volumes), "$method $size from ${cabinet.first}")
            }
            // Written through sinks, the same cabinets.
            val sinks = ArrayList<ByteArrayRandomAccessSink>()
            assertEquals(set.size, CabWriter.writeSet(entries(), { _, _ -> ByteArrayRandomAccessSink().also { sinks += it } }, options))
            for ((k, sink) in sinks.withIndex()) assertContentEquals(set[k].second, sink.toByteArray())
        }
        // Without a size the set is one cabinet, the one writeEntries writes.
        val one = CabWriter.writeSet(entries(), CabWriter.Options.DEFAULT)
        assertEquals(listOf("disk1.cab"), one.map { it.first })
        assertContentEquals(CabWriter.writeEntries(entries()), one.single().second)
    }

    @Feature("cab", "write-spanning")
    @Test
    fun aFolderWhoseFileListDoesNotFitIsRefused() {
        val many = (0 until 100).map { EntrySpec.file("a-rather-long-file-name-number-$it.txt", byteArrayOf(it.toByte())) }
        assertFailsWith<ArchiveFormatException> { CabWriter.writeSet(many, CabWriter.Options { cabinetSize = 2048 }) }
        assertFailsWith<IllegalArgumentException> { CabWriter.writeEntries(many, CabWriter.Options { cabinetSize = 2048 }) }
        assertFailsWith<IllegalArgumentException> { CabWriter.Options { cabinetSize = 100 } }
    }

    @Test
    fun whatACabinetCannotHoldIsRefused() {
        fun write(vararg entries: EntrySpec, strict: Boolean = false) =
            CabWriter.writeEntries(entries.toList(), options = ArchiveWriteOptions { this.strict = strict })
        assertFailsWith<ArchiveFormatException> { write(EntrySpec.symbolicLink("l", "t")) }
        assertFailsWith<ArchiveFormatException> { write(EntrySpec("f") { type = EntryType.FIFO }) }
        for (name in listOf("/abs", "a//b", "a/../b", "./a", "a\\b", "a/", "x\u0000y", "n".repeat(256))) {
            assertFailsWith<ArchiveFormatException>(name) { write(EntrySpec.file(name, ByteArray(1))) }
        }
        // Strict writing refuses what a cabinet drops; without it they are dropped.
        val dropped = listOf<EntrySpec.Builder.() -> Unit>(
            { mode = 0x1A4 }, { uid = 1 }, { ownerName = "u" }, { lastAccessed = ArchiveTime(5) }, { created = ArchiveTime(5) },
            { xattrs = mapOf("user.a" to byteArrayOf(1)) }, { comment = "c" }, { windowsAttributes = 0x10 },
        )
        for (configure in dropped) {
            val entry = EntrySpec("f") { data(ByteArray(3)); configure() }
            assertFailsWith<ArchiveFormatException> { write(entry, strict = true) }
            assertEquals(1, read(write(entry)).size)
        }
        assertFailsWith<ArchiveFormatException> { write(EntrySpec.directory("d"), strict = true) }
        assertEquals(0, read(write(EntrySpec.directory("d"))).size)
        assertFailsWith<ArchiveUnsupportedException> { write(EntrySpec.file("f", ByteArray(1)) { method = CodecId.BZIP2 }) }
        assertFailsWith<IllegalArgumentException> { write(EntrySpec.file("f", ByteArray(1)) { method = CodecId.STORE; options = LevelOptions(1) }) }
        // Data that ends early or runs past its size.
        assertFailsWith<ArchiveFormatException> { write(EntrySpec("f") { data(ByteSource.of(ByteArray(10)), 11) }) }
        assertFailsWith<ArchiveFormatException> { write(EntrySpec("f") { data(ByteSource.of(ByteArray(10)), 9) }) }
        // A streamed entry is read once.
        assertContentEquals(ByteArray(70_000) { it.toByte() }, read(write(EntrySpec("s") { data(ByteSource.of(ByteArray(70_000) { it.toByte() }), 70_000) })).single().second)
        // No entries: an empty cabinet.
        assertEquals(0, read(write()).size)
    }

    private fun u16(bytes: ByteArray, at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    private companion object {
        fun noise(size: Int): ByteArray {
            var x = 31
            return ByteArray(size) { x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5); x.toByte() }
        }

        /** Size and CRC-32 of each cabinet, the same on every platform (design/stage-6-symmetry.md, D4). */
        val GOLDEN = mapOf(
            "store" to "139223:245e3ba1",
            "mszip" to "25682:ca32b3ce",
            "lzx" to "25379:52993f74",
            "lzx-15" to "25377:27eb06bc",
            "folders" to "25455:3c5324a5",
            "set" to "disk1.cab=20000:2726c68f disk2.cab=5604:97b5ae0c",
        )
    }
}
