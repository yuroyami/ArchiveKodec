package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.windows.CREATE_ALWAYS
import platform.windows.CloseHandle
import platform.windows.CreateFileW
import platform.windows.DWORDVar
import platform.windows.ERROR_HANDLE_EOF
import platform.windows.FILETIME
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_END_OF_FILE_INFO
import platform.windows.FILE_INFO_BY_HANDLE_CLASS
import platform.windows.FILE_SHARE_READ
import platform.windows.GENERIC_READ
import platform.windows.GENERIC_WRITE
import platform.windows.GetFileSizeEx
import platform.windows.GetLastError
import platform.windows.HANDLE
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.LARGE_INTEGER
import platform.windows.OPEN_ALWAYS
import platform.windows.OPEN_EXISTING
import platform.windows.OVERLAPPED
import platform.windows.ReadFile
import platform.windows.SetFileInformationByHandle
import platform.windows.SetFileTime
import platform.windows.WriteFile

@OptIn(ExperimentalForeignApi::class)
internal actual fun openPlatformFile(path: String): PlatformFile {
    val handle = CreateFileW(extendedLength(path), GENERIC_READ, FILE_SHARE_READ.convert(), null, OPEN_EXISTING.convert(), FILE_ATTRIBUTE_NORMAL.convert(), null)
    if (handle == null || handle == INVALID_HANDLE_VALUE) {
        val error = GetLastError()
        throw ArchiveIOException("cannot open $path: Windows error $error", IllegalStateException("GetLastError $error"))
    }
    val size = memScoped {
        val value = alloc<LARGE_INTEGER>()
        if (GetFileSizeEx(handle, value.ptr) == 0) {
            val error = GetLastError()
            CloseHandle(handle)
            throw ArchiveIOException("cannot read the size of $path: Windows error $error", IllegalStateException("GetLastError $error"))
        }
        value.QuadPart
    }
    return WindowsFile(handle, size)
}

@OptIn(ExperimentalForeignApi::class)
private class WindowsFile(private val handle: HANDLE, override val size: Long) : PlatformFile {
    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int = memScoped {
        val overlapped = alloc<OVERLAPPED>()
        overlapped.Offset = (offset and 0xFFFFFFFFL).convert()
        overlapped.OffsetHigh = (offset ushr 32).convert()
        val read = alloc<DWORDVar>()
        val ok = into.usePinned { pinned ->
            ReadFile(handle, pinned.addressOf(intoOffset), length.convert(), read.ptr, overlapped.ptr)
        }
        if (ok == 0) {
            val error = GetLastError()
            if (error == ERROR_HANDLE_EOF.convert<UInt>()) return@memScoped 0
            throw ArchiveIOException("read failed: Windows error $error", IllegalStateException("GetLastError $error"), offset)
        }
        read.value.toInt()
    }

    override fun close() {
        CloseHandle(handle)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun openWritableFile(path: String, truncate: Boolean): WritableFile {
    val disposition = if (truncate) CREATE_ALWAYS else OPEN_ALWAYS
    val handle = CreateFileW(extendedLength(path), GENERIC_READ or GENERIC_WRITE.convert<UInt>(), FILE_SHARE_READ.convert(), null, disposition.convert(), FILE_ATTRIBUTE_NORMAL.convert(), null)
    if (handle == null || handle == INVALID_HANDLE_VALUE) {
        val error = GetLastError()
        throw ArchiveIOException("cannot open $path for writing: Windows error $error", IllegalStateException("GetLastError $error"))
    }
    val size = memScoped {
        val value = alloc<LARGE_INTEGER>()
        if (GetFileSizeEx(handle, value.ptr) == 0) {
            val error = GetLastError()
            CloseHandle(handle)
            throw ArchiveIOException("cannot read the size of $path: Windows error $error", IllegalStateException("GetLastError $error"))
        }
        value.QuadPart
    }
    return WindowsWritableFile(handle, size)
}

@OptIn(ExperimentalForeignApi::class)
internal class WindowsWritableFile(private val handle: HANDLE, override val size: Long) : WritableFile {
    override fun writeAt(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        var done = 0
        while (done < length) {
            val at = offset + done
            val n = memScoped {
                val overlapped = alloc<OVERLAPPED>()
                overlapped.Offset = (at and 0xFFFFFFFFL).convert()
                overlapped.OffsetHigh = (at ushr 32).convert()
                val written = alloc<DWORDVar>()
                val ok = bytes.usePinned { pinned ->
                    WriteFile(handle, pinned.addressOf(from + done), (length - done).convert(), written.ptr, overlapped.ptr)
                }
                if (ok == 0) {
                    val error = GetLastError()
                    throw ArchiveIOException("write failed: Windows error $error", IllegalStateException("GetLastError $error"), at)
                }
                written.value.toInt()
            }
            if (n <= 0) throw ArchiveIOException("write failed: nothing written", IllegalStateException("WriteFile wrote 0 bytes"), at)
            done += n
        }
    }

    override fun truncate(size: Long) {
        memScoped {
            val info = alloc<FILE_END_OF_FILE_INFO>()
            info.EndOfFile.QuadPart = size
            if (SetFileInformationByHandle(handle, FILE_INFO_BY_HANDLE_CLASS.FileEndOfFileInfo, info.ptr, sizeOf<FILE_END_OF_FILE_INFO>().convert()) == 0) {
                val error = GetLastError()
                throw ArchiveIOException("truncate failed: Windows error $error", IllegalStateException("GetLastError $error"), size)
            }
        }
    }

    override fun setModified(time: ArchiveTime) = setTime(handle, time)

    override fun close() {
        CloseHandle(handle)
    }
}

/** Set the last write time of [handle]; a time Windows cannot hold, or refuses, leaves it as it is. */
@OptIn(ExperimentalForeignApi::class)
internal fun setTime(handle: HANDLE, time: ArchiveTime) {
    // FILETIME counts 100 ns steps from 1601, 11,644,473,600 seconds before 1970.
    val seconds = time.epochSeconds + 11_644_473_600L
    if (seconds !in 0..Long.MAX_VALUE / 10_000_000 - 1) return
    val ticks = seconds * 10_000_000 + time.nanoseconds / 100
    memScoped {
        val value = alloc<FILETIME>()
        value.dwLowDateTime = ticks.toUInt()
        value.dwHighDateTime = (ticks ushr 32).toUInt()
        SetFileTime(handle, null, null, value.ptr)
    }
}
