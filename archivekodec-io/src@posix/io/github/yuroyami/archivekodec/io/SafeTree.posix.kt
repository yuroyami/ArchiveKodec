package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.security.ArchivePathException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.EEXIST
import platform.posix.EISDIR
import platform.posix.ELOOP
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.ENOTEMPTY
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_DIRECTORY
import platform.posix.O_EXCL
import platform.posix.O_NOFOLLOW
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.errno
import platform.posix.fstat
import platform.posix.open
import platform.posix.stat
import platform.posix.strerror

@OptIn(ExperimentalForeignApi::class)
internal actual fun openSafeTree(directory: String): SafeTree {
    // The root itself may be a link the caller chose; nothing below it is followed.
    val fd = open(directory, O_RDONLY or O_DIRECTORY or O_CLOEXEC)
    if (fd < 0) throw ArchiveIOException("cannot open the folder $directory: ${message(errno)}", IllegalStateException("errno $errno"))
    return PosixSafeTree(fd)
}

/** `openat`: a descriptor, or -1 with errno set. */
internal expect fun atOpen(folder: Int, name: String, flags: Int, mode: Int = 0): Int

/** `mkdirat`: 0, or -1 with errno set. */
internal expect fun atMkdir(folder: Int, name: String, mode: Int): Int

/** `symlinkat`: 0, or -1 with errno set. */
internal expect fun atSymlink(target: String, folder: Int, name: String): Int

/** `renameat` within one folder: 0, or -1 with errno set. */
internal expect fun atRename(folder: Int, from: String, to: String): Int

/** `fchmod`: 0, or -1 with errno set. */
internal expect fun changeMode(fd: Int, mode: Int): Int

/** `futimens` with one time for both access and modification: 0, or -1 with errno set. */
internal expect fun changeTime(fd: Int, seconds: Long, nanoseconds: Int): Int

/** `unlinkat` of a file: 0, or -1 with errno set. */
internal expect fun atUnlink(folder: Int, name: String): Int

@OptIn(ExperimentalForeignApi::class)
private fun message(error: Int): String = strerror(error)?.toKString() ?: "errno $error"

/**
 * [SafeTree] through `openat`: every folder is opened relative to the one above it with
 * `O_NOFOLLOW`, so a link anywhere below the root is refused, and a folder renamed or replaced
 * by another process cannot redirect a write outside the root.
 */
@OptIn(ExperimentalForeignApi::class)
private class PosixSafeTree(private val root: Int) : SafeTree {
    override val isWindows: Boolean get() = false

    /** Whether the last [openFolder] made the last component of its path. */
    private var made = false

    /**
     * Open the folder [path] below the root. With a [mode], missing components are created: the
     * last with it, the ones above as rwxr-xr-x, both less the umask.
     */
    private fun openFolder(path: List<String>, entryName: String, mode: Int? = null): Int {
        var at = root
        made = false
        try {
            for ((index, component) in path.withIndex()) {
                var next = atOpen(at, component, O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
                if (next < 0 && errno == ENOENT && mode != null) {
                    val last = index == path.size - 1
                    if (atMkdir(at, component, if (last) mode else 0x1ED) == 0) {
                        made = last
                    } else if (errno != EEXIST) {
                        throw ArchiveIOException("cannot create '${path.take(index + 1).joinToString("/")}': ${message(errno)}", IllegalStateException("errno $errno"))
                    }
                    next = atOpen(at, component, O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
                }
                if (next < 0) {
                    val error = errno
                    val where = path.take(index + 1).joinToString("/")
                    if (error == ELOOP || error == ENOTDIR) throw ArchivePathException("'$entryName' needs '$where' to be a folder, and it is a link or a file", entryName)
                    throw ArchiveIOException("cannot open '$where': ${message(error)}", IllegalStateException("errno $error"))
                }
                if (at != root) platform.posix.close(at)
                at = next
            }
        } catch (error: Throwable) {
            if (at != root) platform.posix.close(at)
            throw error
        }
        return at
    }

    private inline fun <T> inFolder(path: List<String>, entryName: String, action: (Int, String) -> T): T {
        val folder = openFolder(path.dropLast(1), entryName)
        try {
            return action(folder, path.last())
        } finally {
            if (folder != root) platform.posix.close(folder)
        }
    }

    override fun directory(path: List<String>, entryName: String, mode: Int): Boolean {
        val folder = openFolder(path, entryName, mode)
        if (folder != root) platform.posix.close(folder)
        return made
    }

    override fun createFile(path: List<String>, entryName: String, mode: Int): WritableFile? = inFolder(path, entryName) { folder, name ->
        // With O_CREAT | O_EXCL a link in the name's place is EEXIST.
        val fd = atOpen(folder, name, O_WRONLY or O_CREAT or O_EXCL or O_NOFOLLOW or O_CLOEXEC, mode)
        if (fd < 0) {
            val error = errno
            if (error == EEXIST) return@inFolder null
            throw ArchiveIOException("cannot create '${path.joinToString("/")}': ${message(error)}", IllegalStateException("errno $error"))
        }
        PosixWritableFile(fd, 0)
    }

    override fun symlink(path: List<String>, target: String, entryName: String): Boolean = inFolder(path, entryName) { folder, name ->
        if (atSymlink(target, folder, name) == 0) return@inFolder true
        val error = errno
        if (error == EEXIST) return@inFolder false
        throw ArchiveIOException("cannot create the link '${path.joinToString("/")}': ${message(error)}", IllegalStateException("errno $error"))
    }

    override fun replace(from: List<String>, to: List<String>, entryName: String) = inFolder(to, entryName) { folder, name ->
        if (atRename(folder, from.last(), name) != 0) {
            val error = errno
            if (error == EISDIR || error == ENOTEMPTY || error == EEXIST || error == ENOTDIR) {
                throw ArchivePathException("'${to.joinToString("/")}' is a folder, which a file does not replace", entryName)
            }
            throw ArchiveIOException("cannot replace '${to.joinToString("/")}': ${message(error)}", IllegalStateException("errno $error"))
        }
    }

    override fun finishFolder(path: List<String>, mode: Int?, modified: ArchiveTime?) {
        val folder = openFolder(path, path.last())
        try {
            if (modified != null) changeTime(folder, modified.epochSeconds, modified.nanoseconds)
            if (mode != null) memScoped {
                val info = alloc<stat>()
                if (fstat(folder, info.ptr) == 0) changeMode(folder, info.st_mode.toInt() and mode)
            }
        } finally {
            if (folder != root) platform.posix.close(folder)
        }
    }

    override fun delete(path: List<String>) {
        try {
            inFolder(path, "") { folder, name -> atUnlink(folder, name) }
        } catch (_: Exception) {
            // Best effort: the failure being reported is the one that matters.
        }
    }

    override fun close() {
        platform.posix.close(root)
    }
}
