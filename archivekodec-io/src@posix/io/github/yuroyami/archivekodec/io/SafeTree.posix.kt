package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.security.ArchivePathException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.EEXIST
import platform.posix.ELOOP
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_DIRECTORY
import platform.posix.O_EXCL
import platform.posix.O_NOFOLLOW
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.errno
import platform.posix.open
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

    /** Open the folder [path] below the root, creating each missing component when [create]. */
    private fun openFolder(path: List<String>, entryName: String, create: Boolean): Int {
        var at = root
        try {
            for ((index, component) in path.withIndex()) {
                var next = atOpen(at, component, O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
                if (next < 0 && errno == ENOENT && create) {
                    if (atMkdir(at, component, 0x1ED) != 0 && errno != EEXIST) {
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
        val folder = openFolder(path.dropLast(1), entryName, create = false)
        try {
            return action(folder, path.last())
        } finally {
            if (folder != root) platform.posix.close(folder)
        }
    }

    override fun directory(path: List<String>, entryName: String) {
        val folder = openFolder(path, entryName, create = true)
        if (folder != root) platform.posix.close(folder)
    }

    override fun createFile(path: List<String>, entryName: String): WritableFile? = inFolder(path, entryName) { folder, name ->
        // rw-r--r-- before the umask. With O_CREAT | O_EXCL a link in the name's place is EEXIST.
        val fd = atOpen(folder, name, O_WRONLY or O_CREAT or O_EXCL or O_NOFOLLOW or O_CLOEXEC, 0x1A4)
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
