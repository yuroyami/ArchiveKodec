package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.ArchivePathException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKStringFromUtf16
import platform.windows.CREATE_NEW
import platform.windows.CloseHandle
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.DeleteFileW
import platform.windows.ERROR_ALREADY_EXISTS
import platform.windows.ERROR_FILE_EXISTS
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_ATTRIBUTE_REPARSE_POINT
import platform.windows.FILE_FLAG_OPEN_REPARSE_POINT
import platform.windows.FILE_SHARE_READ
import platform.windows.GENERIC_READ
import platform.windows.GENERIC_WRITE
import platform.windows.GetFileAttributesW
import platform.windows.GetFullPathNameW
import platform.windows.GetLastError
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE

@OptIn(ExperimentalForeignApi::class)
internal actual fun openSafeTree(directory: String): SafeTree {
    val attributes = GetFileAttributesW(directory)
    if (attributes == INVALID_FILE_ATTRIBUTES || attributes and FILE_ATTRIBUTE_DIRECTORY.convert() == 0u) {
        throw ArchiveIOException("$directory is not a folder", IllegalArgumentException(directory))
    }
    return WindowsSafeTree(extendedLength(directory).trimEnd('\\', '/'))
}

/**
 * The full path of [directory] in the extended-length form (`\\?\C:\...`, `\\?\UNC\server\...`),
 * so the paths below it may pass Windows' 260-character MAX_PATH. That form skips the path
 * normalisation, so the full path is taken first: it turns `/` into `\` and resolves `.` and `..`.
 */
@OptIn(ExperimentalForeignApi::class)
private fun extendedLength(directory: String): String = memScoped {
    val size = GetFullPathNameW(directory, 0u, null, null)
    if (size == 0u) return@memScoped directory
    val buffer = allocArray<UShortVar>(size.toInt())
    val written = GetFullPathNameW(directory, size, buffer, null)
    if (written == 0u || written >= size) return@memScoped directory
    val full = buffer.toKStringFromUtf16()
    when {
        full.startsWith("\\\\?\\") -> full
        full.startsWith("\\\\") -> "\\\\?\\UNC\\" + full.substring(2)
        else -> "\\\\?\\$full"
    }
}

/**
 * [SafeTree] on Windows: every folder on the way is checked not to be a reparse point (a link
 * or a junction), and files are created with `CREATE_NEW` and `FILE_FLAG_OPEN_REPARSE_POINT`.
 * Windows has no `openat`, so a folder another process swaps for a junction between the check
 * and the write is outside what this guards against.
 */
@OptIn(ExperimentalForeignApi::class)
private class WindowsSafeTree(private val root: String) : SafeTree {
    override val isWindows: Boolean get() = true

    private fun resolve(path: List<String>): String = (listOf(root) + path).joinToString("\\")

    override fun directory(path: List<String>, entryName: String) {
        for (index in path.indices) {
            val at = resolve(path.subList(0, index + 1))
            if (CreateDirectoryW(at, null) == 0) {
                val error = GetLastError()
                if (error != ERROR_ALREADY_EXISTS.convert<UInt>()) throw ArchiveIOException("cannot create $at: Windows error $error", IllegalStateException("GetLastError $error"))
            }
            val attributes = GetFileAttributesW(at)
            if (attributes == INVALID_FILE_ATTRIBUTES || attributes and FILE_ATTRIBUTE_DIRECTORY.convert() == 0u || attributes and FILE_ATTRIBUTE_REPARSE_POINT.convert() != 0u) {
                throw ArchivePathException("'$entryName' needs '${path.subList(0, index + 1).joinToString("/")}' to be a folder, and it is a link or a file", entryName)
            }
        }
    }

    override fun createFile(path: List<String>, entryName: String): WritableFile? {
        val at = resolve(path)
        val handle = CreateFileW(
            at, GENERIC_READ or GENERIC_WRITE.convert<UInt>(), FILE_SHARE_READ.convert(), null, CREATE_NEW.convert(),
            (FILE_ATTRIBUTE_NORMAL or FILE_FLAG_OPEN_REPARSE_POINT).convert(), null,
        )
        if (handle == null || handle == INVALID_HANDLE_VALUE) {
            val error = GetLastError()
            if (error == ERROR_FILE_EXISTS.convert<UInt>() || error == ERROR_ALREADY_EXISTS.convert<UInt>()) return null
            throw ArchiveIOException("cannot create $at: Windows error $error", IllegalStateException("GetLastError $error"))
        }
        return WindowsWritableFile(handle, 0)
    }

    override fun symlink(path: List<String>, target: String, entryName: String): Boolean =
        throw ArchiveUnsupportedException("extractTo does not create symbolic links on Windows, where they need a privilege; '$entryName' is one")

    override fun delete(path: List<String>) {
        DeleteFileW(resolve(path))
    }

    override fun close() {}
}
