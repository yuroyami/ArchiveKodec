package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.checkedArraySize
import io.github.yuroyami.archivekodec.util.describeName
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * One member to write: the write side of [ArchiveEntry], taken by every archive writer. A writer
 * stores what its format can hold and documents what it drops. With `strict` set in its options,
 * it refuses an entry whose metadata it would drop. [ArchiveEntry.toSpec] turns a listed entry
 * into one of these.
 *
 * Every property but [name] is optional: a null time, owner or mode is written as the format's
 * zero or left out, never read from a clock or the file system, so the same entries give the
 * same bytes on every platform.
 *
 * The data is either an owned array ([Builder.data] with bytes), which [openData] can read any
 * number of times, or a [ByteSource], which is read once by the writer: such a spec can be
 * written once. A source comes with its [size] when the caller knows it. The ZIP writers
 * take a source of unknown size; the other formats store the size before the data and refuse it.
 * Only [EntryType.FILE] entries have data.
 *
 * Instances are immutable apart from that one-shot source. Build one with [Builder], the
 * `EntrySpec(name) { ... }` factory, or [file], [directory], [symbolicLink] and [hardLink].
 */
public class EntrySpec private constructor(builder: Builder) {
    /** The member name, exact: writers check it under their format's rules but never rewrite it. */
    public val name: String = builder.name

    /** What kind of member this is; [EntryType.FILE] by default. */
    public val type: EntryType = builder.type

    /**
     * The number of data bytes: the array's size, or the size given with a [ByteSource]; 0 without
     * data, and [UNKNOWN_SIZE] for a source given without a size.
     */
    public val size: Long

    private val bytes: ByteArray? = builder.bytes?.copyOf()
    private var source: ByteSource? = builder.source

    /** An independent copy of the data when it was given as bytes; null for a source or no data. */
    public val data: ByteArray? get() = bytes?.copyOf()

    /** The target of a symbolic or hard link; null for other types. */
    public val linkTarget: String? = builder.linkTarget

    /** Unix permission bits with setuid, setgid and sticky (`0..0o7777`), without file-type bits; null for the writer's default. */
    public val mode: Int? = builder.mode

    /** Owner user id, or null for none (written as 0 where the format needs a value). */
    public val uid: Long? = builder.uid

    /** Owner group id, or null for none. */
    public val gid: Long? = builder.gid

    /** Owner user name, or null. */
    public val ownerName: String? = builder.ownerName

    /** Owner group name, or null. */
    public val groupName: String? = builder.groupName

    /** Modification time, or null: written as the format's zero (the epoch, or 1980-01-01 in ZIP). */
    public val lastModified: ArchiveTime? = builder.lastModified

    /** Access time, or null. */
    public val lastAccessed: ArchiveTime? = builder.lastAccessed

    /** Unix status-change time, or null. */
    public val statusChanged: ArchiveTime? = builder.statusChanged

    /** Creation time, or null. */
    public val created: ArchiveTime? = builder.created

    /** Device major number of a character or block device; null for other types. */
    public val deviceMajor: Long? = builder.deviceMajor

    /** Device minor number of a character or block device; null for other types. */
    public val deviceMinor: Long? = builder.deviceMinor

    private val storedXattrs: Map<String, ByteArray> = LinkedHashMap<String, ByteArray>().apply {
        for ((key, value) in builder.xattrs) put(key, value.copyOf())
    }

    /** Extended attributes by name, in the given order; a fresh copy on each access. */
    public val xattrs: Map<String, ByteArray> get() = storedXattrs.mapValues { it.value.copyOf() }

    /** Windows file attributes (`FILE_ATTRIBUTE_*`), or null. */
    public val windowsAttributes: Int? = builder.windowsAttributes

    /** The entry comment, for formats that store one (ZIP), or null. */
    public val comment: String? = builder.comment

    /**
     * The compression method for formats that choose one per entry, as a codec id (ZIP:
     * [CodecId.STORE], [CodecId.DEFLATE], [CodecId.DEFLATE64], [CodecId.BZIP2], [CodecId.LZMA],
     * [CodecId.ZSTD], [CodecId.XZ], [CodecId.PPMD]), or null for the writer's default.
     */
    public val method: CodecId? = builder.method

    /** The [method]'s encoder options, or null for its defaults. */
    public val options: CodecOptions? = builder.options

    /**
     * The holes of a sparse file, sorted and not overlapping, within [size]. The data still
     * holds all [size] bytes, zeros in the holes; a writer that stores sparse files (TAR, as pax
     * 1.0) skips them and checks they are zero, others store the zeros. Empty for a dense file.
     */
    public val holes: List<Hole> = builder.holes.toList()

    init {
        require(name.isNotEmpty()) { "EntrySpec: the name is empty" }
        val bytes = builder.bytes
        size = when {
            bytes != null -> bytes.size.toLong()
            builder.source != null -> builder.sourceSize
            else -> 0L
        }
        require(type == EntryType.FILE || (bytes == null && builder.source == null)) { "EntrySpec: only a FILE entry has data, not $type" }
        val link = type == EntryType.SYMBOLIC_LINK || type == EntryType.HARD_LINK
        require(link == (linkTarget != null)) {
            if (link) "EntrySpec: a $type needs a linkTarget" else "EntrySpec: a $type has no linkTarget"
        }
        require(linkTarget == null || linkTarget.isNotEmpty()) { "EntrySpec: the linkTarget is empty" }
        val device = type == EntryType.CHARACTER_DEVICE || type == EntryType.BLOCK_DEVICE
        require(device || (deviceMajor == null && deviceMinor == null)) { "EntrySpec: only a device has device numbers, not $type" }
        require((deviceMajor ?: 0) >= 0 && (deviceMinor ?: 0) >= 0) { "EntrySpec: device numbers are negative" }
        require(mode == null || mode in 0..0xFFF) { "EntrySpec: mode ${mode?.toString(8)} is not within 0..0o7777" }
        require((uid ?: 0) >= 0 && (gid ?: 0) >= 0) { "EntrySpec: uid and gid must not be negative" }
        require(options == null || method != null) { "EntrySpec: options need a method" }
        require(holes.isEmpty() || type == EntryType.FILE) { "EntrySpec: only a FILE entry has holes" }
        require(holes.isEmpty() || size != UNKNOWN_SIZE) { "EntrySpec: holes need a known size" }
        var end = 0L
        for (hole in holes) {
            require(hole.offset >= end) { "EntrySpec: holes must be sorted and must not overlap" }
            require(hole.offset + hole.length <= size) { "EntrySpec: a hole ends past the size $size" }
            end = hole.offset + hole.length
        }
    }

    /** Whether the data came as a [ByteSource], which can be read once. */
    public val isStreamed: Boolean get() = sourceGiven

    private val sourceGiven: Boolean = builder.source != null

    /**
     * The data: a new source over the bytes each time, or the given source, which only the first
     * call returns; an entry without data gives an empty source.
     * @throws IllegalStateException when the given source was taken already.
     */
    @Throws(IllegalStateException::class)
    public fun openData(): ByteSource {
        bytes?.let { return ByteSource.of(it) }
        if (!sourceGiven) return ByteSource.of(ByteArray(0))
        val taken = source ?: throw IllegalStateException("EntrySpec: the data source of \"${describeName(name)}\" was read already")
        source = null
        return taken
    }

    /**
     * For writers whose [format] stores the size before the data: [size], which must be known.
     * @throws ArchiveFormatException for a source given without a size.
     */
    @ArchiveKodecSpi
    @Throws(ArchiveFormatException::class)
    public fun knownSize(format: String): Long {
        if (size == UNKNOWN_SIZE) {
            throw ArchiveFormatException("$format stores the size before the data, so the size of '${describeName(name)}' must be given with its source", entryName = name)
        }
        return size
    }

    /**
     * For writers: copy the data to [sink] through [buffer], check it against [size] when that is
     * known, and return the number of bytes copied. [format] starts the messages.
     * @throws ArchiveFormatException when the source ends early or runs past the size.
     */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    public fun copyData(format: String, buffer: ByteArray, sink: ByteSink): Long {
        val data = openData()
        var copied = 0L
        while (true) {
            val n = data.read(buffer, 0, buffer.size)
            if (n < 0) break
            FailStop.checkRead(n, buffer.size, format, name)
            if (size != UNKNOWN_SIZE && n > size - copied) {
                throw ArchiveFormatException("$format: '${describeName(name)}' has more data than its size $size", entryName = name)
            }
            sink.write(buffer, 0, n)
            copied += n
        }
        if (size != UNKNOWN_SIZE && copied != size) {
            throw ArchiveFormatException("$format: '${describeName(name)}' ended after $copied of $size bytes", entryName = name)
        }
        return copied
    }

    /**
     * For writers that hold an entry in memory: the data as one array, which must not be changed.
     * @throws ArchiveFormatException as [copyData] does.
     * @throws io.github.yuroyami.archivekodec.base.ArchiveSizeException when it cannot fit in one ByteArray.
     */
    @ArchiveKodecSpi
    @Throws(ArchiveException::class)
    public fun readData(format: String): ByteArray {
        bytes?.let { return it }
        if (!sourceGiven) return ByteArray(0)
        if (size != UNKNOWN_SIZE) checkedArraySize(size)
        val out = ByteArrayBuilder(size.coerceIn(0, 1L shl 20).toInt())
        copyData(format, ByteArray(64 * 1024)) { b, o, n ->
            checkedArraySize(out.size.toLong() + n)
            out.append(b, o, n)
        }
        return out.takeByteArray()
    }

    /**
     * A sparse file's hole: [length] zero bytes from [offset].
     */
    public class Hole(
        /** Where the hole starts, from the start of the file. */
        @JvmField public val offset: Long,
        /** How many zero bytes it spans. */
        @JvmField public val length: Long,
    ) {
        init {
            require(offset >= 0 && length > 0) { "EntrySpec.Hole: offset must be nonnegative and length positive" }
            require(offset + length > 0) { "EntrySpec.Hole: offset + length overflows" }
        }

        override fun equals(other: Any?): Boolean = other is Hole && offset == other.offset && length == other.length
        override fun hashCode(): Int = 31 * offset.hashCode() + length.hashCode()
        override fun toString(): String = "Hole($offset+$length)"
    }

    /** Mutable single-thread settings; [build] takes a snapshot of them (and a copy of the bytes). */
    public class Builder public constructor(
        /** See [EntrySpec.name]. */
        public var name: String,
    ) {
        /** See [EntrySpec.type]; initially [EntryType.FILE]. */
        public var type: EntryType = EntryType.FILE
        internal var bytes: ByteArray? = null
        internal var source: ByteSource? = null
        internal var sourceSize: Long = 0

        /** See [EntrySpec.linkTarget]. */
        public var linkTarget: String? = null
        /** See [EntrySpec.mode]. */
        public var mode: Int? = null
        /** See [EntrySpec.uid]. */
        public var uid: Long? = null
        /** See [EntrySpec.gid]. */
        public var gid: Long? = null
        /** See [EntrySpec.ownerName]. */
        public var ownerName: String? = null
        /** See [EntrySpec.groupName]. */
        public var groupName: String? = null
        /** See [EntrySpec.lastModified]. */
        public var lastModified: ArchiveTime? = null
        /** See [EntrySpec.lastAccessed]. */
        public var lastAccessed: ArchiveTime? = null
        /** See [EntrySpec.statusChanged]. */
        public var statusChanged: ArchiveTime? = null
        /** See [EntrySpec.created]. */
        public var created: ArchiveTime? = null
        /** See [EntrySpec.deviceMajor]. */
        public var deviceMajor: Long? = null
        /** See [EntrySpec.deviceMinor]. */
        public var deviceMinor: Long? = null
        /** See [EntrySpec.xattrs]; [build] copies the map and its values. */
        public var xattrs: Map<String, ByteArray> = emptyMap()
        /** See [EntrySpec.windowsAttributes]. */
        public var windowsAttributes: Int? = null
        /** See [EntrySpec.comment]. */
        public var comment: String? = null
        /** See [EntrySpec.method]. */
        public var method: CodecId? = null
        /** See [EntrySpec.options]. */
        public var options: CodecOptions? = null
        /** See [EntrySpec.holes]. */
        public var holes: List<Hole> = emptyList()

        /** Take [bytes] as the data; [build] copies them. */
        public fun data(bytes: ByteArray): Builder = apply { this.bytes = bytes; source = null }

        /** Take [size] bytes read once from [source] as the data. */
        public fun data(source: ByteSource, size: Long): Builder = apply {
            require(size >= 0) { "EntrySpec: size $size is negative" }
            this.source = source; sourceSize = size; bytes = null
        }

        /** Take all the bytes of [source], read once, as the data; [EntrySpec.size] is then [UNKNOWN_SIZE]. */
        public fun data(source: ByteSource): Builder = apply { this.source = source; sourceSize = UNKNOWN_SIZE; bytes = null }

        /**
         * Snapshot the settings.
         * @throws IllegalArgumentException for inconsistent settings: data or holes on a non-file,
         * a link without a target, device numbers on a non-device, a mode beyond 0o7777, negative
         * ids or sizes, or holes out of order or past the size.
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): EntrySpec = EntrySpec(this)
    }

    /**
     * A copy with [configure] applied. The copy shares a [ByteSource] given as the data, which can
     * be read once, so write only one of the two.
     * @throws IllegalArgumentException as [Builder.build] does.
     * @throws IllegalStateException when the data source was read already.
     */
    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    @JvmOverloads
    public fun copy(configure: Builder.() -> Unit = {}): EntrySpec = Builder(name).also {
        it.type = type; it.linkTarget = linkTarget; it.bytes = bytes
        if (sourceGiven) {
            it.source = source ?: throw IllegalStateException("EntrySpec: the data source of \"${describeName(name)}\" was read already")
            it.sourceSize = size
        }
        it.mode = mode; it.uid = uid; it.gid = gid; it.ownerName = ownerName; it.groupName = groupName
        it.lastModified = lastModified; it.lastAccessed = lastAccessed; it.statusChanged = statusChanged; it.created = created
        it.deviceMajor = deviceMajor; it.deviceMinor = deviceMinor; it.xattrs = storedXattrs
        it.windowsAttributes = windowsAttributes; it.comment = comment; it.method = method; it.options = options; it.holes = holes
    }.apply(configure).build()

    /** Describe the entry with an escaped name; never reads its data. */
    override fun toString(): String = "EntrySpec(name=\"${describeName(name)}\", type=$type, size=${if (size == UNKNOWN_SIZE) "unknown" else size.toString()}" +
        listOfNotNull(
            linkTarget?.let { "linkTarget=\"${describeName(it)}\"" }, mode?.let { "mode=0o${it.toString(8)}" },
            uid?.let { "uid=$it" }, gid?.let { "gid=$it" },
            ownerName?.let { "ownerName=\"${describeName(it)}\"" }, groupName?.let { "groupName=\"${describeName(it)}\"" },
            lastModified?.let { "lastModified=$it" }, lastAccessed?.let { "lastAccessed=$it" },
            statusChanged?.let { "statusChanged=$it" }, created?.let { "created=$it" },
            deviceMajor?.let { "device=$it:$deviceMinor" }, windowsAttributes?.let { "windowsAttributes=0x${it.toString(16)}" },
            storedXattrs.takeIf { it.isNotEmpty() }?.let { "xattrs=${it.size}" }, method?.let { "method=${it.name}" },
            holes.takeIf { it.isNotEmpty() }?.let { "holes=${it.size}" },
        ).joinToString("") { ", $it" } + ")"

    /** Builder-based construction. */
    public companion object {
        /** The [size] of an entry whose data came from a source without a size. */
        public const val UNKNOWN_SIZE: Long = -1

        /**
         * Configure an entry named [name], for example
         * `EntrySpec("bin/tool") { data(bytes); mode = 0b111_101_101 }`.
         * @throws IllegalArgumentException as [Builder.build] does.
         */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        public operator fun invoke(name: String, configure: Builder.() -> Unit): EntrySpec = Builder(name).apply(configure).build()

        /** A regular file holding a copy of [data]. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public fun file(name: String, data: ByteArray, configure: Builder.() -> Unit = {}): EntrySpec =
            Builder(name).data(data).apply(configure).build()

        /** A regular file holding all the bytes of [source], which is read once when the entry is written. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public fun file(name: String, source: ByteSource, size: Long = UNKNOWN_SIZE, configure: Builder.() -> Unit = {}): EntrySpec =
            Builder(name).apply { if (size == UNKNOWN_SIZE) data(source) else data(source, size) }.apply(configure).build()

        /** A directory. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public fun directory(name: String, configure: Builder.() -> Unit = {}): EntrySpec =
            Builder(name).apply { type = EntryType.DIRECTORY }.apply(configure).build()

        /** A symbolic link to [target]. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public fun symbolicLink(name: String, target: String, configure: Builder.() -> Unit = {}): EntrySpec =
            Builder(name).apply { type = EntryType.SYMBOLIC_LINK; linkTarget = target }.apply(configure).build()

        /** A hard link to the earlier member named [target]. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public fun hardLink(name: String, target: String, configure: Builder.() -> Unit = {}): EntrySpec =
            Builder(name).apply { type = EntryType.HARD_LINK; linkTarget = target }.apply(configure).build()
    }
}
