package io.github.yuroyami.archivekodec.io

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.S_IFDIR
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.closedir
import platform.posix.getenv
import platform.posix.lstat
import platform.posix.mkdir
import platform.posix.mkdtemp
import platform.posix.open
import platform.posix.opendir
import platform.posix.read
import platform.posix.readdir
import platform.posix.readlink
import platform.posix.rmdir
import platform.posix.stat
import platform.posix.symlink
import platform.posix.unlink
import platform.posix.write

@OptIn(ExperimentalForeignApi::class)
internal actual fun testFiles(): TestFiles? = object : TestFiles {
    private fun mode(path: String): Int? = memScoped {
        val info = alloc<stat>()
        if (lstat(path, info.ptr) != 0) null else info.st_mode.convert<Int>() and S_IFMT.convert<Int>()
    }

    override fun newFolder(): String = memScoped {
        val base = getenv("TMPDIR")?.toKString()?.trimEnd('/') ?: "/tmp"
        val template = "$base/archivekodec-extract-XXXXXX".cstr.ptr
        mkdtemp(template)?.toKString() ?: error("mkdtemp failed")
    }

    override fun write(path: String, bytes: ByteArray) {
        val fd = open(path, O_WRONLY or O_CREAT or O_TRUNC, 0x1A4)
        check(fd >= 0) { "cannot write $path" }
        if (bytes.isNotEmpty()) bytes.usePinned { write(fd, it.addressOf(0), bytes.size.convert()) }
        platform.posix.close(fd)
    }

    override fun mkdir(path: String) { check(mkdir(path, 0x1ED.convert()) == 0) { "cannot make $path" } }

    override fun link(path: String, target: String) { check(symlink(target, path) == 0) { "cannot link $path" } }

    override fun read(path: String): ByteArray? {
        if (mode(path) != S_IFREG.convert<Int>()) return null
        val fd = open(path, O_RDONLY)
        val out = ArrayList<Byte>()
        val chunk = ByteArray(4096)
        while (true) {
            val n = chunk.usePinned { read(fd, it.addressOf(0), chunk.size.convert()) }.toInt()
            if (n <= 0) break
            for (i in 0 until n) out += chunk[i]
        }
        platform.posix.close(fd)
        return out.toByteArray()
    }

    override fun linkTarget(path: String): String? {
        if (mode(path) != S_IFLNK.convert<Int>()) return null
        return memScoped {
            val buffer = allocArray<ByteVar>(4096)
            val n = readlink(path, buffer, 4096.convert()).toInt()
            if (n < 0) null else buffer.readBytes(n).decodeToString()
        }
    }

    override fun isFolder(path: String): Boolean = mode(path) == S_IFDIR.convert<Int>()

    override fun exists(path: String): Boolean = mode(path) != null

    // lstat never follows a link: a link is unlinked, and only real folders are entered.
    override fun deleteTree(path: String) {
        if (mode(path) != S_IFDIR.convert<Int>()) {
            unlink(path)
            return
        }
        val names = ArrayList<String>()
        val dir = opendir(path) ?: return
        while (true) {
            val entry = readdir(dir) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name != "." && name != "..") names += name
        }
        closedir(dir)
        for (name in names) deleteTree("$path/$name")
        rmdir(path)
    }
}
