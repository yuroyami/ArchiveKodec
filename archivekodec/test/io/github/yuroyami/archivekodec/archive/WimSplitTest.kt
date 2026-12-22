package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.archive.wim.WimReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A split WIM, gzipped: `wimlib-imagex capture src t.wim tiny --compress=lzx` then
 * `wimlib-imagex split t.wim t.swm 0.002` (wimlib-imagex 1.14.4), three parts. The tree:
 * a.txt (24223 bytes of words), sub/b.bin (1500 random bytes) and c.txt ("the third file"
 * 300 times), modified 2024-05-06T07:08:10Z. Part 1 holds the image metadata, part 2 a.txt
 * and part 3 b.bin and c.txt, each part with its own resource table. `WimSplitInteropTest`
 * checks larger splits against `wimlib-imagex apply`.
 */
@OptIn(ExperimentalEncodingApi::class)
class WimSplitTest {
    private val part1Gz = Base64.decode(
        "H4sIAAAAAAAC//MNDvf0ZWBguADEDLyMDF0MLAwMDQwMWScZ5Hl6HVdnz/ncurFQlZGRgZmBEajEiAEMmOYxQhhQPgMTM4S6wIjCpztQUwA5k4mB1dWA4TP/nCmeLjuj" +
        "NiVMdTk8aXNCqbsL192nG4szLkZ0BWRZtOi0agdOlj18aEvCDc9CC5BuCUYGBUZFvkZZ+V2u636sb2e+DzHVwIjP6HGYW+sm1Qbn338Dv6xm15Dfea7hrV6shdBX44eW" +
        "f57vDxf2SO0zKTXNWvGlJuv9t/qt3soLpgkLHWTa3LDm/wSTsPfJbk9vznUsPBd89Nyy1SxLBLolj25sTbzgKjxncUjlH6udYXqPn+y5UPzXI9DTLNjcVWzZfgaHcxDr" +
        "2S5AfZfABKEZwXHB/esHS/QLy4VKBhJhgns/tGukOrz4/8+GIZzBk8GXwY7BBkw7MrgzuDIoANl+DC5AVgSDLYMSgyEQg1T4AeV9gaJ2DCUMmQx5DJVAMX0kURugHk+G" +
        "IAZnBn+GUKB4CFDMCKwGU9yGwQ0o5gPUhyxqDFaNTcYGSPoDsSNQxokhEshyZQgG6zAA2mEE1YldjQ2DB1AsCOgKH7DPvFFkDcA68amwAbokCMh2BIp4Am3wA9MwP3sA" +
        "2e5AMgBsQgjYxAogNgSa5sJgAVRlCA0FTJU2QPv8gXGAqtcZ7CcDBkugK0wZTMB60dWBxPC5ygcoHgwU8QXKgEIfFKbOA+ADVwZzIMblA1JcqY+UQnGnBxMGM2BasMCb" +
        "GvThqR4A/2ffjtIEAAA=",
    )
    private val part2Gz = Base64.decode(
        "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",
    )
    private val part3Gz = Base64.decode(
        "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" +
        "/WAIjKBeMPlmN+j+p+t/Bym7osdYCgAA",
    )

    private val parts = listOf(part1Gz, part2Gz, part3Gz).map { Gzip.decompress(it, ArchiveLimits.UNBOUNDED) }
    private val crcs = mapOf("a.txt" to 0xc3b144c8L, "sub/b.bin" to 0x7b088e37L, "c.txt" to 0x045401c0L)

    /** Parts by index, as a resolver over `t.swm`, `t2.swm`, `t3.swm` gives them. */
    private class Parts(val parts: List<ByteArray?>) : VolumeResolver {
        override fun volume(index: Int): RandomAccessSource? = parts.getOrNull(index)?.let { ByteArrayRandomAccessSource(it) }
        override fun name(index: Int): String = if (index == 0) "t.swm" else "t${index + 1}.swm"
    }

    private fun open(parts: List<ByteArray?>, limits: ArchiveLimits = ArchiveLimits.DEFAULT): WimReader =
        ArchiveKodec.open(ByteArrayRandomAccessSource(parts[0]!!), ArchiveOpenOptions {
            volumes = Parts(parts)
            this.limits = limits
        }) as WimReader

    @Feature("wim", "split")
    @Test
    fun readsASplitWimFromItsFirstPart() {
        assertEquals(ArchiveFormat.WIM, ArchiveKodec.sniff(parts[0]))
        open(parts).use { wim ->
            val entries = wim.entries().associateBy { it.name }
            assertEquals(setOf("a.txt", "sub/", "sub/b.bin", "c.txt"), entries.keys)
            for ((name, crc) in crcs) {
                val entry = entries.getValue(name)
                assertEquals(1714979290L, entry.lastModifiedEpochSeconds, name)
                assertEquals(crc, Crc32.of(wim.read(entry)), name)
                val streamed = Crc32()
                assertEquals(entry.size, wim.read(entry, ByteSink { b, o, n -> streamed.update(b, o, n) }, ArchiveLimits.DEFAULT))
                assertEquals(crc, streamed.value(), "$name to a sink")
            }
            assertEquals(CodecId("lzx"), entries.getValue("a.txt").codec)
            val got = HashMap<String, Long>()
            wim.readEach(entries.values.filter { !it.isDirectory }.reversed()) { e -> Crc32().let { c -> ByteSink { b, o, n -> c.update(b, o, n); got[e.name] = c.value() } } }
            assertEquals(crcs, got)
        }
    }

    @Test
    fun partsMustBeThere() {
        // Without a resolver the first part cannot list files whose data is in the others.
        val alone = assertFailsWith<ArchiveUnsupportedException> { WimReader(ByteArrayRandomAccessSource(parts[0])).use { it.entries() } }
        assertTrue("VolumeResolver" in alone.message.orEmpty(), alone.message)
        // A later part is not a place to start.
        val later = assertFailsWith<ArchiveUnsupportedException> {
            (ArchiveKodec.open(ByteArrayRandomAccessSource(parts[1]), ArchiveOpenOptions { volumes = Parts(parts) })).use { it.entries() }
        }
        assertTrue("part 2 of 3" in later.message.orEmpty(), later.message)
        // A missing part is named.
        val missing = assertFailsWith<ArchiveFormatException> { open(listOf(parts[0], parts[1], null)).use { it.entries() } }
        assertTrue("t3.swm" in missing.message.orEmpty(), missing.message)
        // Parts in the wrong order, or from another split, are refused.
        assertFailsWith<ArchiveFormatException> { open(listOf(parts[0], parts[2], parts[1])).use { it.entries() } }
        val stranger = parts[1].copyOf().also { it[30] = (it[30].toInt() xor 1).toByte() }
        val error = assertFailsWith<ArchiveFormatException> { open(listOf(parts[0], stranger, parts[2])).use { it.entries() } }
        assertTrue("GUID" in error.message.orEmpty() && "t2.swm" in error.message.orEmpty(), error.message)
        // More parts than the limit allows.
        assertFailsWith<DecompressionBombException> { open(parts, ArchiveLimits { maxSegments = 2 }).use { it.entries() } }
    }

    @Test
    fun damagedPartsFailCleanly() {
        val random = Random(31)
        repeat(2000) {
            val damaged = parts.map { it.copyOf() }.toMutableList()
            repeat(1 + random.nextInt(3)) {
                val part = damaged[random.nextInt(3)]
                val at = if (random.nextBoolean()) random.nextInt(minOf(part.size, 256)) else random.nextInt(part.size)
                part[at] = random.nextInt(256).toByte()
            }
            try {
                open(damaged).use { wim -> for (e in wim.entries()) if (!e.isDirectory) wim.read(e) }
            } catch (_: ArchiveException) {
            }
        }
    }

    @Test
    fun aListingCanBeRetriedAndClosesWhatItOpened() {
        var open = 0
        var ready = false
        val resolver = object : VolumeResolver {
            override fun volume(index: Int): RandomAccessSource? {
                if (index == 2 && !ready) return null
                open++
                val bytes = ByteArrayRandomAccessSource(parts[index])
                return object : RandomAccessSource by bytes {
                    override fun close() { open-- }
                }
            }
        }
        val wim = WimReader(ByteArrayRandomAccessSource(parts[0]), ArchiveOpenOptions { volumes = resolver })
        repeat(3) { assertFailsWith<ArchiveFormatException> { wim.entries() } }
        assertTrue(open <= 1, "$open parts are open")
        ready = true
        for ((name, crc) in crcs) assertEquals(crc, Crc32.of(wim.read(wim.entries().single { it.name == name })), name)
        wim.close()
        assertEquals(0, open)
    }
}
