package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.open
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import io.github.yuroyami.archivekodec.Magic
import io.github.yuroyami.archivekodec.Support
import io.github.yuroyami.archivekodec.archive.dmg.DmgReader
import io.github.yuroyami.archivekodec.archive.dmg.HfsReader
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.DecompressionBombException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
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
 * Apple disk images and HFS+ volumes. [HfsImageWriter] writes [HfsSample]'s volume (`fsck.hfsplus -n`
 * accepts them and `7z x` extracts the same files, but for hard links, which 7-Zip leaves
 * empty, and LZFSE `decmpfs` files, which it does not read), [UdifWriter] the images around them
 * (`7z x` and `dmg2img` read them) and [AppleTestCodecs] the ADC, LZVN and LZFSE data. MKFS_J is
 * an empty 4 MiB volume that hfsprogs 540.1's `mkfs.hfsplus -J` wrote, xz-compressed.
 */
@OptIn(ExperimentalEncodingApi::class)
class DmgReaderTest {
    private val MKFS_J = Codecs.XZ.decompress(Base64.decode(MKFS_J_XZ), ArchiveLimits.UNBOUNDED)

    private val hello = HfsSample.hello
    private val expected = HfsSample.expected
    private fun sampleVolume(hfsx: Boolean = false, wrapper: Boolean = false, blockSize: Int = 4096) = HfsSample.volume(hfsx, wrapper, blockSize)

    private fun image(volume: ByteArray, encode: (Int, ByteArray) -> Pair<Long, ByteArray>?): ByteArray {
        val writer = UdifWriter(encode = encode)
        writer.partition("Protective Master Boot Record (MBR : 0)", ByteArray(512).also { it[510] = 0x55; it[511] = 0xAA.toByte(); it[0x1C2] = 0xAF.toByte() })
        writer.partition("disk image (Apple_HFS : 1)", volume)
        writer.partition("(Apple_Free : 2)", ByteArray(512 * 10))
        return writer.build()
    }

    private fun read(reader: ArchiveReader, entry: ArchiveEntry): ByteArray {
        val whole = reader.read(entry)
        val out = ByteArrayBuilder(64)
        assertEquals(whole.size.toLong(), reader.read(entry, { b, o, n -> out.append(b, o, n) }, reader.limits))
        assertContentEquals(whole, out.takeByteArray(), "streamed ${entry.name}")
        return whole
    }

    private fun readAll(reader: ArchiveReader): Map<String, ByteArray> {
        val each = HashMap<String, ByteArrayBuilder>()
        reader.readEach(reader.entries().filter { !it.isDirectory }, object : EntrySinks {
            override fun open(entry: ArchiveEntry): ByteSink = ByteArrayBuilder(64).let { b -> each[entry.name] = b; ByteSink { x, o, n -> b.append(x, o, n) } }
        })
        return each.mapValues { it.value.takeByteArray() }
    }

    /** The checks every reading of [sampleVolume] passes. */
    private fun checkSample(reader: ArchiveReader, what: String) {
        val entries = reader.entries().associateBy { it.name }
        assertEquals(expected.keys + setOf("dir/", "dir/sub/"), entries.keys, what)
        for ((name, data) in expected) assertContentEquals(data, read(reader, entries.getValue(name)), "$what $name")
        val all = readAll(reader)
        for ((name, data) in expected) assertContentEquals(data, all[name], "$what readEach $name")

        val words = entries.getValue("dir/words.txt")
        assertEquals(0x81A4, words.unixMode)
        assertEquals(1_577_934_245L, words.lastModifiedEpochSeconds)
        assertEquals(501L, words.uid)
        assertEquals(20L, words.gid)
        assertEquals(CodecId.STORE, words.codec)
        assertTrue(entries.getValue("dir/sub/").isDirectory)
        val link = entries.getValue("link")
        assertTrue(link.isSymbolicLink)
        assertEquals("dir/words.txt", link.linkTarget)
        val fork = entries.getValue("dir/sub/with rsrc:rsrc")
        assertEquals("dir/sub/with rsrc", fork.streamOf)
        assertNull(entries.getValue("dir/sub/with rsrc").streamOf)
        val attrs = entries.getValue("dir/sub/attrs").xattrs
        assertContentEquals("a note".encodeToByteArray(), attrs["user.note"])
        assertContentEquals(ByteArray(32) { it.toByte() }, attrs["com.apple.FinderInfo"])
        assertEquals(CodecId("zlib"), entries.getValue("zlib-rsrc").codec)
        assertEquals(CodecId("lzvn"), entries.getValue("lzvn-rsrc").codec)
        assertEquals(CodecId("lzfse"), entries.getValue("lzfse-inline").codec)
        // The decmpfs attribute is how the data is stored, not an attribute of the file.
        assertTrue("com.apple.decmpfs" !in entries.getValue("zlib-rsrc").xattrs)
    }

    @Feature("hfs", "catalog")
    @Feature("hfs", "extents")
    @Feature("hfs", "links")
    @Feature("hfs", "resource-forks")
    @Feature("hfs", "xattrs")
    @Feature("hfs", "decmpfs")
    @Feature("hfs", "hfsx-wrapper")
    @Test
    fun hfsVolumesReadEveryFile() {
        for ((what, volume) in listOf(
            "HFS+" to sampleVolume(),
            "HFSX" to sampleVolume(hfsx = true),
            "HFS wrapper" to sampleVolume(wrapper = true),
            "512 B blocks" to sampleVolume(blockSize = 512),
        )) {
            HfsReader(ByteArrayRandomAccessSource(volume)).use { checkSample(it, what) }
        }
    }

    @Feature("hfs", "catalog")
    @Test
    fun mkfsVolumeListsNoFiles() {
        // The journal files and the private folders of a journaled volume are not listed.
        HfsReader(ByteArrayRandomAccessSource(MKFS_J)).use { assertEquals(emptyList(), it.entries()) }
        assertEquals(ArchiveFormat.HFS, Magic.sniff(MKFS_J))
    }

    @Feature("dmg", "chunks")
    @Feature("dmg", "hfs")
    @Test
    fun everyChunkTypeReadsTheSameVolume() {
        val volume = sampleVolume()
        val encoders: List<Pair<String, (Int, ByteArray) -> Pair<Long, ByteArray>?>> = listOf(
            "raw" to { _, _ -> null },
            "zlib" to { _, data -> ZLIB to Codecs.ZLIB.compress(data) },
            "bzip2" to { _, data -> BZIP2 to Codecs.BZIP2.compress(data, FAST) },
            "xz" to { _, data -> LZMA to Codecs.XZ.compress(data, FAST) },
            "lzma" to { _, data -> LZMA to Codecs.LZMA.compress(data, FAST) },
            "adc" to { _, data -> ADC to AppleTestCodecs.adc(data) },
            "lzfse" to { _, data -> LZFSE to AppleTestCodecs.lzfseRaw(data) },
            "mixed" to { i, data ->
                when (i % 4) {
                    0 -> ZLIB to Codecs.ZLIB.compress(data)
                    1 -> ADC to AppleTestCodecs.adc(data)
                    2 -> null
                    else -> BZIP2 to Codecs.BZIP2.compress(data, FAST)
                }
            },
        )
        for ((what, encode) in encoders) {
            DmgReader(ByteArrayRandomAccessSource(image(volume, encode))).use { checkSample(it, what) }
        }
    }

    @Feature("dmg", "partitions")
    @Feature("dmg", "chunks")
    @Test
    fun imagesWithoutHfsListTheirPartitions() {
        val fat = Random(3).nextBytes(512 * 5000)
        // ADC with both match forms: "abcd", a short match of 8 from 4 back, then long ones.
        val adc = byteArrayOf(0x83.toByte(), 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 'd'.code.toByte(), 0x14, 0x03) +
            ByteArray(7 * 3) { if (it % 3 == 0) 0x7F else if (it % 3 == 1) 0 else 3 } + byteArrayOf(0x5B, 0, 3)
        val writer = UdifWriter(chunkSectors = 2048) { i, data -> if (data.size == 512 && data[0] == 'a'.code.toByte()) ADC to adc else if (i % 2 == 0) ZLIB to Codecs.ZLIB.compress(data) else null }
        writer.partition("Driver Descriptor Map (DDM : 0)", ByteArray(512))
        writer.partition("Apple (Apple_partition_map : 1)", "abcd".repeat(128).encodeToByteArray())
        writer.partition("EFI System Partition (C12A7328-F81F-11D2-BA4B-00A0C93EC93B : 2)", fat)
        val bytes = writer.build()
        DmgReader(ByteArrayRandomAccessSource(bytes)).use { dmg ->
            val entries = dmg.entries()
            assertEquals(
                listOf("0.Driver Descriptor Map (DDM : 0).bin", "1.Apple (Apple_partition_map : 1).bin", "2.EFI System Partition (C12A7328-F81F-11D2-BA4B-00A0C93EC93B : 2).bin"),
                entries.map { it.name }.map { it.substringBeforeLast('.') + ".bin" },
            )
            assertContentEquals(ByteArray(512), read(dmg, entries[0]))
            assertContentEquals("abcd".repeat(128).encodeToByteArray(), read(dmg, entries[1]))
            assertEquals(CodecId("adc"), entries[1].codec)
            assertContentEquals(fat, read(dmg, entries[2]))
            assertEquals(Crc32.of(fat), entries[2].crc32)
        }
        // A partition whose CRC-32 does not match its data fails a whole read (a raw chunk changed here).
        val partitionData = bytes.copyOf()
        val raw = (0 until partitionData.size - 512).first { i -> fat.copyOfRange(512 * 10, 512 * 10 + 32).contentEquals(partitionData.copyOfRange(i, i + 32)) }
        partitionData[raw + 7] = (partitionData[raw + 7] + 1).toByte()
        DmgReader(ByteArrayRandomAccessSource(partitionData)).use { dmg ->
            assertFailsWith<ArchiveFormatException> { dmg.read(dmg.entries()[2]) }
        }
    }

    @Feature("dmg", "partitions")
    @Test
    fun apfsPartitionsAreOnlyListedAsImages() {
        val apfs = ByteArray(512 * 8).also { "NXSB".encodeToByteArray().copyInto(it, 32) }
        val writer = UdifWriter { _, data -> ZLIB to Codecs.ZLIB.compress(data) }
        writer.partition("disk image (Apple_APFS : 1)", apfs)
        DmgReader(ByteArrayRandomAccessSource(writer.build())).use { dmg ->
            val entry = dmg.entries().single()
            assertEquals("0.disk image (Apple_APFS : 1).apfs", entry.name)
            assertContentEquals(apfs, dmg.read(entry))
        }
    }

    @Feature("dmg", "legacy", Support.Refused)
    @Test
    fun imagesWithoutAPropertyListAreRefused() {
        val image = image(sampleVolume()) { _, data -> ZLIB to Codecs.ZLIB.compress(data) }
        // The koly trailer's XML length, zero in images with only a resource fork.
        for (i in 0 until 8) image[image.size - 512 + 224 + i] = 0
        assertFailsWith<ArchiveUnsupportedException> { DmgReader(ByteArrayRandomAccessSource(image)).entries() }
    }

    @Feature("hfs", "decmpfs-other", Support.Refused)
    @Feature("hfs", "hfs-standard", Support.Refused)
    @Test
    fun unknownDecmpfsTypesAndPlainHfsAreRefused() {
        val w = HfsImageWriter()
        w.compressed("dedup", AppleTestCodecs.decmpfs(9, 100, ByteArray(16)), null)
        HfsReader(ByteArrayRandomAccessSource(w.build())).use { hfs ->
            assertFailsWith<ArchiveUnsupportedException> { hfs.read(hfs.entries().single()) }
        }
        // An HFS (Mac OS Standard) volume without an embedded HFS+ one.
        val hfs = ByteArray(4096).also { it[1024] = 'B'.code.toByte(); it[1025] = 'D'.code.toByte() }
        assertFailsWith<ArchiveUnsupportedException> { HfsReader(ByteArrayRandomAccessSource(hfs)).entries() }
    }

    @Feature("sniff", "signatures")
    @Feature("sniff", "hfs-offset")
    @Feature("sniff", "dmg-trailer")
    @Test
    fun sniffsAndOpens() {
        val volume = sampleVolume()
        val dmg = image(volume) { _, data -> ZLIB to Codecs.ZLIB.compress(data) }
        assertEquals(ArchiveFormat.DMG, Magic.sniff(dmg))
        ArchiveKodec.open(dmg).use {
            assertEquals(ArchiveFormat.DMG, it.format)
            assertContentEquals(hello, it.read(it.entries().first { e -> e.name == "hello.txt" }))
        }
        for (bytes in listOf(volume, sampleVolume(wrapper = true))) {
            assertEquals(ArchiveFormat.HFS, Magic.sniff(bytes))
            ArchiveKodec.open(bytes).use {
                assertEquals(ArchiveFormat.HFS, it.format)
                assertContentEquals(hello, it.read(it.entries().first { e -> e.name == "hello.txt" }))
            }
        }
    }

    @Test
    fun anyDamageFailsAsAnArchiveException() {
        val random = Random(47)
        val volume = sampleVolume(blockSize = 512)
        val dmg = image(volume) { i, data -> if (i % 2 == 0) ZLIB to Codecs.ZLIB.compress(data) else ADC to AppleTestCodecs.adc(data) }
        fun hfs(bytes: ByteArray) = HfsReader(ByteArrayRandomAccessSource(bytes)).use { r -> r.entries().forEach { r.read(it) } }
        fun udif(bytes: ByteArray) = DmgReader(ByteArrayRandomAccessSource(bytes)).use { r -> r.entries().forEach { r.read(it) } }
        for (length in listOf(0, 1024, 1500, 4096, volume.size / 2)) assertFailsWith<ArchiveException>("prefix $length") { hfs(volume.copyOf(length)) }
        for (length in listOf(0, 511, 512, dmg.size / 2, dmg.size - 1)) assertFailsWith<ArchiveException>("prefix $length") { udif(dmg.copyOf(length)) }
        // Damage where it matters: the volume's metadata, and the image's property list and trailer.
        val metadata = (1024 until 1536) + (0 until volume.size step 512).filter { block -> volume.copyOfRange(block, block + 14).let { it[8] == (-1).toByte() || it[8] == 1.toByte() || it[8] == 0.toByte() } }.take(200)
        repeat(300) {
            val broken = volume.copyOf()
            repeat(1 + random.nextInt(3)) { val at = metadata[random.nextInt(metadata.size)] + random.nextInt(14); broken[at] = random.nextInt(256).toByte() }
            try { hfs(broken) } catch (_: ArchiveException) { }
        }
        repeat(300) {
            val broken = dmg.copyOf()
            repeat(1 + random.nextInt(3)) { broken[broken.size - 1 - random.nextInt(4000)] = random.nextInt(256).toByte() }
            try { udif(broken) } catch (_: ArchiveException) { }
        }
    }

    @Test
    fun limitsAreChecked() {
        val volume = sampleVolume()
        val dmg = image(volume) { _, data -> ZLIB to Codecs.ZLIB.compress(data) }
        // A 1 MiB chunk is decoded whole, so it must fit the decoder memory.
        assertFailsWith<DecompressionBombException> {
            DmgReader(ByteArrayRandomAccessSource(dmg), ArchiveLimits { maxDecoderMemory = 512L * 1024 }).use { r -> r.entries().forEach { r.read(it) } }
        }
        DmgReader(ByteArrayRandomAccessSource(dmg), ArchiveLimits { maxUncompressedBytes = 150_000 }).use { r ->
            assertFailsWith<DecompressionBombException> { r.read(r.entries().first { it.name == "lzvn-rsrc" }) }
            assertContentEquals(hello, r.read(r.entries().first { it.name == "hello.txt" }))
        }
        assertFailsWith<ArchiveException> { HfsReader(ByteArrayRandomAccessSource(volume), ArchiveLimits { maxEntries = 5 }).entries() }
        // noise.bin's twelve extents go past the extent limit.
        HfsReader(ByteArrayRandomAccessSource(volume), ArchiveLimits { maxSegments = 4 }).use { r ->
            assertFailsWith<ArchiveException> { r.entries().forEach { r.read(it) } }
        }
    }

    private companion object {
        /** Level 1, to keep the encoding quick on every platform. */
        val FAST = LevelOptions(1)
        const val ADC = 0x80000004L
        const val ZLIB = 0x80000005L
        const val BZIP2 = 0x80000006L
        const val LZFSE = 0x80000007L
        const val LZMA = 0x80000008L
        val MKFS_J_XZ =
            "/Td6WFoAAATm1rRGAgAhARwAAAAQz1jM//84At9dAABv/f//o7d/fFiauHsT05phB0UHS0PaiepatjJnl8WgMQrgNwGMrNPIxr39IbhlAyx6MSQzcgM4hv5j" +
            "HMnLFvUxOF3w/pQcc6s1fGWEaN+L82lM1slmibbMMAPEuDGPkxOds+pi8yLWN/+GsJ9HZXZ3HGTPItsQKhKXFQ9LnyPmex77rXLWB3FRR6wYt0kp504mMrSm" +
            "tlnvXxy/SpiXR3vS1CTqREohcMuHxGkkgcK4Va7NBDUGP1bZ5T66F36aejFCMOKzApIomt1YPCL+r9l5aYn1FJmKVSGk0XSyh35xRnEIIwFtE1c0Tx6fvq58" +
            "MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJsyMf8Z+DvqzqJsS/NqxKQ/5TBImpI6t5oIdEwIbzwAQMyi2AEYuhS9aRpAZNsTWh9Ubw7Gvlvf3zI/ATcxyJxpG" +
            "uBGTFV9hrYSPT8mP0E6vJiiUcR89jyThcJ6nI1/sKMuF0ZWYin4qkfIndfcZwAaYTZj92K/VkA/EJVP49ZE2MQWlsPodZjFGjDpWZX5I9NB0VoOcBG7Mvdno" +
            "iq2XLf8u65oduGbc8dPqtBBIrVEB393qQI0wREIoetqer/jzDVNfVcmlso3ttapFe7HC8XjnTyA9uGY3og+NFbWF89ZALaGW2DKScnva2LZpw6F4ZaIbnnWO" +
            "8lEhEhhhKPzWIdkHPkwJ3j3s+YXC+P3FPME9LqPAfzdvu8pByu/hcj3QeZ76cZFqeIaq19R+zzfu+sO3zR7lKEyHrIYrF0auE8GIRkvk36gVwqOHtK1FSrqc" +
            "DypvmvySC7Ppwbttes+vH1Qg21nHeJPInS5vzatRonzVXeuGQhM9Z6BE+DctYN3rcrLkRvZU8Ih1LDDbwlBUkSKXBgNfyXA7FMAyN5ilFQGl6KMJKuyq/1om" +
            "rHIMFpKnvjmPJOFwnqcjX+woy4XRlZiKfiqR8id4AQxeIGJUxsTTK8VeQjHVS5//EAExAOxzU6f9vq58MRqft40xbnCepyNf7CjLhdGVmIp+KpHyJ3X3GcAG" +
            "mE2Y/div1ZAPxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0u" +
            "X6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVT+PWRNjEFpbDub8FwTUcM0ZERqq1gHbrOsScYXFmG6WZSWL7pdqxZ5OVbBQj5" +
            "x9qt/PtSK3TNHlsgQvndUz34KWQJO4DLKmzftTvwxL0uX6oPPktmQpATDv8Qk/hxeFn4C83/lShGD6n8fN77mjAuVsCPhfODgcBlxCVOn9awRLIsx8COgAG1" +
            "AAUAS07j8AAAAAAAMRRcPdeplVsAAb0IgICAAmvLkIyxxGf7AgAAAAAEWVo="
    }
}
