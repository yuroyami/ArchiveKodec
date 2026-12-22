package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.cab.CabReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Cabinet sets: folders continued across cabinets and data blocks split between them, written
 * by [CabinetSet] as makecab lays them out and read through a [VolumeResolver] that looks the
 * cabinets up by the names they give. `CabSetInteropTest` checks the same sets against
 * cabextract.
 */
class CabSetTest {
    private fun sample(size: Int, seed: Int): ByteArray = LzxCabinet.sample(size, seed)

    private val files = listOf(
        "small.txt" to "one cabinet only".encodeToByteArray(),
        "first.txt" to sample(30_000, 1),
        "noise.bin" to Random(2).nextBytes(45_000),
        "empty" to ByteArray(0),
        "second.txt" to sample(70_001, 3),
        "last.bin" to Random(4).nextBytes(3_333),
    )

    private fun folders(method: Int) = listOf(
        CabinetSet.Folder(method, files.subList(0, 1)),
        CabinetSet.Folder(method, files.subList(1, 5)),
        CabinetSet.Folder(method, files.subList(5, 6)),
    )

    private class MapVolumes(val set: Map<String, ByteArray>) : VolumeResolver {
        val asked = ArrayList<String>()
        override fun volume(index: Int): RandomAccessSource? = null
        override fun volumeNamed(name: String): RandomAccessSource? {
            asked += name
            return set[name]?.let { ByteArrayRandomAccessSource(it) }
        }
    }

    private fun open(set: Map<String, ByteArray>, name: String, limits: ArchiveLimits = ArchiveLimits.DEFAULT): CabReader =
        ArchiveKodec.open(ByteArrayRandomAccessSource(set.getValue(name)), ArchiveOpenOptions {
            volumes = MapVolumes(set)
            this.limits = limits
        }) as CabReader

    /** Read every file of [reader] three ways and compare with [expected]. */
    private fun check(reader: CabReader, expected: List<Pair<String, ByteArray>>, label: String) {
        val entries = reader.entries()
        assertEquals(expected.map { it.first }, entries.map { it.name }, label)
        for ((k, entry) in entries.withIndex()) {
            assertEquals(expected[k].second.size.toLong(), entry.size)
            assertContentEquals(expected[k].second, reader.read(entry), "$label: ${entry.name}")
            val out = ArrayList<Byte>()
            reader.read(entry, ByteSink { b, o, n -> for (i in o until o + n) out += b[i] }, ArchiveLimits.DEFAULT)
            assertContentEquals(expected[k].second, out.toByteArray(), "$label: ${entry.name} to a sink")
        }
        val got = HashMap<String, ArrayList<Byte>>()
        reader.readEach(entries.reversed()) { e -> ArrayList<Byte>().also { got[e.name] = it }.let { o -> ByteSink { b, off, n -> for (i in off until off + n) o += b[i] } } }
        for ((name, data) in expected) assertContentEquals(data, got.getValue(name).toByteArray(), "$label: readEach $name")
    }

    @Feature("cab", "spanning")
    @Test
    fun setsReadFromAnyCabinet() {
        for (method in listOf(CabinetSet.STORED, CabinetSet.MSZIP)) {
            for (capacity in listOf(9_000, 25_000, 50_000)) {
                for (reserve in listOf(false, true)) {
                    val set = CabinetSet.build(folders(method), capacity, reserve = reserve, checksums = !reserve).toMap()
                    assertTrue(set.size > 1, "a set of ${set.size}")
                    for (name in set.keys) open(set, name).use { check(it, files, "method $method, $capacity bytes, reserve $reserve, opened on $name") }
                }
            }
        }
    }

    @Feature("cab", "spanning")
    @Test
    fun aBlockSplitThroughSeveralCabinets() {
        // Each cabinet holds less than one data block, so blocks are split across three or more cabinets.
        val one = listOf("one.bin" to Random(5).nextBytes(70_000), "two.txt" to sample(5_000, 6))
        for (method in listOf(CabinetSet.STORED, CabinetSet.MSZIP)) {
            val set = CabinetSet.build(listOf(CabinetSet.Folder(method, one)), 12_000).toMap()
            assertTrue(set.size >= 6, "a set of ${set.size}")
            open(set, "set1.cab").use { check(it, one, "method $method") }
            open(set, "set${set.size / 2}.cab").use { check(it, one, "method $method from the middle") }
        }
    }

    @Test
    fun cabinetsAreAskedForOnceEach() {
        val set = CabinetSet.build(folders(CabinetSet.MSZIP), 25_000).toMap()
        val volumes = MapVolumes(set)
        (ArchiveKodec.open(ByteArrayRandomAccessSource(set.getValue("set2.cab")), ArchiveOpenOptions { this.volumes = volumes }) as CabReader).use {
            assertEquals(files.size, it.entries().size)
            assertEquals((set.keys - "set2.cab").sorted(), volumes.asked.sorted())
        }
    }

    @Test
    fun withoutAResolverACabinetListsItsOwnFiles() {
        val set = CabinetSet.build(folders(CabinetSet.MSZIP), 25_000).toMap()
        CabReader(ByteArrayRandomAccessSource(set.getValue("set1.cab"))).use { reader ->
            val entries = reader.entries()
            assertEquals("small.txt", entries[0].name)
            assertContentEquals(files[0].second, reader.read(entries[0]))
            val error = assertFailsWith<ArchiveUnsupportedException> { reader.read(entries[1]) }
            assertTrue("VolumeResolver" in error.message.orEmpty(), error.message)
        }
    }

    @Test
    fun aMissingCabinetIsNamed() {
        val set = CabinetSet.build(folders(CabinetSet.STORED), 25_000).toMap()
        assertTrue(set.size >= 4)
        val partial = set - "set3.cab"
        open(partial, "set1.cab").use { reader ->
            val entries = reader.entries()
            assertContentEquals(files[0].second, reader.read(entries[0]))
            val error = assertFailsWith<ArchiveFormatException> { reader.read(entries.first { it.name == "second.txt" }) }
            assertTrue("set3.cab" in error.message.orEmpty(), error.message)
        }
        open(partial, "set4.cab").use { reader ->
            val error = assertFailsWith<ArchiveFormatException> { reader.read(reader.entries().first { it.name == "second.txt" }) }
            assertTrue("set3.cab" in error.message.orEmpty(), error.message)
        }
    }

    @Test
    fun damagedSets() {
        val set = CabinetSet.build(folders(CabinetSet.MSZIP), 25_000).toMap()
        // A cabinet that names an earlier one as its next: the set loops.
        val loop = set + ("set2.cab" to rename(set.getValue("set2.cab"), "set3.cab", "set1.cab"))
        assertFailsWith<ArchiveFormatException> { open(loop, "set1.cab").use { it.entries() } }
        // More cabinets than the limit allows.
        assertFailsWith<DecompressionBombException> { open(set, "set1.cab", ArchiveLimits { maxSegments = 2 }).use { it.entries() } }
        // A changed byte in the second cabinet's data fails its block checksum.
        val second = set.getValue("set2.cab").copyOf().also { it[it.size - 5] = (it[it.size - 5].toInt() xor 1).toByte() }
        open(set + ("set2.cab" to second), "set1.cab").use { reader ->
            assertFailsWith<ArchiveFormatException> { for (e in reader.entries()) reader.read(e) }
        }
        // A continued folder whose second part names another compression type.
        val stored = CabinetSet.build(folders(CabinetSet.STORED), 25_000).toMap()
        open(set + ("set2.cab" to stored.getValue("set2.cab")), "set1.cab").use { reader ->
            assertFailsWith<ArchiveException> { for (e in reader.entries()) reader.read(e) }
        }
        // Random damage anywhere in the set fails only with ArchiveException.
        val random = Random(77)
        val names = set.keys.toList()
        repeat(300) {
            val damaged = HashMap(set)
            repeat(1 + random.nextInt(4)) {
                val name = names[random.nextInt(names.size)]
                val bytes = damaged.getValue(name).copyOf()
                val at = if (random.nextBoolean()) random.nextInt(minOf(bytes.size, 400)) else random.nextInt(bytes.size)
                bytes[at] = random.nextInt(256).toByte()
                damaged[name] = bytes
            }
            try {
                open(damaged, names[random.nextInt(names.size)]).use { reader -> for (e in reader.entries()) reader.read(e) }
            } catch (_: ArchiveException) {
            }
        }
    }

    /** [cabinet] with the set name [from] in its header replaced by [to], of the same length. */
    private fun rename(cabinet: ByteArray, from: String, to: String): ByteArray {
        val a = from.encodeToByteArray()
        val b = to.encodeToByteArray()
        require(a.size == b.size)
        val copy = cabinet.copyOf()
        val at = (0..copy.size - a.size).first { i -> a.indices.all { copy[i + it] == a[it] } }
        b.copyInto(copy, at)
        return copy
    }
}
