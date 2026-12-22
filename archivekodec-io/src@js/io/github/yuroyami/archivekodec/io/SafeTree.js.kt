package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.ArchivePathException

internal actual fun openSafeTree(directory: String): SafeTree {
    val fs = nodeFs ?: throw ArchiveUnsupportedException("extractTo needs Node.js; a browser has no file system to write to")
    val stats = try {
        fs.statSync(directory)
    } catch (error: Throwable) {
        throw ArchiveIOException("cannot open the folder $directory: ${error.message}", error)
    }
    if (!(stats.isDirectory() as Boolean)) throw ArchiveIOException("$directory is not a folder", IllegalArgumentException(directory))
    val windows = js("typeof process !== 'undefined' && process.platform === 'win32'") as Boolean
    return NodeSafeTree(fs, directory.trimEnd('/', '\\'), windows)
}

/**
 * [SafeTree] over Node's `fs`: each folder on the way is checked with `lstat` not to be a link,
 * and files are created with the `wx` flag, which fails on any existing name, a link included.
 * Node has no `openat`, so a folder another process swaps for a link between the check and the
 * write is outside what this guards against.
 */
private class NodeSafeTree(private val fs: dynamic, private val root: String, override val isWindows: Boolean) : SafeTree {
    private fun resolve(path: List<String>): String = (listOf(root) + path).joinToString("/")

    private fun code(error: Throwable): String? = error.asDynamic().code as? String

    override fun directory(path: List<String>, entryName: String, mode: Int): Boolean {
        var made = false
        for (index in path.indices) {
            val at = resolve(path.subList(0, index + 1))
            made = false
            try {
                fs.mkdirSync(at, if (index == path.size - 1) mode else 0x1ED)
                made = true
            } catch (error: Throwable) {
                if (code(error) != "EEXIST") throw ArchiveIOException("cannot create $at: ${error.message}", error)
            }
            val stats = try {
                fs.lstatSync(at)
            } catch (error: Throwable) {
                throw ArchiveIOException("cannot inspect $at: ${error.message}", error)
            }
            if (stats.isSymbolicLink() as Boolean || !(stats.isDirectory() as Boolean)) {
                throw ArchivePathException("'$entryName' needs '${path.subList(0, index + 1).joinToString("/")}' to be a folder, and it is a link or a file", entryName)
            }
        }
        return made
    }

    override fun createFile(path: List<String>, entryName: String, mode: Int): WritableFile? {
        val at = resolve(path)
        val fd = try {
            fs.openSync(at, "wx", mode) as Int
        } catch (error: Throwable) {
            if (code(error) == "EEXIST") return null
            throw ArchiveIOException("cannot create $at: ${error.message}", error)
        }
        return NodeWritableFile(fs, fd, 0)
    }

    override fun symlink(path: List<String>, target: String, entryName: String): Boolean {
        val at = resolve(path)
        return try {
            fs.symlinkSync(target, at)
            true
        } catch (error: Throwable) {
            if (code(error) == "EEXIST") return false
            throw ArchiveIOException("cannot create the link $at: ${error.message}", error)
        }
    }

    override fun replace(from: List<String>, to: List<String>, entryName: String) {
        val at = resolve(to)
        try {
            fs.renameSync(resolve(from), at)
        } catch (error: Throwable) {
            val isFolder = try { fs.lstatSync(at).isDirectory() as Boolean } catch (_: Throwable) { false }
            if (isFolder) throw ArchivePathException("'${to.joinToString("/")}' is a folder, which a file does not replace", entryName)
            throw ArchiveIOException("cannot replace $at: ${error.message}", error)
        }
    }

    override fun finishFolder(path: List<String>, mode: Int?, modified: ArchiveTime?) {
        val at = resolve(path)
        try {
            if (modified != null) fs.utimesSync(at, modified.toNodeTime(), modified.toNodeTime())
            if (mode != null) fs.chmodSync(at, (fs.statSync(at).mode as Int) and mode)
        } catch (_: Throwable) {
            // Best effort: what the file system refuses stays as it is.
        }
    }

    override fun delete(path: List<String>) {
        try {
            fs.unlinkSync(resolve(path))
        } catch (_: Throwable) {
            // Best effort: the failure being reported is the one that matters.
        }
    }

    override fun close() {}
}
