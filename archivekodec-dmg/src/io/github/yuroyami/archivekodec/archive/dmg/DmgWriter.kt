package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.codec.lzfse.LzfseCodecs
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * Apple disk image (UDIF `.dmg`) writer, laid out as `hdiutil create` writes a compressed
 * image: the disk's sectors cut into chunks of [Options.chunkSize], each compressed with
 * [Options.compression] (zlib, as `UDZO`, by default; bzip2 as `UDBZ`, LZFSE as `ULFO`, or none
 * as `UDRO`; not LZMA, whose `ULMO` stream no reference describes), stored raw when that does not shrink it and as zero fill when it is
 * all zeros; one `mish` block per partition with its CRC-32 in the XML property list's `blkx`
 * array; and the `koly` trailer with the data fork's and the master CRC-32. [DmgReader],
 * `dmg2img` and 7-Zip read the images.
 *
 * [writeVolume] puts an [HfsWriter] volume on the disk: in a GUID partition table (the
 * default, a protective MBR, the primary GPT, the volume from sector 40 and the backup GPT, as
 * `hdiutil`'s `GPTSPUD` layout), or alone ([Layout.NONE]). [writeImage] wraps raw bytes, such
 * as a disk or volume image, as one partition. Both stream: one chunk is held at a time, so
 * memory is a chunk and its encoding. No clock is read, and the GUIDs and the image's segment
 * ID are derived from the content, so the same input gives the same bytes.
 */
public object DmgWriter {
    /** How the disk holds the volume. */
    public enum class Layout {
        /** A GUID partition table with the volume as its one partition: `hdiutil`'s default. */
        GPT,

        /** The volume alone, with no partition map. */
        NONE,
    }

    /** The writer's settings. */
    public class Options private constructor(builder: Builder) {
        /** The chunks' compression: [CodecId.ZLIB] (the default), [CodecId.BZIP2], [Lzfse.ID] or [CodecId.STORE]. */
        public val compression: CodecId = builder.compression

        /** The compression level, or null for the codec's default (LZFSE has none). */
        public val level: Int? = builder.level

        /** The bytes in a chunk: a multiple of 512 from 512 B to 16 MiB; 1 MiB by default, as `hdiutil`. */
        public val chunkSize: Int = builder.chunkSize

        /** The partition layout of [writeVolume]. */
        public val layout: Layout = builder.layout

        init {
            require(compression in COMPRESSIONS) { "DMG: compression is zlib, bzip2, LZFSE or STORE, not $compression" }
            require(chunkSize in 512..(16 shl 20) && chunkSize % 512 == 0) { "DMG: the chunk size is a multiple of 512 from 512 to 16 MiB, not $chunkSize" }
            require(level == null || compression != Lzfse.ID && compression != CodecId.STORE) { "DMG: $compression takes no level" }
        }

        /** Mutable settings for [Options]. */
        public class Builder public constructor() {
            /** See [Options.compression]. */
            public var compression: CodecId = CodecId.ZLIB

            /** See [Options.level]. */
            public var level: Int? = null

            /** See [Options.chunkSize]. */
            public var chunkSize: Int = 1 shl 20

            /** See [Options.layout]. */
            public var layout: Layout = Layout.GPT

            internal constructor(options: Options) : this() {
                compression = options.compression
                level = options.level
                chunkSize = options.chunkSize
                layout = options.layout
            }

            /**
             * The settings as [Options].
             * @throws IllegalArgumentException for a compression, level or chunk size DMG does not take.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Options = Options(this)
        }

        /**
         * A copy with [configure] applied.
         * @throws IllegalArgumentException as [Builder.build] throws it.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): Options = Builder(this).apply(configure).build()

        override fun toString(): String = "DmgWriter.Options(compression=${compression.name}, level=$level, chunkSize=$chunkSize, layout=$layout)"

        /** The defaults, and a factory with a builder action. */
        public companion object {
            /** zlib chunks of 1 MiB in a GUID partition table, as `hdiutil create -format UDZO`. */
            @JvmField public val DEFAULT: Options = Builder().build()

            /**
             * Configure settings, for example `DmgWriter.Options { compression = CodecId.BZIP2 }`.
             * @throws IllegalArgumentException as [Builder.build] throws it.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(configure: Builder.() -> Unit): Options = Builder().apply(configure).build()
        }
    }

    /**
     * Write [entries] as an HFS+ volume ([HfsWriter], with [hfsOptions]) in a disk image, and
     * return its bytes.
     * @throws ArchiveFormatException as [HfsWriter.writeEntries] throws it.
     * @throws ArchiveSizeException for an image above 2 GiB, which a ByteArray cannot hold.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeVolume(
        entries: List<EntrySpec>, hfsOptions: HfsWriter.Options = HfsWriter.Options.DEFAULT,
        dmgOptions: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): ByteArray = collect { writeVolume(entries, it, hfsOptions, dmgOptions, options) }

    /**
     * Write [entries] as an HFS+ volume in a disk image to [sink], and return the image's size.
     * @throws ArchiveFormatException as [HfsWriter.writeEntries] throws it.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeVolume(
        entries: List<EntrySpec>, sink: ByteSink, hfsOptions: HfsWriter.Options = HfsWriter.Options.DEFAULT,
        dmgOptions: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): Long {
        val (size, write) = HfsWriter.volume(entries, hfsOptions, options)
        val type = if (hfsOptions.caseSensitive) "Apple_HFSX" else "Apple_HFS"
        val image = Image(sink, dmgOptions, options)
        val sectors = size / SECTOR
        if (dmgOptions.layout == Layout.NONE) {
            image.partition("disk image ($type : 0)", sectors, zero = TYPE_ZERO) { write(it) }
        } else {
            val seed = Crc32().apply { update(hfsOptions.volumeName.encodeToByteArray()); update(longBytes(size)); update(longBytes(entries.size.toLong())) }.value()
            val gpt = Gpt(sectors, seed)
            var n = 0
            image.partition("Protective Master Boot Record (MBR : ${n++})", 1, TYPE_ZERO) { it.write(gpt.mbr, 0, gpt.mbr.size) }
            image.partition("GPT Header (Primary GPT Header : ${n++})", 1, TYPE_ZERO) { it.write(gpt.primaryHeader, 0, 512) }
            image.partition("GPT Partition Data (Primary GPT Table : ${n++})", 32, TYPE_ZERO) { it.write(gpt.table, 0, gpt.table.size) }
            image.partition("(Apple_Free : ${n++})", Gpt.FIRST - 34, TYPE_IGNORE) { zeros(it, (Gpt.FIRST - 34) * SECTOR) }
            image.partition("disk image ($type : ${n++})", sectors, TYPE_ZERO) { write(it) }
            image.partition("GPT Partition Data (Backup GPT Table : ${n++})", 32, TYPE_ZERO) { it.write(gpt.table, 0, gpt.table.size) }
            image.partition("GPT Header (Backup GPT Header : ${n++})", 1, TYPE_ZERO) { it.write(gpt.backupHeader, 0, 512) }
        }
        return image.finish()
    }

    /**
     * Wrap [data] as a disk image of one partition named [partitionName] (such as a raw disk or
     * volume image; its last sector padded with zeros), and return the image's bytes.
     * @throws ArchiveSizeException for an image above 2 GiB, which a ByteArray cannot hold.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeImage(data: ByteArray, dmgOptions: Options = Options.DEFAULT, partitionName: String = "disk image"): ByteArray =
        collect { writeImage(ByteSource.of(data), data.size.toLong(), it, dmgOptions, partitionName) }

    /**
     * Wrap the [size] bytes of [source] as a disk image of one partition named [partitionName],
     * written to [sink]; return the image's size.
     * @throws ArchiveFormatException when [source] ends before [size] bytes or runs past them.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeImage(source: ByteSource, size: Long, sink: ByteSink, dmgOptions: Options = Options.DEFAULT, partitionName: String = "disk image"): Long {
        require(size >= 0) { "DMG: negative size $size" }
        val image = Image(sink, dmgOptions, ArchiveWriteOptions.DEFAULT)
        val sectors = (size + SECTOR - 1) / SECTOR
        image.partition(partitionName, sectors, TYPE_ZERO) { out ->
            val piece = ByteArray(64 * 1024)
            var left = size
            while (left > 0) {
                val want = minOf(left, piece.size.toLong()).toInt()
                val n = source.read(piece, 0, want)
                if (n < 0) throw ArchiveFormatException("DMG: the image ended after ${size - left} of $size bytes")
                FailStop.checkRead(n, want, "DMG", partitionName)
                out.write(piece, 0, n)
                left -= n
            }
            if (source.read(ByteArray(1), 0, 1) >= 0) throw ArchiveFormatException("DMG: the image has more than its $size bytes")
            zeros(out, sectors * SECTOR - size)
        }
        return image.finish()
    }

    private fun collect(write: (ByteSink) -> Long): ByteArray {
        val out = ByteArrayBuilder(1 shl 16)
        var total = 0L
        write { b, o, n ->
            total += n
            if (total > Int.MAX_VALUE - 8) throw ArchiveSizeException("DMG: an image above 2 GiB does not fit a ByteArray")
            out.append(b, o, n)
        }
        return out.takeByteArray()
    }

    private val ZEROS = ByteArray(64 * 1024)

    private fun zeros(sink: ByteSink, count: Long) {
        var left = count
        while (left > 0) {
            val n = minOf(left, ZEROS.size.toLong()).toInt()
            sink.write(ZEROS, 0, n)
            left -= n
        }
    }

    // ---- The image ----

    private class Block(val name: String, val firstSector: Long, val sectors: Long, val crc: Long, val chunks: List<LongArray>)

    /** The data fork as it is written, chunk by chunk, then the property list and the trailer. */
    private class Image(val sink: ByteSink, val options: Options, val write: ArchiveWriteOptions) {
        val blocks = ArrayList<Block>()
        var fork = 0L
        val forkCrc = Crc32()
        var sector = 0L
        val chunk = ByteArray(options.chunkSize)
        val encoder: Encoder? = if (options.compression == CodecId.STORE) null else write.codecs?.encoder(options.compression) ?: when (options.compression) {
            CodecId.ZLIB -> FlateCodecs.ZLIB
            CodecId.BZIP2 -> Bzip2Codecs.BZIP2
            else -> LzfseCodecs.LZFSE
        }
        val type = when (options.compression) {
            CodecId.ZLIB -> TYPE_ZLIB
            CodecId.BZIP2 -> TYPE_BZIP2
            CodecId.STORE -> TYPE_RAW
            else -> TYPE_LZFSE
        }

        private fun emit(bytes: ByteArray, length: Int) {
            sink.write(bytes, 0, length)
            forkCrc.update(bytes, 0, length)
            fork += length
        }

        /** A partition of [sectors] sectors, whose bytes [fill] writes; [zero] is the chunk type for zeros. */
        fun partition(name: String, sectors: Long, zero: Long, fill: (ByteSink) -> Unit) {
            val chunks = ArrayList<LongArray>()
            val crc = Crc32()
            var used = 0
            var at = 0L // sectors of this partition already chunked
            fun flush() {
                if (used == 0) return
                crc.update(chunk, 0, used)
                val count = used / SECTOR
                if (chunk.all(used)) {
                    chunks += longArrayOf(zero, at, count, fork, 0)
                } else {
                    val packed = encoder?.let { e ->
                        val data = chunk.copyOf(used)
                        if (options.level != null) e.compress(data, LevelOptions(options.level)) else e.compress(data)
                    }
                    if (packed != null && packed.size < used) {
                        chunks += longArrayOf(type, at, count, fork, packed.size.toLong())
                        emit(packed, packed.size)
                    } else {
                        chunks += longArrayOf(TYPE_RAW, at, count, fork, used.toLong())
                        emit(chunk, used)
                    }
                }
                at += count
                used = 0
            }
            var total = 0L
            fill { b, o, n ->
                total += n
                if (total > sectors * SECTOR) throw ArchiveFormatException("DMG: partition '$name' has more than its ${sectors * SECTOR} bytes")
                var off = o
                var left = n
                while (left > 0) {
                    val k = minOf(left, chunk.size - used)
                    b.copyInto(chunk, used, off, off + k)
                    used += k
                    off += k
                    left -= k
                    if (used == chunk.size) flush()
                }
            }
            if (total != sectors * SECTOR) throw ArchiveFormatException("DMG: partition '$name' has $total of its ${sectors * SECTOR} bytes")
            flush()
            chunks += longArrayOf(TYPE_END, sectors, 0, fork, 0)
            blocks += Block(name, sector, sectors, crc.value(), chunks)
            sector += sectors
        }

        private fun ByteArray.all(length: Int): Boolean {
            for (i in 0 until length) if (this[i].toInt() != 0) return false
            return true
        }

        fun finish(): Long {
            val dataFork = fork
            val dataCrc = forkCrc.value()
            val plist = plist()
            sink.write(plist, 0, plist.size)
            val koly = ByteArray(512)
            "koly".encodeToByteArray().copyInto(koly)
            be32(koly, 4, 4)
            be32(koly, 8, 512)
            be32(koly, 12, 1) // flattened
            be64(koly, 32, dataFork)
            be32(koly, 56, 1)
            be32(koly, 60, 1)
            // The segment ID, a UUID made from the content (version 4 and variant bits set).
            val id = Crc32().apply { update(longBytes(dataCrc)); update(longBytes(dataFork)) }.value()
            for (i in 0 until 4) be32(koly, 64 + 4 * i, Crc32().apply { update(longBytes(id + i)); update(plist) }.value())
            koly[70] = ((koly[70].toInt() and 0x0F) or 0x40).toByte()
            koly[72] = ((koly[72].toInt() and 0x3F) or 0x80).toByte()
            be32(koly, 80, 2)
            be32(koly, 84, 32)
            be32(koly, 88, dataCrc)
            be64(koly, 216, dataFork)
            be64(koly, 224, plist.size.toLong())
            val master = Crc32()
            for (b in blocks) master.update(ByteArray(4).also { be32(it, 0, b.crc) })
            be32(koly, 352, 2)
            be32(koly, 356, 32)
            be32(koly, 360, master.value())
            be32(koly, 488, 1)
            be64(koly, 492, sector)
            sink.write(koly, 0, 512)
            return dataFork + plist.size + 512
        }

        @OptIn(ExperimentalEncodingApi::class)
        private fun plist(): ByteArray {
            val xml = StringBuilder()
            xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            xml.append("<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n")
            xml.append("<plist version=\"1.0\">\n<dict>\n\t<key>resource-fork</key>\n\t<dict>\n\t\t<key>blkx</key>\n\t\t<array>\n")
            for ((i, b) in blocks.withIndex()) {
                val name = b.name.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                val mish = ByteArray(204 + 40 * b.chunks.size)
                "mish".encodeToByteArray().copyInto(mish)
                be32(mish, 4, 1)
                be64(mish, 8, b.firstSector)
                be64(mish, 16, b.sectors)
                be32(mish, 32, options.chunkSize / SECTOR + 8L) // buffers needed: a chunk's sectors and 8
                be32(mish, 36, (i - 1).toLong() and 0xFFFFFFFFL)
                be32(mish, 64, 2)
                be32(mish, 68, 32)
                be32(mish, 72, b.crc)
                be32(mish, 200, b.chunks.size.toLong())
                for ((k, c) in b.chunks.withIndex()) {
                    val at = 204 + 40 * k
                    be32(mish, at, c[0])
                    be64(mish, at + 8, c[1])
                    be64(mish, at + 16, c[2])
                    be64(mish, at + 24, c[3])
                    be64(mish, at + 32, c[4])
                }
                xml.append("\t\t\t<dict>\n\t\t\t\t<key>Attributes</key>\n\t\t\t\t<string>0x0050</string>\n")
                xml.append("\t\t\t\t<key>CFName</key>\n\t\t\t\t<string>$name</string>\n")
                xml.append("\t\t\t\t<key>Data</key>\n\t\t\t\t<data>\n")
                for (line in Base64.encode(mish).chunked(52)) xml.append("\t\t\t\t").append(line).append('\n')
                xml.append("\t\t\t\t</data>\n\t\t\t\t<key>ID</key>\n\t\t\t\t<string>${i - 1}</string>\n")
                xml.append("\t\t\t\t<key>Name</key>\n\t\t\t\t<string>$name</string>\n\t\t\t</dict>\n")
            }
            xml.append("\t\t</array>\n\t</dict>\n</dict>\n</plist>\n")
            return xml.toString().encodeToByteArray()
        }
    }

    // ---- The GUID partition table ----

    /** A disk of the volume's [sectors] from sector [FIRST], with the protective MBR and both GPTs. */
    private class Gpt(sectors: Long, seed: Long) {
        val total = FIRST + sectors + 33
        val table = ByteArray(128 * 128)
        val mbr = ByteArray(512)
        val primaryHeader: ByteArray
        val backupHeader: ByteArray

        init {
            // The one entry: Apple HFS+, from FIRST to the volume's last sector.
            HFS_TYPE.copyInto(table, 0)
            guid(seed, 1).copyInto(table, 16)
            le64(table, 32, FIRST)
            le64(table, 40, FIRST + sectors - 1)
            val name = "disk image"
            for ((i, c) in name.withIndex()) { table[56 + 2 * i] = c.code.toByte(); table[57 + 2 * i] = (c.code shr 8).toByte() }
            val tableCrc = Crc32.of(table)
            val disk = guid(seed, 0)
            primaryHeader = header(1, total - 1, 2, disk, tableCrc)
            backupHeader = header(total - 1, 1, total - 33, disk, tableCrc)
            // The protective MBR: one partition of type 0xEE over the disk.
            mbr[446 + 1] = 0; mbr[446 + 2] = 2; mbr[446 + 3] = 0
            mbr[446 + 4] = 0xEE.toByte()
            mbr[446 + 5] = 0xFF.toByte(); mbr[446 + 6] = 0xFF.toByte(); mbr[446 + 7] = 0xFF.toByte()
            le32(mbr, 446 + 8, 1)
            le32(mbr, 446 + 12, minOf(total - 1, 0xFFFFFFFFL))
            mbr[510] = 0x55
            mbr[511] = 0xAA.toByte()
        }

        private fun header(current: Long, backup: Long, entries: Long, disk: ByteArray, tableCrc: Long): ByteArray {
            val h = ByteArray(512)
            "EFI PART".encodeToByteArray().copyInto(h)
            le32(h, 8, 0x00010000)
            le32(h, 12, 92)
            le64(h, 24, current)
            le64(h, 32, backup)
            le64(h, 40, 34)
            le64(h, 48, total - 34)
            disk.copyInto(h, 56)
            le64(h, 72, entries)
            le32(h, 80, 128)
            le32(h, 84, 128)
            le32(h, 88, tableCrc)
            le32(h, 16, Crc32().apply { update(h, 0, 92) }.value())
            return h
        }

        /** A version 4 GUID made from [seed] and [n]. */
        private fun guid(seed: Long, n: Int): ByteArray {
            val g = ByteArray(16)
            for (i in 0 until 4) le32(g, 4 * i, Crc32().apply { update(longBytes(seed)); update(longBytes(n * 4L + i)) }.value())
            g[7] = ((g[7].toInt() and 0x0F) or 0x40).toByte()
            g[8] = ((g[8].toInt() and 0x3F) or 0x80).toByte()
            return g
        }

        companion object {
            /** The volume's first sector, as `hdiutil` aligns it. */
            const val FIRST = 40L

            /** 48465300-0000-11AA-AA11-00306543ECAC, in GPT's mixed-endian order. */
            val HFS_TYPE = byteArrayOf(0x00, 0x53, 0x46, 0x48, 0x00, 0x00, 0xAA.toByte(), 0x11, 0xAA.toByte(), 0x11, 0x00, 0x30, 0x65, 0x43, 0xEC.toByte(), 0xAC.toByte())
        }
    }

    // ---- Numbers ----

    private fun longBytes(v: Long): ByteArray = ByteArray(8).also { be64(it, 0, v) }

    private fun be32(out: ByteArray, at: Int, v: Long) {
        out[at] = (v ushr 24).toByte(); out[at + 1] = (v ushr 16).toByte(); out[at + 2] = (v ushr 8).toByte(); out[at + 3] = v.toByte()
    }

    private fun be64(out: ByteArray, at: Int, v: Long) { be32(out, at, v ushr 32); be32(out, at + 4, v) }

    private fun le32(out: ByteArray, at: Int, v: Long) {
        out[at] = v.toByte(); out[at + 1] = (v ushr 8).toByte(); out[at + 2] = (v ushr 16).toByte(); out[at + 3] = (v ushr 24).toByte()
    }

    private fun le64(out: ByteArray, at: Int, v: Long) { le32(out, at, v); le32(out, at + 4, v ushr 32) }

    private const val SECTOR = 512L
    private const val TYPE_ZERO = 0L
    private const val TYPE_RAW = 1L
    private const val TYPE_IGNORE = 2L
    private const val TYPE_ZLIB = 0x80000005L
    private const val TYPE_BZIP2 = 0x80000006L
    private const val TYPE_LZFSE = 0x80000007L
    private const val TYPE_END = 0xFFFFFFFFL
    private val COMPRESSIONS = setOf(CodecId.ZLIB, CodecId.BZIP2, Lzfse.ID, CodecId.STORE)
}
