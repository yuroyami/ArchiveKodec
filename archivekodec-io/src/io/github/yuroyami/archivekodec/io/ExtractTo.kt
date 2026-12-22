package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveReader
import io.github.yuroyami.archivekodec.archive.ArchiveTime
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
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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

    /**
     * Replace the file or link already there. The new file is written under a temporary name in
     * the same folder and then moved over the old one, so each name holds either the old file or
     * the whole new one, even when the process stops midway. A folder is never replaced.
     */
    REPLACE,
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

    /**
     * Give each file and folder the permission bits its entry holds, on by default as in `tar`
     * and `unzip`. Only the `0777` bits count, less the process's umask: setuid, setgid and
     * sticky bits never pass. When off, or for an entry without a mode, files are `0644` and
     * folders `0755`, less the umask. Windows has no such bits and ignores this.
     */
    @JvmField public val restorePermissions: Boolean = builder.restorePermissions

    /**
     * Set each written file's and folder's modification time from its entry, on by default as
     * in `tar` and `unzip`. A time the file system refuses is left as it is. Links keep the
     * time they are created.
     */
    @JvmField public val restoreTimes: Boolean = builder.restoreTimes

    /**
     * The most bytes all the entries together may write, [DEFAULT_MAX_TOTAL_BYTES] by default;
     * see [ArchiveReader.extract]. When the listed sizes already pass it, nothing is written.
     */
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

        /** See [ExtractOptions.restorePermissions]; initially true. */
        public var restorePermissions: Boolean = true

        /** See [ExtractOptions.restoreTimes]; initially true. */
        public var restoreTimes: Boolean = true

        /** See [ExtractOptions.maxTotalBytes]; initially [DEFAULT_MAX_TOTAL_BYTES]. */
        public var maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES

        /** @throws IllegalArgumentException if [maxTotalBytes] is negative. */
        @Throws(IllegalArgumentException::class)
        public fun build(): ExtractOptions = ExtractOptions(this)
    }

    /** Defaults and builder-style construction. */
    public companion object {
        /** The initial [ExtractOptions.maxTotalBytes]: 16 GiB. */
        public const val DEFAULT_MAX_TOTAL_BYTES: Long = 16L shl 30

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

/** One file, folder or link [extractTo] wrote. */
public class ExtractedFile internal constructor(
    /** The entry it came from. */
    public val entry: ArchiveEntry,
    /** Where it was written, relative to the destination, `/`-separated. */
    public val path: String,
) {
    override fun toString(): String = "ExtractedFile(path=$path)"
}

/** What [extractTo] did: what it wrote, and the entries it left out. */
public class ExtractedFiles internal constructor(
    /** Each folder, file and link written, in the order they were made. */
    public val written: List<ExtractedFile>,
    /** Entries left out: links when [ExtractOptions.symbolicLinks] is off, names taken under [NameCollision.SKIP], devices. */
    public val skipped: List<ArchiveEntry>,
)

/**
 * Extract [entries] into the existing folder [directory], creating files and folders under
 * it, and never anything outside it.
 *
 * Every name passes [PathGuard.sanitize], so absolute paths and `..` are refused, and each
 * component must be valid Unicode of at most [PortableNames.MAX_COMPONENT_BYTES] bytes. All
 * names are checked before the first folder is made. Files are created new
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
 * Permission bits and modification times are restored from the entries, unless
 * [ExtractOptions.restorePermissions] and [ExtractOptions.restoreTimes] turn that off. Folders
 * get theirs last, and a folder that was already there keeps its own. Owners, access times,
 * extended attributes and ACLs are not restored.
 *
 * Creation goes through `openat` and `O_NOFOLLOW` on Apple, Linux and Android native, through
 * `java.nio.file` without following links on the JVM and on Android 8 and later, through
 * `CREATE_NEW` with reparse points refused on Windows, and through Node's `fs` on Kotlin/JS.
 * Other processes changing [directory] while the extraction runs are outside what it guards
 * against on the platforms without `openat`.
 *
 * [limits], [progress], [passwords], [dispatcher] and cancellation work as for
 * [ArchiveReader.extract]. If an entry fails, the files written before it stay, and its own
 * partial file is deleted. [onWritten] hears of each folder, file and link once it is complete,
 * so a caller knows what was written even when the extraction fails later.
 *
 * @throws ArchivePathException for an unsafe or unportable name, a taken name under
 *   [NameCollision.FAIL], a folder in place of a file under [NameCollision.REPLACE], or a link
 *   in the way.
 * @throws ArchiveUnsupportedException where the platform has no file system (browsers, Wasm,
 *   Android before 8).
 * @throws ArchiveException for the reading, decoding and limit failures of [ArchiveReader.extract].
 */
@Throws(ArchiveException::class, CancellationException::class)
public suspend fun ArchiveReader.extractTo(
    directory: String,
    options: ExtractOptions = ExtractOptions.DEFAULT,
    entries: Collection<ArchiveEntry>? = null,
    limits: ArchiveLimits = this.limits,
    progress: ProgressSink? = null,
    passwords: PromptedPasswords? = null,
    dispatcher: CoroutineDispatcher = fileDispatcher,
    onWritten: ((ExtractedFile) -> Unit)? = null,
): ExtractedFiles {
    passwords?.promptIn(currentCoroutineContext())
    return withContext(dispatcher) {
        val tree = openSafeTree(directory)
        try {
            Extraction(this@extractTo, tree, options, onWritten).run(entries ?: entries(), limits, progress, passwords)
        } finally {
            tree.close()
        }
    }
}

private class Extraction(
    private val reader: ArchiveReader,
    private val tree: SafeTree,
    private val options: ExtractOptions,
    private val onWritten: ((ExtractedFile) -> Unit)?,
) {
    private val written = ArrayList<ExtractedFile>()
    private val skipped = ArrayList<ArchiveEntry>()

    /** A file being written: where it goes, and the temporary path it is written to until it is complete. */
    private class Current(val entry: ArchiveEntry, val path: List<String>, val temporary: List<String>?)

    /** The files open now: several when entries share their data. */
    private val current = ArrayList<Current>()

    /** Take [entry]'s file off [current]; by identity, since two entries may have equal metadata. */
    private fun take(entry: ArchiveEntry): Current? = current.firstOrNull { it.entry === entry }?.also { current -= it }

    suspend fun run(entries: Collection<ArchiveEntry>, limits: ArchiveLimits, progress: ProgressSink?, passwords: PromptedPasswords?): ExtractedFiles {
        val files = ArrayList<ArchiveEntry>()
        val folders = ArrayList<Pair<ArchiveEntry, List<String>>>()
        val links = ArrayList<Pair<ArchiveEntry, List<String>>>()
        val paths = HashMap<ArchiveEntry, List<String>>()
        for (entry in entries) {
            when {
                entry.isDirectory -> if (!PathGuard.isRootDirectory(entry.name, true)) folders += entry to path(entry)
                entry.isSymbolicLink -> if (options.symbolicLinks) links += entry to path(entry) else skipped += entry
                entry.type == EntryType.FILE || entry.isHardLink -> {
                    paths[entry] = path(entry)
                    files += entry
                }
                else -> skipped += entry
            }
        }
        // A folder before what it holds, so its own entry gives its mode.
        val made = ArrayList<Pair<ArchiveEntry, List<String>>>()
        for (folder in folders.sortedBy { it.second.size }) {
            val (entry, path) = folder
            if (tree.directory(path, entry.name, (mode(entry) ?: FOLDER_MODE) or OWNER_BITS)) made += folder
            written(entry, path)
        }
        reader.extractEach(
            files, limits, progress, passwords, options.maxTotalBytes,
            onFailure = { entry, _ ->
                take(entry)?.let { tree.delete(it.temporary ?: it.path) }
            },
            onDone = { entry ->
                val done = take(entry)
                if (done != null) {
                    if (done.temporary != null) {
                        try {
                            tree.replace(done.temporary, done.path, entry.name)
                        } catch (error: Throwable) {
                            tree.delete(done.temporary)
                            throw error
                        }
                    }
                    written(entry, done.path)
                }
            },
        ) { entry -> create(entry, paths.getValue(entry)) }
        for ((entry, path) in links) createLink(entry, path, limits, passwords)
        for ((entry, path) in made.asReversed()) {
            val mode = mode(entry)?.takeIf { it and OWNER_BITS != OWNER_BITS }
            val time = if (options.restoreTimes) entry.lastModified else null
            if (mode != null || time != null) tree.finishFolder(path, mode, time)
        }
        return ExtractedFiles(written, skipped)
    }

    private fun written(entry: ArchiveEntry, path: List<String>) {
        val file = ExtractedFile(entry, path.joinToString("/"))
        written += file
        onWritten?.invoke(file)
    }

    /** The permission bits to give [entry], or null for the defaults. Formats write 0 for a mode they do not know. */
    private fun mode(entry: ArchiveEntry): Int? =
        if (options.restorePermissions) entry.unixMode?.and(PERMISSION_BITS)?.takeIf { it != 0 } else null

    private fun path(entry: ArchiveEntry): List<String> {
        var path = PathGuard.sanitize(entry.name)
        if (path.hasLoneSurrogate()) throw ArchivePathException("'${entry.name}' holds half of a surrogate pair, which no file name can", entry.name)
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

    /** Create [entry]'s file at [path] under the collision policy, or return null to skip it. */
    private fun create(entry: ArchiveEntry, path: List<String>): RawSink? {
        tree.directory(path.dropLast(1), entry.name, FOLDER_MODE)
        val mode = mode(entry) ?: FILE_MODE
        var at = path
        var temporary: List<String>? = null
        val file = tree.createFile(path, entry.name, mode) ?: when (options.collisions) {
            NameCollision.FAIL -> throw taken(path, entry)
            NameCollision.SKIP -> {
                skipped += entry
                return null
            }
            NameCollision.RENAME -> freeName(path, entry) { candidate ->
                tree.createFile(candidate, entry.name, mode)?.also { at = candidate }
            }
            NameCollision.REPLACE -> temporaryName(path, entry) { candidate ->
                tree.createFile(candidate, entry.name, mode)?.also { temporary = candidate }
            }
        }
        current += Current(entry, at, temporary)
        return FileSink(at.joinToString("/"), file, if (options.restoreTimes) entry.lastModified else null)
    }

    private fun taken(path: List<String>, entry: ArchiveEntry) = ArchivePathException("'${path.joinToString("/")}' already exists", entry.name)

    /** What [create] gives for the first of `name (1).ext`, `name (2).ext`, ... it accepts. */
    private inline fun <T : Any> freeName(path: List<String>, entry: ArchiveEntry, create: (List<String>) -> T?): T {
        val name = path.last()
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        for (n in 1..9999) create(path.dropLast(1) + renamed(name, dot, " ($n)"))?.let { return it }
        throw ArchivePathException("no free name for '${path.joinToString("/")}'", entry.name)
    }

    /** What [create] gives for a new hidden name beside [path], random so that no other writer picks it. */
    private inline fun <T : Any> temporaryName(path: List<String>, entry: ArchiveEntry, create: (List<String>) -> T?): T {
        repeat(16) { create(path.dropLast(1) + temporaryFileName())?.let { return it } }
        throw ArchivePathException("no free temporary name beside '${path.joinToString("/")}'", entry.name)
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

    private suspend fun createLink(entry: ArchiveEntry, path: List<String>, limits: ArchiveLimits, passwords: PromptedPasswords?) {
        currentCoroutineContext().ensureActive()
        val target = reader.linkTarget(entry, limits, passwords)
        val resolved = PathGuard.resolveLink(entry.name, target)
        if (resolved.hasLoneSurrogate()) throw ArchivePathException("the target of the link '${entry.name}' holds half of a surrogate pair", entry.name)
        tree.directory(path.dropLast(1), entry.name, FOLDER_MODE)
        // The stored text is replaced by the path it resolves to, written from the link's own
        // folder: its `..` steps only climb real folders this extraction made or found.
        val from = path.dropLast(1)
        val to = if (resolved.isEmpty()) emptyList() else resolved.split('/')
        var common = 0
        while (common < from.size && common < to.size && from[common] == to[common]) common++
        val relative = (List(from.size - common) { ".." } + to.drop(common)).joinToString("/").ifEmpty { "." }
        fun link(at: List<String>): List<String>? = if (tree.symlink(at, relative, entry.name)) at else null
        val at = link(path) ?: when (options.collisions) {
            NameCollision.FAIL -> throw taken(path, entry)
            NameCollision.SKIP -> {
                skipped += entry
                return
            }
            NameCollision.RENAME -> freeName(path, entry, ::link)
            NameCollision.REPLACE -> {
                val temporary = temporaryName(path, entry, ::link)
                try {
                    tree.replace(temporary, path, entry.name)
                } catch (error: Throwable) {
                    tree.delete(temporary)
                    throw error
                }
                path
            }
        }
        written(entry, at)
    }

    private companion object {
        const val PERMISSION_BITS = 0x1FF // 0777
        const val OWNER_BITS = 0x1C0 // 0700
        const val FILE_MODE = 0x1A4 // 0644
        const val FOLDER_MODE = 0x1ED // 0755
    }
}

/** A hidden file name nothing else uses, for a file that is moved into place when complete. */
internal fun temporaryFileName(): String = ".archivekodec-" + Random.nextLong().toULong().toString(16).padStart(16, '0') + ".tmp"

/** Whether this holds half of a UTF-16 surrogate pair, which has no UTF-8 form and so names no file. */
private fun String.hasLoneSurrogate(): Boolean {
    var i = 0
    while (i < length) {
        val ch = this[i]
        if (ch.isLowSurrogate()) return true
        if (ch.isHighSurrogate()) {
            if (i + 1 == length || !this[i + 1].isLowSurrogate()) return true
            i++
        }
        i++
    }
    return false
}

private const val CHUNK = 64L * 1024

/** Sequential writes to a [WritableFile], which gets the time [modified] when it is closed. */
private class FileSink(private val name: String, private val file: WritableFile, private val modified: ArchiveTime?) : RawSink {
    private var at = 0L
    private var chunk = ByteArray(0)

    override fun write(source: Buffer, byteCount: Long) {
        var left = byteCount
        // As large as the writes need, so that a small file costs a small buffer.
        if (chunk.size < minOf(left, CHUNK)) chunk = ByteArray(minOf(left, CHUNK).toInt())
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
            if (modified != null) file.setModified(modified)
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
     * Make the folder [path] with [mode] less the umask, and the missing folders above it. A
     * component that exists must be a real folder, not a link or a file. Returns whether [path]
     * itself was made.
     * @throws ArchivePathException naming [entryName] otherwise.
     */
    fun directory(path: List<String>, entryName: String, mode: Int): Boolean

    /**
     * Create [path] as a new empty file with [mode] less the umask, its folder already made, and
     * open it; null when the name is taken.
     */
    fun createFile(path: List<String>, entryName: String, mode: Int): WritableFile?

    /** Create [path] as a symbolic link to [target]; false when the name is taken. */
    fun symlink(path: List<String>, target: String, entryName: String): Boolean

    /**
     * Move the file or link [from] over [to] in the same folder, in one step.
     * @throws ArchivePathException naming [entryName] when [to] is a folder.
     */
    fun replace(from: List<String>, to: List<String>, entryName: String)

    /** Take from the folder [path] the permission bits [mode] lacks, and set its time; what the file system refuses is left. */
    fun finishFolder(path: List<String>, mode: Int?, modified: ArchiveTime?)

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
