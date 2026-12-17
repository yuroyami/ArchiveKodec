@file:JvmName("FolderArchives")

package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.archive.cpio.CpioStreamWriter
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.archive.wim.WimWriter
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.archive.sinkAt
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecOptions
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.security.ArchivePathException
import io.github.yuroyami.archivekodec.security.PathGuard
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.jvm.JvmField
import kotlin.jvm.JvmName
import kotlin.jvm.JvmOverloads
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.RawSource
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemPathSeparator

/** What [archive] and [folderEntries] do with a symbolic link they meet in the folder. */
public enum class FolderLinks {
    /**
     * Store each link as a link, its target written relative to the link (`../lib/a.so`), and
     * refuse with [ArchivePathException] a link that leads out of the folder, or whose target
     * cannot be found: the safe default, and what [extract] with
     * [PathGuard.resolveLink] accepts back.
     */
    RECORD,

    /** Store links within the folder as [RECORD] does; archive what a link out of the folder points to, as a file or a folder of that name. */
    FOLLOW_OUTSIDE,

    /** Archive what every link points to, as a file or folder of the link's name; a loop of folders is refused. */
    FOLLOW,

    /** Leave links out. */
    SKIP,
}

/**
 * How [archive] and [folderEntries] turn a folder into entries, and how [archive] writes them.
 * Build one with [Builder] or `FolderArchiveOptions { ... }`.
 */
public class FolderArchiveOptions private constructor(builder: Builder) {
    /** What to do with symbolic links; [FolderLinks.RECORD] by default. */
    public val links: FolderLinks = builder.links

    /** The writer's strictness, codec registry and archive comment ([ArchiveWriteOptions.DEFAULT] by default). */
    public val writeOptions: ArchiveWriteOptions = builder.writeOptions

    /**
     * A compressor for the whole archive, for formats that are compressed whole: TAR and cpio
     * (`Codecs.GZIP`, `Codecs.XZ`, `Codecs.ZSTD` and the others of the umbrella artifact, which
     * stream through [Encoder.encoder]). Null writes the archive plain. ZIP compresses each entry
     * instead (set [EntrySpec.method] with [customize]), so it refuses one.
     */
    public val compression: Encoder? = builder.compression

    /** The [compression]'s options, such as a level, or null for its defaults. */
    public val compressionOptions: CodecOptions? = builder.compressionOptions

    /** The cpio dialect: [CpioWriter.Dialect.NEWC] by default, or ODC. CRC cannot stream. */
    public val cpioDialect: CpioWriter.Dialect = builder.cpioDialect

    /**
     * Called for each entry before it is built, with the file it comes from, to set what
     * kotlinx-io cannot read: a mode, owner or times from the platform's own API, a ZIP method,
     * a comment. The entry's name, type, link target and data are already set; changing them is
     * the caller's responsibility.
     */
    public val customize: ((path: Path, entry: EntrySpec.Builder) -> Unit)? = builder.customize

    init {
        require(compressionOptions == null || compression != null) { "FolderArchiveOptions: compressionOptions need a compression" }
        require(cpioDialect != CpioWriter.Dialect.CRC) { "FolderArchiveOptions: the crc cpio dialect cannot be streamed; use NEWC or ODC" }
    }

    /** Settings for [FolderArchiveOptions]; every one starts at its default. */
    public class Builder public constructor() {
        /** See [FolderArchiveOptions.links]. */
        public var links: FolderLinks = FolderLinks.RECORD
        /** See [FolderArchiveOptions.writeOptions]. */
        public var writeOptions: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT
        /** See [FolderArchiveOptions.compression]. */
        public var compression: Encoder? = null
        /** See [FolderArchiveOptions.compressionOptions]. */
        public var compressionOptions: CodecOptions? = null
        /** See [FolderArchiveOptions.cpioDialect]. */
        public var cpioDialect: CpioWriter.Dialect = CpioWriter.Dialect.NEWC
        /** See [FolderArchiveOptions.customize]. */
        public var customize: ((path: Path, entry: EntrySpec.Builder) -> Unit)? = null

        /** @throws IllegalArgumentException for options without a compression, or the crc cpio dialect. */
        @Throws(IllegalArgumentException::class)
        public fun build(): FolderArchiveOptions = FolderArchiveOptions(this)
    }

    /** Defaults and the builder factory. */
    public companion object {
        /** Links recorded, links out of the folder refused, no compression. */
        @JvmField
        public val DEFAULT: FolderArchiveOptions = Builder().build()

        /** Options built by [configure]. */
        @Throws(IllegalArgumentException::class)
        public operator fun invoke(configure: Builder.() -> Unit): FolderArchiveOptions = Builder().apply(configure).build()
    }
}

/**
 * Archive the contents of [folder] into the file [into] as [format], the mirror of [extract]:
 * the folder's files, folders and symbolic links become entries named by their paths below
 * it, with `/` between components, and [folder] itself is not an entry. Returns the number of
 * entries written.
 *
 * Formats: [ArchiveFormat.ZIP] (through [ZipStreamWriter]), [ArchiveFormat.TAR] (pax, through
 * [TarStreamWriter]) and [ArchiveFormat.CPIO] (newc or odc, through [CpioStreamWriter]), TAR and
 * cpio compressed whole when [FolderArchiveOptions.compression] is set (`.tar.gz`, `.tar.xz`,
 * `.tar.zst`); and [ArchiveFormat.SEVEN_ZIP], [ArchiveFormat.ISO9660], [ArchiveFormat.SQUASHFS],
 * [ArchiveFormat.WIM] and [ArchiveFormat.CAB] with their writers' default settings, through
 * [SevenZipWriter], [IsoWriter], [SquashfsWriter], [WimWriter] and [CabWriter] writing to the
 * file, with `Codecs.REGISTRY` when [FolderArchiveOptions.writeOptions] names no registry. WIM
 * and CAB hold no symbolic links, so a folder with links needs [FolderLinks.SKIP] or
 * [FolderLinks.FOLLOW] for them, and a cabinet drops folders. Others throw
 * [ArchiveUnsupportedException]; [folderEntries] gives the entries to hand to another writer,
 * or to these with other settings.
 *
 * What is kept: kotlinx-io tells a file from a folder and gives a file's size, and nothing
 * else, so entries carry no mode, owner or times unless [FolderArchiveOptions.customize] sets
 * them, and the writers write their zeros for them: the same folder gives the same bytes on
 * every run and platform. Files are read as they are written, a buffer at a time, never whole.
 * See [folderEntries] for the order, links, hard links and special files.
 *
 * [into] is written through a [FileRandomAccessSink], created or emptied first, and deleted
 * when the archiving fails or is cancelled. An [into] inside [folder] is left out of the
 * archive. [progress] hears the bytes of file data read so far against the total of the
 * files' sizes. Cancelling the calling coroutine stops the archiving before the next entry or
 * buffer.
 *
 * @throws ArchivePathException for a link that leads out of the folder or cannot be resolved,
 *   under [FolderLinks.RECORD], or a loop of followed folders.
 * @throws ArchiveIOException if [folder] is not a readable folder, or a file cannot be read or
 *   [into] written.
 * @throws ArchiveUnsupportedException for a format this function does not write, a
 *   compression with ZIP, or a platform without a file system (a browser, WASI).
 * @throws ArchiveException when the writer refuses an entry: a name the format cannot hold,
 *   or, when [ArchiveWriteOptions.strict], metadata it would drop; or a file whose size changed
 *   while it was read.
 * @throws kotlinx.coroutines.CancellationException when the calling coroutine is cancelled.
 */
@Throws(ArchiveException::class, CancellationException::class)
@JvmOverloads
public suspend fun archive(
    folder: Path,
    into: Path,
    format: ArchiveFormat,
    options: FolderArchiveOptions = FolderArchiveOptions.DEFAULT,
    progress: ProgressSink? = null,
    fileSystem: FileSystem = SystemFileSystem,
): Int {
    if (format in WHOLE_IMAGE_FORMATS || format == ArchiveFormat.ZIP) {
        if (options.compression != null) {
            throw ArchiveUnsupportedException("$format compresses its own data; set a method with customize instead of a compression")
        }
    }
    val context = currentCoroutineContext()
    val reading = Reading(fileSystem, context, progress)
    val entries = walk(folder, options, fileSystem, reading, exclude = into)
    reading.total = entries.sumOf { it.size }
    var sink: RandomAccessSink? = null
    try {
        val file = FileRandomAccessSink(into.toString())
        sink = file
        write(file, format, options, entries, context)
        sink = null
        file.close()
    } catch (error: Throwable) {
        try {
            sink?.close()
        } catch (again: Throwable) {
            error.addSuppressed(again)
        }
        try {
            fileSystem.delete(into, mustExist = false)
        } catch (again: Throwable) {
            error.addSuppressed(again)
        }
        throw error
    } finally {
        reading.closeAll()
    }
    return entries.size
}

/**
 * The entries [archive] writes for [folder], to give to any writer that takes [EntrySpec]s.
 * Each file's data is a [ByteSource] opened on the file when first read and closed at its end,
 * so each entry can be written once; its size is the file's size when listed.
 *
 * Order: each folder's children sorted by name (by UTF-16 code unit, so the same on every
 * platform), a folder before its contents, depth first: `a`, `a/b`, `a/c`, `b`.
 *
 * Symbolic links follow [FolderArchiveOptions.links]. kotlinx-io cannot read a link's text, so
 * a link is found by resolving it and its target is stored as the path from the link to where
 * it resolves (`dir/link -> ../file`), with any chain of links followed to its end; a link
 * that resolves out of the folder, or not at all (a dangling link), is refused under
 * [FolderLinks.RECORD]. Each recorded target passes [PathGuard.resolveLink], as [extract]
 * checks it. Hard links are not seen as links: each name is archived as a file of its own.
 * Devices, FIFOs and sockets are left out, as [extract] skips them.
 *
 * @throws ArchivePathException as [archive] describes.
 * @throws ArchiveIOException if [folder] is not a readable folder.
 * @throws ArchiveUnsupportedException on a platform without a file system (a browser, WASI).
 */
@Throws(ArchiveException::class)
@JvmOverloads
public fun folderEntries(
    folder: Path,
    options: FolderArchiveOptions = FolderArchiveOptions.DEFAULT,
    fileSystem: FileSystem = SystemFileSystem,
): List<EntrySpec> = walk(folder, options, fileSystem, Reading(fileSystem, null, null), exclude = null)

/** The file sources of one archiving: progress, cancellation, and closing what is still open. */
private class Reading(val fileSystem: FileSystem, val context: CoroutineContext?, val progress: ProgressSink?) {
    var total = -1L
    var done = 0L
    private val open = LinkedHashSet<FileData>()

    fun opened(data: FileData) {
        open += data
    }

    fun closed(data: FileData) {
        open -= data
    }

    fun read(count: Int) {
        done += count
        progress?.progress(done, total)
    }

    fun closeAll() {
        for (data in open.toList()) data.close()
    }
}

/** A file's data, opened at the first read and closed at its end. */
private class FileData(private val path: Path, private val reading: Reading) : ByteSource {
    private var source: RawSource? = null
    private var ended = false
    private val buffer = Buffer()

    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (ended) return -1
        if (length == 0) return 0
        reading.context?.ensureActive()
        try {
            val raw = source ?: reading.fileSystem.source(path).also { source = it; reading.opened(this) }
            if (buffer.size == 0L && raw.readAtMostTo(buffer, maxOf(length, 8192).toLong()) < 0) {
                close()
                ended = true
                return -1
            }
            val n = buffer.readAtMostTo(into, offset, offset + minOf(length.toLong(), buffer.size).toInt())
            reading.read(n)
            return n
        } catch (error: IOException) {
            close()
            throw ArchiveIOException("reading $path failed: ${error.message}", error)
        }
    }

    fun close() {
        val open = source ?: return
        source = null
        reading.closed(this)
        try {
            open.close()
        } catch (_: IOException) {
            // Everything was read or the archiving failed already.
        }
    }
}

private fun walk(folder: Path, options: FolderArchiveOptions, fileSystem: FileSystem, reading: Reading, exclude: Path?): List<EntrySpec> {
    val root = try {
        fileSystem.resolve(folder)
    } catch (error: IOException) {
        throw ArchiveIOException("cannot open the folder $folder: ${error.message}", error)
    } catch (error: UnsupportedOperationException) {
        // kotlinx-io in a browser or on WASI has no file system to walk.
        throw ArchiveUnsupportedException("archive: this platform has no file system to read $folder", cause = error)
    }
    if (fileSystem.metadataOrNull(root)?.isDirectory != true) {
        throw ArchiveIOException("$folder is not a folder", IllegalArgumentException("not a folder: $folder"))
    }
    val excluded = exclude?.let { if (fileSystem.exists(it)) runCatching { fileSystem.resolve(it).toString() }.getOrNull() else null }
    val out = ArrayList<EntrySpec>()
    Walk(fileSystem, options, reading, root.toString(), excluded, out).folder(root, root, "", setOf(root.toString()))
    return out
}

private class Walk(
    val fileSystem: FileSystem,
    val options: FolderArchiveOptions,
    val reading: Reading,
    val root: String,
    val excluded: String?,
    val out: MutableList<EntrySpec>,
) {
    /** Add the children of [dir], which resolves to [real], under the archive path [prefix]. */
    fun folder(dir: Path, real: Path, prefix: String, ancestors: Set<String>) {
        reading.context?.ensureActive()
        val children = try {
            fileSystem.list(dir)
        } catch (error: IOException) {
            throw ArchiveIOException("cannot list $dir: ${error.message}", error)
        }
        for (child in children.sortedBy { it.name }) {
            val name = prefix + child.name
            val resolved = try {
                fileSystem.resolve(child)
            } catch (_: IOException) {
                null
            }
            // kotlinx-io reads no link: a child that resolves elsewhere than its own place is one.
            val isLink = resolved == null || resolved.toString() != Path(real, child.name).toString()
            if (resolved != null && resolved.toString() == excluded) continue
            if (isLink) {
                when (options.links) {
                    FolderLinks.SKIP -> continue
                    FolderLinks.RECORD, FolderLinks.FOLLOW_OUTSIDE -> {
                        if (resolved == null) throw ArchivePathException("the link '$name' cannot be resolved; it is left out only with FolderLinks.SKIP", name)
                        val inside = within(resolved.toString())
                        if (inside != null) {
                            link(child, name, inside)
                            continue
                        }
                        if (options.links == FolderLinks.RECORD) {
                            throw ArchivePathException("the link '$name' leads out of the folder, to $resolved", name)
                        }
                    }
                    FolderLinks.FOLLOW -> if (resolved == null) throw ArchivePathException("the link '$name' cannot be resolved", name)
                }
            }
            val target = resolved!!
            val metadata = fileSystem.metadataOrNull(target) ?: continue // gone since listing
            when {
                metadata.isDirectory -> {
                    val key = target.toString()
                    if (key in ancestors) throw ArchivePathException("the folder '$name' is a link to a folder that holds it", name)
                    add(child, name) { type = EntryType.DIRECTORY }
                    folder(child, target, "$name/", ancestors + key)
                }
                metadata.isRegularFile -> {
                    val size = metadata.size
                    add(child, name) { data(FileData(child, reading), size) }
                }
                // Devices, FIFOs and sockets: never archived, as extract never creates them.
                else -> {}
            }
        }
    }

    /** The path of [resolved] below the root with `/` separators, "" for the root, or null outside it. */
    fun within(resolved: String): String? {
        if (resolved == root) return ""
        val base = if (root.endsWith(SystemPathSeparator)) root else root + SystemPathSeparator
        if (!resolved.startsWith(base)) return null
        return resolved.substring(base.length).replace(SystemPathSeparator, '/')
    }

    /** A link at [name] to the root-relative [target], stored relative to the link's folder. */
    fun link(path: Path, name: String, target: String) {
        val from = name.split('/').dropLast(1)
        val to = if (target.isEmpty()) emptyList() else target.split('/')
        var common = 0
        while (common < from.size && common < to.size && from[common] == to[common]) common++
        val relative = (List(from.size - common) { ".." } + to.drop(common)).joinToString("/").ifEmpty { "." }
        check(PathGuard.resolveLink(name, relative) == target) { "link target $relative of $name does not resolve to $target" }
        add(path, name) { type = EntryType.SYMBOLIC_LINK; linkTarget = relative }
    }

    fun add(path: Path, name: String, configure: EntrySpec.Builder.() -> Unit) {
        val builder = EntrySpec.Builder(name).apply(configure)
        options.customize?.invoke(path, builder)
        out += builder.build()
    }
}

/** Formats written through their `writeEntries` to the file sink, which they seek in. */
private val WHOLE_IMAGE_FORMATS = setOf(ArchiveFormat.SEVEN_ZIP, ArchiveFormat.ISO9660, ArchiveFormat.SQUASHFS, ArchiveFormat.WIM, ArchiveFormat.CAB)

private fun write(file: RandomAccessSink, format: ArchiveFormat, options: FolderArchiveOptions, entries: List<EntrySpec>, context: CoroutineContext) {
    if (format in WHOLE_IMAGE_FORMATS) {
        context.ensureActive()
        // These writers resolve their methods through the registry; the umbrella's holds every one.
        val writeOptions = options.writeOptions.let { given ->
            if (given.codecs != null) given else ArchiveWriteOptions { strict = given.strict; codecs = Codecs.REGISTRY; comment = given.comment }
        }
        when (format) {
            ArchiveFormat.SEVEN_ZIP -> SevenZipWriter.writeEntries(entries, file, writeOptions)
            ArchiveFormat.ISO9660 -> IsoWriter.writeEntries(entries, file, IsoWriter.Options.DEFAULT, writeOptions)
            ArchiveFormat.WIM -> WimWriter.writeEntries(entries, file, WimWriter.Options.DEFAULT, writeOptions)
            ArchiveFormat.CAB -> CabWriter.writeEntries(entries, file, CabWriter.Options.DEFAULT, writeOptions)
            else -> SquashfsWriter.writeEntries(entries, file, SquashfsWriter.Settings.DEFAULT, writeOptions)
        }
        return
    }
    val buffered = BufferedSink(file.sinkAt(0))
    val session = options.compression?.let { codec ->
        options.compressionOptions?.let { codec.encoder(buffered, it) } ?: codec.encoder(buffered)
    }
    val out: ByteSink = session?.let { s -> ByteSink { bytes, offset, length -> s.write(bytes, offset, length) } } ?: buffered
    when (format) {
        ArchiveFormat.ZIP -> {
            val writer = ZipStreamWriter(out, options.writeOptions)
            for (entry in entries) {
                context.ensureActive()
                writer.put(entry)
            }
            writer.finish()
        }
        ArchiveFormat.TAR -> {
            val writer = TarStreamWriter(out, options.writeOptions)
            for (entry in entries) {
                context.ensureActive()
                writer.put(entry)
            }
            writer.finish()
        }
        ArchiveFormat.CPIO -> {
            val writer = CpioStreamWriter(out, options.cpioDialect)
            for (entry in entries) {
                context.ensureActive()
                val time = entry.lastModified?.epochSeconds ?: 0
                val uid = entry.uid ?: 0
                val gid = entry.gid ?: 0
                when (entry.type) {
                    EntryType.FILE -> writer.putFile(entry.name, entry.size, entry.openData(), entry.mode ?: 0x1A4, time, uid, gid)
                    EntryType.DIRECTORY -> writer.putDirectory(entry.name, entry.mode ?: 0x1ED, time, uid, gid)
                    EntryType.SYMBOLIC_LINK -> writer.putSymbolicLink(entry.name, entry.linkTarget!!, time, uid, gid)
                    else -> throw ArchiveUnsupportedException("cpio: a folder archive holds no ${entry.type}", entryName = entry.name)
                }
            }
            writer.finish()
        }
        else -> throw ArchiveUnsupportedException("archive: no folder writer for $format; write folderEntries(folder) with its writer")
    }
    session?.finish()
    buffered.flush()
}

/** Gathers small writes into 64 KiB ones, since each write to a file sink is a system call. */
private class BufferedSink(private val sink: ByteSink) : ByteSink {
    private val buffer = ByteArray(64 * 1024)
    private var used = 0

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length >= buffer.size) {
            flush()
            sink.write(bytes, offset, length)
            return
        }
        if (length > buffer.size - used) flush()
        bytes.copyInto(buffer, used, offset, offset + length)
        used += length
    }

    fun flush() {
        if (used == 0) return
        sink.write(buffer, 0, used)
        used = 0
    }
}
