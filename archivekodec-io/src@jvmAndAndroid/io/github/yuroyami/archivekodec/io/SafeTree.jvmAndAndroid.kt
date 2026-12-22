package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.ArchivePathException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.DateTimeException
import java.time.Instant

internal actual fun openSafeTree(directory: String): SafeTree {
    // java.nio.file arrived in Android 8 (API 26); before it there is no way to create a file
    // without following a link, so extractTo refuses rather than guard less.
    try {
        Class.forName("java.nio.file.Files")
    } catch (_: ClassNotFoundException) {
        throw ArchiveUnsupportedException("extractTo needs java.nio.file, which Android has from version 8 (API 26)")
    }
    return NioSafeTree.open(directory)
}

/** [SafeTree] over java.nio.file, never following a link below the root. */
private class NioSafeTree(private val root: Path) : SafeTree {
    override val isWindows: Boolean = File.separatorChar == '\\'

    /** Whether permission bits can be set here; not on Windows. */
    private val hasModes: Boolean = "posix" in root.fileSystem.supportedFileAttributeViews()

    private fun resolve(path: List<String>, entryName: String = path.last()): Path = try {
        var at = root
        for (component in path) at = at.resolve(component)
        at
    } catch (error: InvalidPathException) {
        throw ArchivePathException("'$entryName' is not a name this file system can hold: ${error.reason}", entryName)
    }

    /** What makes a file or folder with [mode] less the umask, in one step with its creation. */
    private fun attributes(mode: Int): Array<FileAttribute<*>> =
        if (hasModes) arrayOf(PosixFilePermissions.asFileAttribute(permissions(mode))) else emptyArray()

    private fun permissions(mode: Int): Set<PosixFilePermission> =
        PERMISSIONS.filterIndexedTo(HashSet()) { index, _ -> mode and (0x100 ushr index) != 0 }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    } catch (error: IOException) {
        throw ArchiveIOException("cannot inspect $path: ${error.message}", error)
    }

    private fun requireFolder(path: Path, attributes: BasicFileAttributes, entryName: String) {
        // A Windows junction reads as "other", neither a link nor a plain folder: refused too.
        if (attributes.isSymbolicLink || attributes.isOther || !attributes.isDirectory) {
            val what = if (attributes.isSymbolicLink || attributes.isOther) "a link" else "a file"
            throw ArchivePathException("'$entryName' needs '${root.relativize(path)}' to be a folder, and it is $what", entryName)
        }
    }

    override fun directory(path: List<String>, entryName: String, mode: Int): Boolean {
        var made = false
        for (index in path.indices) {
            val at = resolve(path.subList(0, index + 1), entryName)
            made = false
            var found = attributes(at)
            if (found == null) {
                try {
                    // rwxr-xr-x for the folders above, which have no entry to say otherwise.
                    Files.createDirectory(at, *attributes(if (index == path.size - 1) mode else 0x1ED))
                    made = true
                    continue
                } catch (_: FileAlreadyExistsException) {
                    found = attributes(at) ?: throw ArchivePathException("'$entryName': '${root.relativize(at)}' keeps changing", entryName)
                } catch (error: IOException) {
                    throw ArchiveIOException("cannot create $at: ${error.message}", error)
                }
            }
            requireFolder(at, found, entryName)
        }
        return made
    }

    override fun createFile(path: List<String>, entryName: String, mode: Int): WritableFile? {
        val at = resolve(path, entryName)
        val channel = try {
            FileChannel.open(at, NEW_FILE, *attributes(mode))
        } catch (_: FileAlreadyExistsException) {
            return null
        } catch (error: IOException) {
            throw ArchiveIOException("cannot create $at: ${error.message}", error)
        }
        return ChannelFile(channel, at)
    }

    override fun symlink(path: List<String>, target: String, entryName: String): Boolean {
        val at = resolve(path, entryName)
        return try {
            Files.createSymbolicLink(at, Paths.get(if (isWindows) target.replace('/', '\\') else target))
            true
        } catch (error: InvalidPathException) {
            throw ArchivePathException("the target of the link '$entryName' is not a name this file system can hold: ${error.reason}", entryName)
        } catch (_: FileAlreadyExistsException) {
            false
        } catch (_: UnsupportedOperationException) {
            throw ArchiveUnsupportedException("this file system has no symbolic links, so '$entryName' cannot be created")
        } catch (error: IOException) {
            throw ArchiveIOException("cannot create the link $at: ${error.message}", error)
        }
    }

    override fun replace(from: List<String>, to: List<String>, entryName: String) {
        val at = resolve(to, entryName)
        try {
            Files.move(resolve(from), at, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (error: IOException) {
            if (attributes(at)?.isDirectory == true) {
                throw ArchivePathException("'${to.joinToString("/")}' is a folder, which a file does not replace", entryName)
            }
            throw ArchiveIOException("cannot replace $at: ${error.message}", error)
        }
    }

    override fun finishFolder(path: List<String>, mode: Int?, modified: ArchiveTime?) {
        val at = resolve(path)
        if (modified != null) setTime(at, modified)
        if (mode == null || !hasModes) return
        try {
            val view = Files.getFileAttributeView(at, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            view.setPermissions(view.readAttributes().permissions() intersect permissions(mode))
        } catch (_: IOException) {
            // Best effort, as for the time.
        }
    }

    override fun delete(path: List<String>) {
        try {
            Files.deleteIfExists(resolve(path))
        } catch (_: IOException) {
            // Best effort: the failure being reported is the one that matters.
        }
    }

    override fun close() {}

    companion object {
        /** From the owner's read bit, 0400, down to the execute bit of others, 0001. */
        private val PERMISSIONS = listOf(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE,
        )

        private val NEW_FILE: Set<OpenOption> = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)

        fun open(directory: String): NioSafeTree {
            val root = try {
                Paths.get(directory).toRealPath()
            } catch (error: IOException) {
                throw ArchiveIOException("cannot open the folder $directory: ${error.message}", error)
            }
            if (!Files.isDirectory(root)) throw ArchiveIOException("$directory is not a folder", IllegalArgumentException(directory))
            return NioSafeTree(root)
        }
    }
}

/** Set the modification time of [path] itself, not of what a link points to; a refusal leaves it as it is. */
private fun setTime(path: Path, time: ArchiveTime) {
    try {
        val value = FileTime.from(Instant.ofEpochSecond(time.epochSeconds, time.nanoseconds.toLong()))
        Files.getFileAttributeView(path, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS).setTimes(value, null, null)
    } catch (_: IOException) {
        // Best effort: every byte is written, and some file systems keep no such time.
    } catch (_: DateTimeException) {
        // A time past what java.time can hold.
    }
}

private class ChannelFile(private val channel: FileChannel, private val path: Path) : WritableFile {
    private var modified: ArchiveTime? = null

    override val size: Long get() = channel.size()

    override fun writeAt(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        val buffer = ByteBuffer.wrap(bytes, from, length)
        var at = offset
        while (buffer.hasRemaining()) at += channel.write(buffer, at)
    }

    override fun truncate(size: Long) {
        channel.truncate(size)
    }

    override fun setModified(time: ArchiveTime) {
        modified = time
    }

    override fun close() {
        channel.close()
        modified?.let { setTime(path, it) }
    }
}
