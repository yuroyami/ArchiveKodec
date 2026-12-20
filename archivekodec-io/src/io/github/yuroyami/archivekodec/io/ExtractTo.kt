package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.security.ArchivePathException
import io.github.yuroyami.archivekodec.security.PathGuard
import io.github.yuroyami.archivekodec.security.PortableNames
import kotlin.coroutines.cancellation.CancellationException
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.RawSink

/** What [extractTo] does when an entry's name is taken in the destination. */
public enum class NameCollision {
    /** Stop with an [ArchivePathException] naming the entry. */
    FAIL,

    /** Leave the existing file and go on without the entry. */
    SKIP,

    /** Write the entry under a free name: `name (1).ext`, `name (2).ext` and so on. */
    RENAME,
}

/**
 * How [extractTo] writes an archive into a folder. The defaults are the safe choice for an
 * untrusted archive: nothing existing is overwritten, symbolic links are not created, and
 * names must be safe ([PathGuard.sanitize]) and no longer than 255 bytes a component.
 */
public class ExtractOptions private constructor(builder: Builder) {
    /** What to do when a name is taken, by an earlier entry or a file already there. */
    @JvmField public val collisions: NameCollision = builder.collisions

    /**
     * Refuse names that Windows cannot create ([PortableNames]) on every platform, so an
     * archive extracts the same way everywhere. On Windows they are always refused or escaped.
     */
    @JvmField public val portableNames: Boolean = builder.portableNames

    /** Write a name Windows cannot create under [PortableNames.escape] instead of refusing it. */
    @JvmField public val escapeNames: Boolean = builder.escapeNames

    /**
     * Create the archive's symbolic links, after every file, when each resolves inside the
     * destination ([PathGuard.resolveLink]). Off by default: links are skipped.
     */
    @JvmField public val symbolicLinks: Boolean = builder.symbolicLinks

    /** The most bytes all the entries together may write; see [ArchiveReader.extract]. */
    @JvmField public val maxTotalBytes: Long = builder.maxTotalBytes

    init {
        require(maxTotalBytes >= 0) { "extract options: maxTotalBytes must not be negative, not $maxTotalBytes" }
    }

    /** Settings for [ExtractOptions], initially the defaults. */
    public class Builder public constructor() {
        /** See [ExtractOptions.collisions]; initially [NameCollision.FAIL]. */
        public var collisions: NameCollision = NameCollision.FAIL

        /** See [ExtractOptions.portableNames]; initially false. */
        public var portableNames: Boolean = false

        /** See [ExtractOptions.escapeNames]; initially false. */
        public var escapeNames: Boolean = false

        /** See [ExtractOptions.symbolicLinks]; initially false. */
        public var symbolicLinks: Boolean = false

        /** See [ExtractOptions.maxTotalBytes]; initially no budget. */
        public var maxTotalBytes: Long = Long.MAX_VALUE

        /** @throws IllegalArgumentException if [maxTotalBytes] is negative. */
        @Throws(IllegalArgumentException::class)
        public fun build(): ExtractOptions = ExtractOptions(this)
    }

    /** Defaults and builder-style construction. */
    public companion object {
        /** Options from the defaults, for example `ExtractOptions { collisions = NameCollision.RENAME }`. */
        @Throws(IllegalArgumentException::class)
        @JvmStatic
        @JvmOverloads
        public operator fun invoke(configure: Builder.() -> Unit = {}): ExtractOptions = Builder().apply(configure).build()

        /** The defaults. */
        @JvmField
        public val DEFAULT: ExtractOptions = ExtractOptions()
    }
}

/** What [extractTo] did: each entry written, with the relative path it was written to, and the entries it left out. */
public class ExtractedFiles internal constructor(
    /** Each file, directory and link written, with its path relative to the destination, `/`-separated. */
    public val written: List<Pair<ArchiveEntry, String>>,
    /** Entries left out: links when [ExtractOptions.symbolicLinks] is off, names taken under [NameCollision.SKIP], devices. */
    public val skipped: List<ArchiveEntry>,
)

/**
 * Extract [entries] into the existing folder [directory], creating files and folders under
 * it, and never anything outside it.
 *
 * Every name passes [PathGuard.sanitize], so absolute paths and `..` are refused, and each
 * component must be at most [PortableNames.MAX_COMPONENT_BYTES] bytes. Files are created new
 * and exclusively, and no symbolic link is followed below [directory]: a folder in the path
 * that is a link, or a file name that exists, fails or is handled by
 * [ExtractOptions.collisions]. Since the file system itself reports a taken name, names that
 * collide only on it (`README` and `readme` on a case-insensitive volume, two Unicode
 * normalisations of one name on macOS) are caught the same way. Hard links are written as
 * copies of the member they name. Symbolic links are skipped unless
 * [ExtractOptions.symbolicLinks] asks for them; then they are created after every file, with
 * their target rewritten to the path [PathGuard.resolveLink] finds, so no link can lead out of
 * [directory] or redirect a later write. Devices, FIFOs and sockets are never created.
 *
 * Creation goes through `openat` and `O_NOFOLLOW` on Apple, Linux and Android native, through
 * `java.nio.file` without following links on the JVM and on Android 8 and later, through
 * `CREATE_NEW` with reparse points refused on Windows, and through Node's `fs` on Kotlin/JS.
 * Other processes changing [directory] while the extraction runs are outside what it guards
 * against on the platforms without `openat`.
 *
 * [limits], [progress], [passwords] and cancellation work as for [ArchiveReader.extract]. If
 * an entry fails, the files written before it stay, and its own partial file is deleted.
 *
 * @throws ArchivePathException for an unsafe or unportable name, a taken name under
 *   [NameCollision.FAIL], or a link in the way.
 * @throws ArchiveUnsupportedException where the platform has no file system (browsers, Wasm,
 *   Android before 8).
 * @throws ArchiveException for the reading, decoding and limit failures of [ArchiveReader.extract].
 */
@Throws(ArchiveException::class, CancellationException::class)
public suspend fun ArchiveReader.extractTo(
    directory: String,
    options: ExtractOptions = ExtractOptions.DEFAULT,
    entries: Collection<ArchiveEntry> = entries(),
    limits: ArchiveLimits = this.limits,
    progress: ProgressSink? = null,
    passwords: PromptedPasswords? = null,
): ExtractedFiles {
    val tree = openSafeTree(directory)
    try {
        return Extraction(this, tree, options).run(entries, limits, progress, passwords)
    } finally {
        tree.close()
    }
}

private class Extraction(private val reader: ArchiveReader, private val tree: SafeTree, private val options: ExtractOptions) {
    private val written = ArrayList<Pair<ArchiveEntry, String>>()
    private val skipped = ArrayList<ArchiveEntry>()
    private val links = ArrayList<Pair<ArchiveEntry, String>>()
    private val paths = HashMap<ArchiveEntry, List<String>>()

    suspend fun run(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, progress: ProgressSink?, passwords: PromptedPasswords?): ExtractedFiles {
        val files = ArrayList<ArchiveEntry>()
        for (entry in entries) {
            if (entry.isDirectory) {
                if (PathGuard.isRootDirectory(entry.name, true)) continue
                val path = path(entry)
                tree.directory(path, entry.name)
                written += entry to path.joinToString("/")
                continue
            }
            if (entry.isSymbolicLink) {
                if (options.symbolicLinks) links += entry to entry.name else skipped += entry
                continue
            }
            if (entry.type != EntryType.FILE && !entry.isHardLink) {
                skipped += entry
                continue
            }
            paths[entry] = path(entry)
            files += entry
        }
        var current: Pair<ArchiveEntry, List<String>>? = null
        reader.extract(files, limits, progress, passwords, maxTotalBytes = options.maxTotalBytes, onFailure = { entry, _ ->
            val open = current
            if (open != null && open.first === entry) tree.delete(open.second)
        }) { entry ->
            val (path, file) = create(entry) ?: return@extract DiscardingSink
            current = entry to path
            written += entry to path.joinToString("/")
            FileSink(path.joinToString("/"), file)
        }
        if (links.isNotEmpty()) createLinks(limits)
        return ExtractedFiles(written, skipped)
    }

    private fun path(entry: ArchiveEntry): List<String> {
        var path = PathGuard.sanitize(entry.name)
        val problem = PortableNames.problem(path)
        if (problem != null && (options.portableNames || tree.isWindows)) {
            if (!options.escapeNames) throw ArchivePathException("'${entry.name}' cannot be created on Windows: $problem", entry.name)
            path = PortableNames.escape(path)
        }
        val components = path.split('/')
        for (component in components) {
            if (component.encodeToByteArray().size > PortableNames.MAX_COMPONENT_BYTES) {
                throw ArchivePathException("'${entry.name}' has a component longer than ${PortableNames.MAX_COMPONENT_BYTES} bytes", entry.name)
            }
        }
        return components
    }

    /** Create [entry]'s file under the collision policy: its path and the open file, or null to skip it. */
    private fun create(entry: ArchiveEntry): Pair<List<String>, WritableFile>? {
        val path = paths.getValue(entry)
        tree.directory(path.dropLast(1), entry.name)
        tree.createFile(path, entry.name)?.let { return path to it }
        return when (options.collisions) {
            NameCollision.FAIL -> throw ArchivePathException("'${path.joinToString("/")}' already exists", entry.name)
            NameCollision.SKIP -> {
                skipped += entry
                null
            }
            NameCollision.RENAME -> {
                val name = path.last()
                val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
                for (n in 1..9999) {
                    val candidate = path.dropLast(1) + renamed(name, dot, " ($n)")
                    tree.createFile(candidate, entry.name)?.let { return candidate to it }
                }
                throw ArchivePathException("no free name for '${path.joinToString("/")}'", entry.name)
            }
        }
    }

    /**
     * [name] with [mark] before its extension at [dot], the stem shortened on a character
     * boundary so the result stays within [PortableNames.MAX_COMPONENT_BYTES] UTF-8 bytes.
     */
    private fun renamed(name: String, dot: Int, mark: String): String {
        val tail = mark + name.substring(dot)
        val budget = PortableNames.MAX_COMPONENT_BYTES - tail.encodeToByteArray().size
        var stem = name.substring(0, dot)
        while (stem.isNotEmpty() && stem.encodeToByteArray().size > budget) {
            stem = stem.substring(0, stem.length - if (stem.length >= 2 && stem[stem.length - 1].isLowSurrogate()) 2 else 1)
        }
        return stem + tail
    }

    private fun createLinks(limits: ArchiveLimits) {
        for ((entry, name) in links) {
            val target = entry.linkTarget ?: reader.read(entry, limits).decodeToString()
            val resolved = PathGuard.resolveLink(name, target)
            val path = path(entry)
            tree.directory(path.dropLast(1), entry.name)
            // The stored text is replaced by the path it resolves to, written from the link's own
            // folder: its `..` steps only climb real folders this extraction made or found.
            val from = path.dropLast(1)
            val to = if (resolved.isEmpty()) emptyList() else resolved.split('/')
            var common = 0
            while (common < from.size && common < to.size && from[common] == to[common]) common++
            val relative = (List(from.size - common) { ".." } + to.drop(common)).joinToString("/").ifEmpty { "." }
            if (tree.symlink(path, relative, entry.name)) {
                written += entry to path.joinToString("/")
            } else when (options.collisions) {
                NameCollision.FAIL -> throw ArchivePathException("'${path.joinToString("/")}' already exists", entry.name)
                else -> skipped += entry
            }
        }
    }
}

/** A sink for an entry whose name was taken under [NameCollision.SKIP]: its bytes go nowhere. */
private object DiscardingSink : RawSink {
    override fun write(source: Buffer, byteCount: Long) = source.skip(byteCount)
    override fun flush() {}
    override fun close() {}
}

/** Sequential writes to a [WritableFile]. */
private class FileSink(private val name: String, private val file: WritableFile) : RawSink {
    private var at = 0L
    private val chunk = ByteArray(64 * 1024)

    override fun write(source: Buffer, byteCount: Long) {
        var left = byteCount
        while (left > 0) {
            val n = source.readAtMostTo(chunk, 0, minOf(left, chunk.size.toLong()).toInt())
            if (n <= 0) break
            try {
                file.writeAt(at, chunk, 0, n)
            } catch (error: ArchiveIOException) {
                throw IOException("writing $name failed: ${error.message}", error)
            }
            at += n
            left -= n
        }
    }

    override fun flush() {}

    override fun close() {
        try {
            file.close()
        } catch (error: ArchiveIOException) {
            throw IOException("closing $name failed: ${error.message}", error)
        }
    }
}

/**
 * A destination folder in which entries are created without following symbolic links. Paths
 * are lists of components below it, already checked by [PathGuard.sanitize].
 */
internal interface SafeTree {
    /** Whether names follow Windows' rules here. */
    val isWindows: Boolean

    /**
     * Make the folder [path] and the folders above it. A component that exists must be a real
     * folder, not a link or a file.
     * @throws ArchivePathException naming [entryName] otherwise.
     */
    fun directory(path: List<String>, entryName: String)

    /** Create [path] as a new empty file, its folder already made, and open it; null when the name is taken. */
    fun createFile(path: List<String>, entryName: String): WritableFile?

    /** Create [path] as a symbolic link to [target]; false when the name is taken. */
    fun symlink(path: List<String>, target: String, entryName: String): Boolean

    /** Delete the file at [path], if it is there; for a partial file after a failure. */
    fun delete(path: List<String>)

    fun close()
}

/**
 * Open [directory], which must exist, as a [SafeTree].
 * @throws ArchiveIOException if it cannot be opened.
 * @throws ArchiveUnsupportedException where there is no file system.
 */
internal expect fun openSafeTree(directory: String): SafeTree
