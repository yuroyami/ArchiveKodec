package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKStringFromUtf16
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.windows.CREATE_ALWAYS
import platform.windows.CloseHandle
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.CreateSymbolicLinkW
import platform.windows.DWORDVar
import platform.windows.DeleteFileW
import platform.windows.DeviceIoControl
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_ATTRIBUTE_REPARSE_POINT
import platform.windows.FILE_FLAG_BACKUP_SEMANTICS
import platform.windows.FILE_FLAG_OPEN_REPARSE_POINT
import platform.windows.FILE_SHARE_READ
import platform.windows.FindClose
import platform.windows.FindFirstFileW
import platform.windows.FindNextFileW
import platform.windows.GENERIC_READ
import platform.windows.GENERIC_WRITE
import platform.windows.GetFileAttributesW
import platform.windows.GetTempPathW
import platform.windows.GetTickCount64
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.OPEN_EXISTING
import platform.windows.ReadFile
import platform.windows.RemoveDirectoryW
import platform.windows.WIN32_FIND_DATAW
import platform.windows.WriteFile

/**
 * Win32 test files. Links are made with CreateSymbolicLinkW (the CI runner may make them), their
 * stored targets read back with FSCTL_GET_REPARSE_POINT, and [deleteTree] never enters a reparse point.
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun testFiles(): TestFiles? = object : TestFiles {
    override val extractsLinks: Boolean get() = false

    // An absolute path in the extended-length form, which may pass the 260-character MAX_PATH;
    // these paths hold no `.` or `..`, which that form would not resolve.
    private fun native(path: String): String {
        val windows = path.replace('/', '\\')
        return if (windows.length > 2 && windows[1] == ':' && windows[2] == '\\') "\\\\?\\$windows" else windows
    }

    private fun attributes(path: String): UInt? =
        GetFileAttributesW(native(path)).takeIf { it != INVALID_FILE_ATTRIBUTES }

    private fun has(attributes: UInt, flag: Int) = attributes and flag.convert<UInt>() != 0u

    override fun newFolder(): String {
        val base = memScoped {
            val buffer = allocArray<UShortVar>(300)
            val n = GetTempPathW(300u, buffer).toInt()
            check(n in 1..299) { "GetTempPathW failed" }
            buffer.toKStringFromUtf16().trimEnd('\\', '/')
        }
        for (attempt in 0 until 100) {
            val path = "$base\\archivekodec-extract-${GetTickCount64()}-$attempt"
            if (CreateDirectoryW(path, null) != 0) return path
        }
        error("cannot make a test folder in $base")
    }

    override fun write(path: String, bytes: ByteArray) {
        val handle = CreateFileW(native(path), GENERIC_WRITE.convert(), 0u, null, CREATE_ALWAYS.convert(), FILE_ATTRIBUTE_NORMAL.convert(), null)
        check(handle != INVALID_HANDLE_VALUE) { "cannot write $path" }
        try {
            if (bytes.isNotEmpty()) memScoped {
                val written = alloc<DWORDVar>()
                bytes.usePinned { check(WriteFile(handle, it.addressOf(0), bytes.size.convert(), written.ptr, null) != 0) { "cannot write $path" } }
            }
        } finally {
            CloseHandle(handle)
        }
    }

    override fun mkdir(path: String) { check(CreateDirectoryW(native(path), null) != 0) { "cannot make $path" } }

    override fun link(path: String, target: String) {
        // The target is stored as given, relative or not, so it is not made extended-length.
        val nativeTarget = target.replace('/', '\\')
        // A link to a folder needs the directory flag; the target is resolved from the link's
        // folder, in the plain form, which resolves `..` (the test paths here are short).
        val parent = path.replace('/', '\\').substringBeforeLast('\\')
        val resolved = if (nativeTarget.startsWith("\\") || nativeTarget.getOrNull(1) == ':') nativeTarget else "$parent\\$nativeTarget"
        val folder = GetFileAttributesW(resolved).let { it != INVALID_FILE_ATTRIBUTES && has(it, FILE_ATTRIBUTE_DIRECTORY) }
        // 1 is SYMBOLIC_LINK_FLAG_DIRECTORY, 2 SYMBOLIC_LINK_FLAG_ALLOW_UNPRIVILEGED_CREATE.
        val flags = (if (folder) 1 else 0) or 2
        check(CreateSymbolicLinkW(native(path), nativeTarget, flags.convert()).toInt() != 0) { "cannot link $path" }
    }

    override fun read(path: String): ByteArray? {
        val at = attributes(path) ?: return null
        if (has(at, FILE_ATTRIBUTE_DIRECTORY) || has(at, FILE_ATTRIBUTE_REPARSE_POINT)) return null
        val handle = CreateFileW(native(path), GENERIC_READ.convert(), FILE_SHARE_READ.convert(), null, OPEN_EXISTING.convert(), FILE_ATTRIBUTE_NORMAL.convert(), null)
        if (handle == INVALID_HANDLE_VALUE) return null
        try {
            val out = ArrayList<Byte>()
            val chunk = ByteArray(4096)
            memScoped {
                val got = alloc<DWORDVar>()
                while (true) {
                    val ok = chunk.usePinned { ReadFile(handle, it.addressOf(0), chunk.size.convert(), got.ptr, null) }
                    val n = got.value.toInt()
                    if (ok == 0 || n <= 0) break
                    for (i in 0 until n) out += chunk[i]
                }
            }
            return out.toByteArray()
        } finally {
            CloseHandle(handle)
        }
    }

    override fun linkTarget(path: String): String? {
        val at = attributes(path) ?: return null
        if (!has(at, FILE_ATTRIBUTE_REPARSE_POINT)) return null
        val handle = CreateFileW(
            native(path), 0u, FILE_SHARE_READ.convert(), null, OPEN_EXISTING.convert(),
            (FILE_FLAG_OPEN_REPARSE_POINT or FILE_FLAG_BACKUP_SEMANTICS).convert(), null,
        )
        if (handle == INVALID_HANDLE_VALUE) return null
        try {
            return memScoped {
                val size = 16 * 1024
                val buffer = allocArray<ByteVar>(size)
                val got = alloc<DWORDVar>()
                // 0x000900A8 is FSCTL_GET_REPARSE_POINT.
                if (DeviceIoControl(handle, 0x000900A8u, null, 0u, buffer, size.convert(), got.ptr, null) == 0) return@memScoped null
                fun u16(at: Int) = (buffer[at].toInt() and 0xFF) or ((buffer[at + 1].toInt() and 0xFF) shl 8)
                fun u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
                if (u32(0) != 0xA000000CL) return@memScoped null // IO_REPARSE_TAG_SYMLINK
                // SymbolicLinkReparseBuffer: substitute and print name offsets and lengths, flags, then the path buffer.
                val printOffset = u16(12)
                val printLength = u16(14)
                val start = 20 + printOffset
                val chars = CharArray(printLength / 2) { u16(start + it * 2).toChar() }
                chars.concatToString().replace('\\', '/')
            }
        } finally {
            CloseHandle(handle)
        }
    }

    override fun isFolder(path: String): Boolean {
        val at = attributes(path) ?: return false
        return has(at, FILE_ATTRIBUTE_DIRECTORY) && !has(at, FILE_ATTRIBUTE_REPARSE_POINT)
    }

    override fun exists(path: String): Boolean = attributes(path) != null

    // A reparse point (a link or a junction) is removed itself, and only real folders are entered.
    override fun deleteTree(path: String) {
        val at = attributes(path) ?: return
        val folder = has(at, FILE_ATTRIBUTE_DIRECTORY)
        if (has(at, FILE_ATTRIBUTE_REPARSE_POINT)) {
            if (folder) RemoveDirectoryW(native(path)) else DeleteFileW(native(path))
            return
        }
        if (!folder) {
            DeleteFileW(native(path))
            return
        }
        val names = ArrayList<String>()
        memScoped {
            val data = alloc<WIN32_FIND_DATAW>()
            val find = FindFirstFileW(native(path) + "\\*", data.ptr)
            if (find != INVALID_HANDLE_VALUE) {
                do {
                    val name = data.cFileName.reinterpret<UShortVar>().toKStringFromUtf16()
                    if (name != "." && name != "..") names += name
                } while (FindNextFileW(find, data.ptr) != 0)
                FindClose(find)
            }
        }
        for (name in names) deleteTree("$path/$name")
        RemoveDirectoryW(native(path))
    }
}
