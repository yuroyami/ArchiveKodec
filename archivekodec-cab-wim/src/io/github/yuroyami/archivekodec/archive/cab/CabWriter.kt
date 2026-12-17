package io.github.yuroyami.archivekodec.archive.cab

import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSink
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.cabwim.LzxEncoding
import io.github.yuroyami.archivekodec.codec.deflate.Mszip
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.lzx.LzxEncoder
import io.github.yuroyami.archivekodec.codec.lzx.LzxOptions
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.DosTime
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.text.CharacterCodingException

/**
 * Microsoft Cabinet writer: [EntrySpec]s as files in folders of stored, MSZIP or LZX data, in one
 * cabinet or in a cabinet set split at a size.
 *
 * Consecutive entries with the same method and options share a folder, which is compressed as
 * one stream in 32 KiB data blocks; a folder also ends before an entry that would take it past
 * [Options.folderSize]. Smaller folders cost compression but let a reader reach a file without
 * decoding the files before it. The method is the entry's [EntrySpec.method] ([CodecId.STORE],
 * [CodecId.DEFLATE] for MSZIP, [CodecId.LZX]) or [Options.method]. MSZIP blocks are `CK` and a
 * DEFLATE stream primed with the previous block as its dictionary, as Microsoft's MSZIP writes
 * them, every Huffman code with two symbols or more as Microsoft's decoder needs (options:
 * `DeflateOptions` at levels 0 to 9 without a dictionary, or `LevelOptions`); LZX folders are one
 * LZX stream of 32 KiB frames, the window and level from `LzxOptions` or `LevelOptions`.
 *
 * Names are stored with `\` for `/`, as UTF-8 with the cabinet's UTF-8 attribute when they are not
 * ASCII. Each file keeps its modification time as a DOS date and time (UTC, 2-second precision,
 * clamped to 1980 to 2107; none is 1980-01-01), its read-only, hidden, system and archive
 * attributes ([EntrySpec.windowsAttributes], the archive attribute alone when none), and an
 * execute attribute (0x40) when [EntrySpec.mode] has an execute bit. Directories are left out,
 * since a cabinet has no entries for them. A cabinet drops the mode's other bits, owners, the
 * access, change and creation times, extended attributes and comments; a strict writer refuses
 * those and directories instead. Links, devices and FIFOs are refused.
 *
 * One cabinet streams to a [RandomAccessSink]: the headers' size is known from the entries, so
 * each data block is written in place as it is compressed and the folder records are filled in
 * at the end. Memory is one data block and the method's window (2 MiB at most, for LZX). A set
 * ([writeSet]) holds each cabinet's data in memory until the cabinet is full, since its headers
 * list only the folders that reach it: memory is one [Options.cabinetSize].
 *
 * Output is a function of the entries and options alone (no clock, no random set id).
 * This object has no mutable state.
 */
public object CabWriter {
    /** The most uncompressed bytes a folder holds: 65,535 blocks of 32 KiB. */
    public const val MAX_FOLDER_SIZE: Long = 0x7FFF8000L

    /** The fewest bytes a cabinet of a set may hold. */
    public const val MIN_CABINET_SIZE: Long = 1024L

    /** The most bytes a cabinet of a set may hold, as it is buffered in one array. */
    public const val MAX_CABINET_SIZE: Long = 0x7FFF0000L

    /** The name of each cabinet of a set, which the cabinets before and after it record. */
    public fun interface CabinetNames {
        /** The file name of cabinet [index], 0 for the first. */
        public fun name(index: Int): String
    }

    /** Where each cabinet of a set goes. */
    public fun interface CabinetSinks {
        /**
         * The sink for cabinet [index] (0 for the first), named [name]. The writer writes the
         * whole cabinet, then closes the sink.
         * @throws ArchiveException if the sink cannot be opened.
         */
        @Throws(ArchiveException::class)
        public fun open(index: Int, name: String): RandomAccessSink
    }

    /** Cabinet settings. Instances are immutable. */
    public class Options private constructor(builder: Builder) {
        /** The method of entries without their own: [CodecId.STORE], [CodecId.DEFLATE] (MSZIP) or [CodecId.LZX]. */
        public val method: CodecId = builder.method

        /** The options of [method], or null for its defaults. */
        public val methodOptions: CodecOptions? = builder.methodOptions

        /**
         * A folder ends before an entry that would take it past this many uncompressed bytes,
         * unless the folder is empty, so a larger file has a folder of its own; 1 to [MAX_FOLDER_SIZE].
         */
        public val folderSize: Long = builder.folderSize

        /**
         * The most bytes of each cabinet of a set ([writeSet]), headers included, from
         * [MIN_CABINET_SIZE] to [MAX_CABINET_SIZE]; 0 for no limit, one cabinet.
         */
        public val cabinetSize: Long = builder.cabinetSize

        /** The set identifier every cabinet of a set records, 0 to 65535. */
        public val setId: Int = builder.setId

        /** The names of a set's cabinets; `disk1.cab`, `disk2.cab` and so on by default. */
        public val cabinetNames: CabinetNames = builder.cabinetNames

        init {
            require(method == CodecId.STORE || method == CodecId.DEFLATE || method == CodecId.LZX) {
                "CAB folders are STORE, DEFLATE (MSZIP) or LZX, not $method"
            }
            require(methodOptions == null || method != CodecId.STORE) { "STORE takes no options" }
            require(folderSize in 1..MAX_FOLDER_SIZE) { "folderSize must be 1 to $MAX_FOLDER_SIZE, not $folderSize" }
            require(cabinetSize == 0L || cabinetSize in MIN_CABINET_SIZE..MAX_CABINET_SIZE) {
                "cabinetSize must be 0 or $MIN_CABINET_SIZE to $MAX_CABINET_SIZE, not $cabinetSize"
            }
            require(setId in 0..0xFFFF) { "setId must be 0 to 65535, not $setId" }
        }

        /** Mutable single-thread configuration; [build] takes an immutable snapshot. */
        public class Builder public constructor() {
            /** See [Options.method]; initially [CodecId.DEFLATE] (MSZIP). */
            public var method: CodecId = CodecId.DEFLATE

            /** See [Options.methodOptions]; initially null. */
            public var methodOptions: CodecOptions? = null

            /** See [Options.folderSize]; initially [MAX_FOLDER_SIZE]. */
            public var folderSize: Long = MAX_FOLDER_SIZE

            /** See [Options.cabinetSize]; initially 0, one cabinet. */
            public var cabinetSize: Long = 0

            /** See [Options.setId]; initially 0. */
            public var setId: Int = 0

            /** See [Options.cabinetNames]; initially `disk1.cab`, `disk2.cab`, ... */
            public var cabinetNames: CabinetNames = DEFAULT_NAMES

            internal constructor(source: Options) : this() {
                method = source.method
                methodOptions = source.methodOptions
                folderSize = source.folderSize
                cabinetSize = source.cabinetSize
                setId = source.setId
                cabinetNames = source.cabinetNames
            }

            /**
             * Snapshot the settings.
             * @throws IllegalArgumentException if a setting is out of range.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Options = Options(this)
        }

        /**
         * Configure an independent copy.
         * @throws IllegalArgumentException if a setting is out of range.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): Options = Builder(this).apply(configure).build()

        /** Describe the settings. */
        override fun toString(): String =
            "CabWriter.Options(method=$method, methodOptions=$methodOptions, folderSize=$folderSize, cabinetSize=$cabinetSize, setId=$setId)"

        /** The defaults, and a factory with a builder action. */
        public companion object {
            /** MSZIP at DEFLATE level 6, folders as large as the format allows, one cabinet. */
            @JvmField public val DEFAULT: Options = Builder().build()

            /**
             * Configure settings, for example `CabWriter.Options { method = CodecId.LZX }`.
             * @throws IllegalArgumentException if a setting is out of range.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(configure: Builder.() -> Unit): Options = Builder().apply(configure).build()
        }
    }

    /**
     * Write [entries] as one cabinet and return its bytes.
     *
     * @throws ArchiveFormatException for an invalid name, a link, device or FIFO, an unknown
     *   method, data that ends before or runs past its size, or, when strict, metadata a cabinet
     *   drops.
     * @throws ArchiveSizeException for more than 65,535 files, a file above [MAX_FOLDER_SIZE],
     *   or a cabinet above 2 GiB.
     * @throws IllegalArgumentException for options a method does not take, or [Options.cabinetSize] set.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(entries: List<EntrySpec>, cabOptions: Options = Options.DEFAULT, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): ByteArray {
        val sink = ByteArrayRandomAccessSink()
        writeEntries(entries, sink, cabOptions, options)
        return sink.toByteArray()
    }

    /**
     * Write [entries] as one cabinet to [sink] from offset 0 and return its size. The sink is
     * left open.
     *
     * @throws ArchiveFormatException as [writeEntries] throws it.
     * @throws ArchiveSizeException for more than 65,535 files, a file above [MAX_FOLDER_SIZE],
     *   or a cabinet above 4 GiB.
     * @throws IllegalArgumentException for options a method does not take, or [Options.cabinetSize] set.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        entries: List<EntrySpec>, sink: RandomAccessSink, cabOptions: Options = Options.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): Long {
        require(cabOptions.cabinetSize == 0L) { "cabinetSize splits the output into a set: use writeSet" }
        val plan = plan(entries, cabOptions, options.strict)
        return Single(plan, sink).run()
    }

    /**
     * Write [entries] as a cabinet set, each cabinet at most [Options.cabinetSize] bytes, to the
     * sinks [sinks] opens, and return the number of cabinets. Folders fill each cabinet in turn;
     * a folder that does not fit continues in the next cabinet, its data block split between the
     * two as Microsoft's makecab splits it, and every file of a continued folder is listed in each
     * cabinet the folder reaches, flagged as continued. With [Options.cabinetSize] 0 the set is
     * one cabinet.
     *
     * @throws ArchiveFormatException as [writeEntries] throws it, or when a folder's file list
     *   does not fit one cabinet.
     * @throws ArchiveSizeException for more than 65,535 files or cabinets, or a file above [MAX_FOLDER_SIZE].
     * @throws IllegalArgumentException for options a method does not take.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeSet(
        entries: List<EntrySpec>, sinks: CabinetSinks, cabOptions: Options = Options.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): Int {
        val plan = plan(entries, cabOptions, options.strict)
        if (cabOptions.cabinetSize == 0L) {
            val sink = sinks.open(0, cabOptions.cabinetNames.name(0))
            try {
                Single(plan, sink).run()
            } finally {
                sink.close()
            }
            return 1
        }
        return SetWriter(plan, cabOptions, sinks).run()
    }

    /**
     * Write [entries] as a cabinet set in memory, as [writeSet] does, and return each cabinet's
     * name and bytes.
     *
     * @throws ArchiveFormatException as [writeSet] throws it.
     * @throws ArchiveSizeException as [writeSet] throws it.
     * @throws IllegalArgumentException for options a method does not take.
     */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeSet(entries: List<EntrySpec>, cabOptions: Options, options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT): List<Pair<String, ByteArray>> {
        val cabinets = ArrayList<Pair<String, ByteArrayRandomAccessSink>>()
        writeSet(entries, { _, name -> ByteArrayRandomAccessSink().also { cabinets += name to it } }, cabOptions, options)
        return cabinets.map { it.first to it.second.toByteArray() }
    }

    private val DEFAULT_NAMES = CabinetNames { "disk${it + 1}.cab" }

    // ---- Planning: files, folders and their header records ----

    private class FileRecord(val entry: EntrySpec, val name: ByteArray, val dateTime: Int, val attributes: Int) {
        var folderOffset = 0L
        val recordSize: Int get() = FILE_HEADER + name.size + 1
    }

    private class FolderPlan(val type: Int, val method: CodecId, val options: CodecOptions?) {
        val files = ArrayList<FileRecord>()
        var size = 0L
        /** The bytes of this folder's file records. */
        var recordBytes = 0
    }

    private class Plan(val folders: List<FolderPlan>, val fileCount: Int)

    private fun plan(entries: List<EntrySpec>, cabOptions: Options, strict: Boolean): Plan {
        val folders = ArrayList<FolderPlan>()
        var count = 0
        for (entry in entries) {
            when (entry.type) {
                EntryType.FILE -> Unit
                EntryType.DIRECTORY -> if (strict) {
                    throw ArchiveFormatException("CAB has no directory entries; strict writing refuses to drop '${entry.name}'", entryName = entry.name)
                } else continue
                else -> throw ArchiveFormatException("CAB holds regular files only, not a ${entry.type}", entryName = entry.name)
            }
            if (strict) checkDropped(entry)
            val method = entry.method ?: cabOptions.method
            val given = if (entry.method != null) entry.options else cabOptions.methodOptions
            val options = resolve(method, given, entry.name)
            val type = when (method) {
                CodecId.STORE -> METHOD_NONE
                CodecId.DEFLATE -> METHOD_MSZIP
                else -> METHOD_LZX or ((options as LzxOptions).windowBits shl 8)
            }
            if (entry.size > MAX_FOLDER_SIZE) {
                throw ArchiveSizeException("CAB: '${entry.name}' has ${entry.size} bytes, more than a folder holds ($MAX_FOLDER_SIZE)", entryName = entry.name)
            }
            if (++count > 0xFFFF) throw ArchiveSizeException("CAB holds at most 65535 files")
            val record = FileRecord(entry, encodeName(entry.name), dateTime(entry), attributes(entry))
            var folder = folders.lastOrNull()
            if (folder == null || folder.method != method || folder.options != options ||
                (folder.size > 0 && folder.size + entry.size > cabOptions.folderSize)) {
                folder = FolderPlan(type, method, options).also { folders += it }
            }
            record.folderOffset = folder.size
            folder.size += entry.size
            folder.files += record
            folder.recordBytes += record.recordSize
        }
        return Plan(folders, count)
    }

    private fun checkDropped(entry: EntrySpec) {
        val dropped = listOfNotNull(
            "mode".takeIf { entry.mode != null }, "uid".takeIf { entry.uid != null }, "gid".takeIf { entry.gid != null },
            "ownerName".takeIf { entry.ownerName != null }, "groupName".takeIf { entry.groupName != null },
            "lastAccessed".takeIf { entry.lastAccessed != null }, "statusChanged".takeIf { entry.statusChanged != null },
            "created".takeIf { entry.created != null }, "xattrs".takeIf { entry.xattrs.isNotEmpty() },
            "windowsAttributes".takeIf { (entry.windowsAttributes ?: 0) and KEPT_ATTRIBUTES.inv() != 0 },
            "comment".takeIf { entry.comment != null },
        )
        if (dropped.isNotEmpty()) {
            throw ArchiveFormatException("CAB cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = entry.name)
        }
    }

    /** The method's options, checked, with LevelOptions turned into the method's own. */
    private fun resolve(method: CodecId, options: CodecOptions?, name: String): CodecOptions? = when (method) {
        CodecId.STORE -> {
            require(options == null) { "CAB: STORE takes no options ('$name')" }
            null
        }
        CodecId.DEFLATE -> when (options) {
            null -> DeflateOptions.DEFAULT
            is LevelOptions -> {
                require(options.level in 0..9) { "CAB: MSZIP takes DEFLATE levels 0 to 9, not ${options.level} ('$name')" }
                DeflateOptions.Builder().apply { level = options.level }.build()
            }
            is DeflateOptions -> {
                require(options.dictionary == null) { "CAB: MSZIP blocks take the previous block as their dictionary, not one of their own ('$name')" }
                require(options.windowBits == 15) { "CAB: MSZIP needs a 32 KiB window ('$name')" }
                require(options.level <= 9 && options.iterations == 0) { "CAB: MSZIP takes DEFLATE levels 0 to 9 ('$name')" }
                options
            }
            else -> throw IllegalArgumentException("CAB: MSZIP takes DeflateOptions or LevelOptions, not ${options::class.simpleName} ('$name')")
        }
        CodecId.LZX -> if (options == null) LzxOptions.DEFAULT else LzxEncoding.options(options)
        else -> throw ArchiveUnsupportedException("CAB: folders are STORE, DEFLATE (MSZIP) or LZX, not $method", entryName = name)
    }

    private fun encodeName(name: String): ByteArray {
        val parts = name.split('/')
        if (name.startsWith('/') || parts.any { it.isEmpty() || it == "." || it == ".." } || name.any { it == '\\' || it.code == 0 }) {
            throw ArchiveFormatException("CAB: expected a relative path without empty, . or .. components, backslashes or NUL", entryName = name)
        }
        val bytes = try {
            name.replace('/', '\\').encodeToByteArray(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw ArchiveFormatException("CAB: the name is not valid Unicode", entryName = name, cause = error)
        }
        if (bytes.size >= MAX_NAME) throw ArchiveFormatException("CAB: the name has ${bytes.size} bytes, more than ${MAX_NAME - 1}", entryName = name)
        return bytes
    }

    private fun dateTime(entry: EntrySpec): Int = DosTime.fromEpochSeconds(entry.lastModified?.epochSeconds ?: DosTime.MIN_EPOCH_SECONDS)

    private fun attributes(entry: EntrySpec): Int {
        var attributes = (entry.windowsAttributes ?: ARCHIVE) and KEPT_ATTRIBUTES
        if ((entry.mode ?: 0) and 0x49 != 0) attributes = attributes or EXECUTE
        if (entry.name.any { it.code >= 0x80 }) attributes = attributes or NAME_IS_UTF8
        return attributes
    }

    // ---- Compression: each folder's data in 32 KiB blocks ----

    /** Compresses one folder's blocks in turn. */
    private class FolderEncoder(folder: FolderPlan) {
        private val method = folder.method
        private val deflate = folder.options as? DeflateOptions
        private val lzx = (folder.options as? LzxOptions)?.let {
            LzxEncoder(it.windowBits, it.level, wim = false, e8Size = if (it.e8Translation) LzxEncoder.WIM_E8_SIZE else 0)
        }
        private var previous: ByteArray? = null

        fun block(data: ByteArray, length: Int): ByteArray = when (method) {
            CodecId.STORE -> data.copyOf(length)
            CodecId.DEFLATE -> {
                val block = data.copyOf(length)
                Mszip.encodeBlock(block, previous, deflate!!).also { previous = block }
            }
            else -> lzx!!.frame(data, 0, length)
        }
    }

    /** Where data blocks go: a cabinet in place, or the cabinets of a set. */
    private abstract class Placement(val plan: Plan) {
        abstract fun startFolder(index: Int)
        abstract fun block(packed: ByteArray, unpacked: Int)
        abstract fun endFolder()

        /** Read every folder's files, compress them in blocks and place the blocks. */
        fun place() {
            val buffer = ByteArray(MAX_BLOCK)
            for ((index, folder) in plan.folders.withIndex()) {
                startFolder(index)
                val encoder = FolderEncoder(folder)
                var filled = 0
                for (file in folder.files) {
                    val entry = file.entry
                    val source = entry.openData()
                    var left = entry.size
                    while (left > 0) {
                        if (filled == MAX_BLOCK) {
                            block(encoder.block(buffer, filled), filled)
                            filled = 0
                        }
                        val asked = minOf(left, (MAX_BLOCK - filled).toLong()).toInt()
                        val n = source.read(buffer, filled, asked)
                        if (n < 0) throw ArchiveFormatException("CAB: '${entry.name}' ended after ${entry.size - left} of ${entry.size} bytes", entryName = entry.name)
                        FailStop.checkRead(n, asked, "CAB", entry.name)
                        filled += n
                        left -= n
                    }
                    if (source.read(ByteArray(1), 0, 1) >= 0) {
                        throw ArchiveFormatException("CAB: '${entry.name}' has more data than its size ${entry.size}", entryName = entry.name)
                    }
                }
                if (filled > 0) block(encoder.block(buffer, filled), filled)
                endFolder()
            }
        }
    }

    /** A data block or the piece of one in a cabinet. */
    private class Piece(val size: Int, val unpacked: Int, val sum: Long)

    private class Segment(val folder: Int, val continuedFromPrevious: Boolean) {
        val pieces = ArrayList<Piece>()
        var continuesToNext = false
        var dataOffset = 0L
    }

    /**
     * The headers of one cabinet: CFHEADER, a CFFOLDER per segment and the CFFILEs of every
     * segment's folder, flagged when the folder continues from or to another cabinet.
     */
    private fun header(
        plan: Plan, segments: List<Segment>, total: Long, headerSize: Int, index: Int, setId: Int,
        previous: String?, next: String?,
    ): ByteArray {
        val out = ByteArrayBuilder(headerSize)
        fun u8(v: Int) = out.append(v.toByte())
        fun u16(v: Int) { u8(v); u8(v ushr 8) }
        fun u32(v: Long) { u16((v and 0xFFFF).toInt()); u16(((v ushr 16) and 0xFFFF).toInt()) }
        fun sz(bytes: ByteArray) { out.append(bytes); u8(0) }
        val fileCount = segments.sumOf { plan.folders[it.folder].files.size }
        val folderRecords = 8 * segments.size
        var flags = 0
        if (previous != null) flags = flags or PREVIOUS_CABINET
        if (next != null) flags = flags or NEXT_CABINET
        out.append(SIGNATURE)
        u32(0); u32(total); u32(0)
        val namesSize = (if (previous != null) cabinetName(previous).size + disk(index).size + 2 else 0) +
            (if (next != null) cabinetName(next).size + disk(index + 2).size + 2 else 0)
        u32((HEADER_SIZE + namesSize + folderRecords).toLong())
        u32(0)
        u8(3); u8(1)
        u16(segments.size); u16(fileCount); u16(flags); u16(setId); u16(index)
        if (previous != null) { sz(cabinetName(previous)); sz(disk(index)) }
        if (next != null) { sz(cabinetName(next)); sz(disk(index + 2)) }
        for (segment in segments) {
            u32(segment.dataOffset)
            u16(segment.pieces.size)
            u16(plan.folders[segment.folder].type)
        }
        for ((j, segment) in segments.withIndex()) {
            val from = segment.continuedFromPrevious
            val to = segment.continuesToNext
            val folderIndex = when {
                from && to -> CONTINUED_PREVIOUS_AND_NEXT
                from -> CONTINUED_FROM_PREVIOUS
                to -> CONTINUED_TO_NEXT
                else -> j
            }
            for (file in plan.folders[segment.folder].files) {
                u32(file.entry.size); u32(file.folderOffset); u16(folderIndex)
                u16(file.dateTime ushr 16); u16(file.dateTime and 0xFFFF); u16(file.attributes)
                sz(file.name)
            }
        }
        check(out.size == headerSize) { "CAB header is ${out.size} bytes, planned $headerSize" }
        return out.takeByteArray()
    }

    private fun disk(number: Int): ByteArray = "Disk $number".encodeToByteArray()

    private fun cabinetName(name: String): ByteArray {
        val bytes = name.encodeToByteArray()
        require(name.isNotEmpty() && bytes.size < MAX_NAME && '\u0000' !in name) { "CAB: a cabinet name must be 1 to ${MAX_NAME - 1} bytes without NUL" }
        return bytes
    }

    private fun dataHeader(packed: ByteArray, from: Int, size: Int, unpacked: Int): Pair<ByteArray, Long> {
        val sum = (CabReader.checksum(packed, from, size, 0) xor (size.toLong() or (unpacked.toLong() shl 16))) and 0xFFFFFFFFL
        val header = ByteArray(DATA_HEADER)
        for (i in 0 until 4) header[i] = (sum ushr (8 * i)).toByte()
        header[4] = size.toByte(); header[5] = (size ushr 8).toByte()
        header[6] = unpacked.toByte(); header[7] = (unpacked ushr 8).toByte()
        return header to sum
    }

    /** One cabinet, its data written in place after headers whose size the plan fixes. */
    private class Single(plan: Plan, private val sink: RandomAccessSink) : Placement(plan) {
        private val headerSize = HEADER_SIZE + 8 * plan.folders.size + plan.folders.sumOf { it.recordBytes }
        private var at = headerSize.toLong()
        private val segments = ArrayList<Segment>()

        override fun startFolder(index: Int) {
            segments += Segment(index, false).also { it.dataOffset = at }
        }

        override fun block(packed: ByteArray, unpacked: Int) {
            val (header, sum) = dataHeader(packed, 0, packed.size, unpacked)
            if (at + DATA_HEADER + packed.size > MAX_CABINET) throw ArchiveSizeException("CAB: a cabinet holds at most 4 GiB")
            sink.write(at, header)
            sink.write(at + DATA_HEADER, packed)
            at += DATA_HEADER + packed.size
            segments.last().pieces += Piece(packed.size, unpacked, sum)
        }

        override fun endFolder() {}

        fun run(): Long {
            place()
            val header = header(plan, segments, at, headerSize, 0, 0, null, null)
            sink.write(0, header)
            return at
        }
    }

    /** A set: each cabinet's data held until the cabinet is full, then written after its headers. */
    private class SetWriter(plan: Plan, private val options: Options, private val sinks: CabinetSinks) : Placement(plan) {
        private val capacity = options.cabinetSize
        private var index = 0
        private var segments = ArrayList<Segment>()
        private val data = ByteArrayBuilder(minOf(capacity, 1L shl 20).toInt())
        private var headerSize = 0
        private var folder = -1

        init {
            headerSize = baseHeader(0)
        }

        /** CFHEADER with the previous cabinet's names and room for the next one's, which a cabinet that fills up gets. */
        private fun baseHeader(k: Int): Int {
            var size = HEADER_SIZE + cabinetName(options.cabinetNames.name(k + 1)).size + disk(k + 2).size + 2
            if (k > 0) size += cabinetName(options.cabinetNames.name(k - 1)).size + disk(k).size + 2
            return size
        }

        private val used: Long get() = headerSize.toLong() + data.size

        private fun segmentCost(folder: Int): Int = 8 + plan.folders[folder].recordBytes

        private fun addSegment(continued: Boolean) {
            val cost = segmentCost(folder)
            if (baseHeader(index) + cost + DATA_HEADER + 1 > capacity) {
                throw ArchiveFormatException("CAB: folder ${folder + 1}'s ${plan.folders[folder].files.size} file records do not fit a cabinet of $capacity bytes")
            }
            segments += Segment(folder, continued).also { it.dataOffset = data.size.toLong() }
            headerSize += cost
        }

        override fun startFolder(index: Int) {
            folder = index
            if (segments.isNotEmpty() && used + segmentCost(index) + DATA_HEADER + 1 > capacity) close(continues = false)
            addSegment(continued = false)
        }

        override fun block(packed: ByteArray, unpacked: Int) {
            var from = 0
            while (true) {
                val rest = packed.size - from
                val room = capacity - used - DATA_HEADER
                if (rest <= room) {
                    piece(packed, from, rest, unpacked)
                    return
                }
                if (room > 0) {
                    // The first piece of a split block expands to nothing; the last carries its size.
                    piece(packed, from, room.toInt(), 0)
                    from += room.toInt()
                }
                segments.last().continuesToNext = true
                close(continues = true)
                addSegment(continued = true)
            }
        }

        private fun piece(packed: ByteArray, from: Int, size: Int, unpacked: Int) {
            val segment = segments.last()
            if (segment.pieces.size == 0xFFFF) {
                throw ArchiveSizeException("CAB: folder ${folder + 1} needs more than 65535 data blocks in one cabinet; lower folderSize")
            }
            val (header, sum) = dataHeader(packed, from, size, unpacked)
            data.append(header)
            data.append(packed, from, size)
            segment.pieces += Piece(size, unpacked, sum)
        }

        override fun endFolder() {}

        /** Write the cabinet, with the next one's name when [continues] or more folders follow. */
        private fun close(continues: Boolean, last: Boolean = false) {
            if (index == 0xFFFF) throw ArchiveSizeException("CAB: a set holds at most 65535 cabinets")
            val previous = if (index > 0) options.cabinetNames.name(index - 1) else null
            val next = if (last) null else options.cabinetNames.name(index + 1)
            // A last cabinet leaves out the next cabinet's names it was sized for.
            val size = headerSize - if (last) cabinetName(options.cabinetNames.name(index + 1)).size + disk(index + 2).size + 2 else 0
            for (segment in segments) segment.dataOffset += size
            val total = size.toLong() + data.size
            val header = header(plan, segments, total, size, index, options.setId, previous, next)
            val sink = sinks.open(index, options.cabinetNames.name(index))
            try {
                sink.write(0, header)
                val bytes = data.takeByteArray()
                sink.write(size.toLong(), bytes)
            } finally {
                sink.close()
            }
            index++
            segments = ArrayList()
            headerSize = baseHeader(index)
            if (!continues) folder = -1
        }

        fun run(): Int {
            place()
            close(continues = false, last = true)
            return index
        }
    }

    private val SIGNATURE = byteArrayOf(0x4D, 0x53, 0x43, 0x46)
    private const val HEADER_SIZE = 36
    private const val FILE_HEADER = 16
    private const val DATA_HEADER = 8
    private const val MAX_NAME = 256
    private const val MAX_BLOCK = 32768
    private const val MAX_CABINET = 0xFFFFFFFFL
    private const val PREVIOUS_CABINET = 0x0001
    private const val NEXT_CABINET = 0x0002
    private const val ARCHIVE = 0x20
    private const val KEPT_ATTRIBUTES = 0x27
    private const val EXECUTE = 0x40
    private const val NAME_IS_UTF8 = 0x80
    private const val CONTINUED_FROM_PREVIOUS = 0xFFFD
    private const val CONTINUED_TO_NEXT = 0xFFFE
    private const val CONTINUED_PREVIOUS_AND_NEXT = 0xFFFF
    private const val METHOD_NONE = 0
    private const val METHOD_MSZIP = 1
    private const val METHOD_LZX = 3
}
