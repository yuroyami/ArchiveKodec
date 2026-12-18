package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.security.ArchivePathException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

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

    private fun resolve(path: List<String>): Path {
        var at = root
        for (component in path) at = at.resolve(component)
        return at
    }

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

    override fun directory(path: List<String>, entryName: String) {
        var at = root
        for (component in path) {
            at = at.resolve(component)
            var found = attributes(at)
            if (found == null) {
                try {
                    Files.createDirectory(at)
                    continue
                } catch (_: FileAlreadyExistsException) {
                    found = attributes(at) ?: throw ArchivePathException("'$entryName': '${root.relativize(at)}' keeps changing", entryName)
                } catch (error: IOException) {
                    throw ArchiveIOException("cannot create $at: ${error.message}", error)
                }
            }
            requireFolder(at, found, entryName)
        }
    }

    override fun createFile(path: List<String>, entryName: String): WritableFile? {
        val at = resolve(path)
        val channel = try {
            FileChannel.open(at, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        } catch (_: FileAlreadyExistsException) {
            return null
        } catch (error: IOException) {
            throw ArchiveIOException("cannot create $at: ${error.message}", error)
        }
        return ChannelFile(channel)
    }

    override fun symlink(path: List<String>, target: String, entryName: String): Boolean {
        val at = resolve(path)
        return try {
            Files.createSymbolicLink(at, Paths.get(if (isWindows) target.replace('/', '\\') else target))
            true
        } catch (_: FileAlreadyExistsException) {
            false
        } catch (_: UnsupportedOperationException) {
            throw ArchiveUnsupportedException("this file system has no symbolic links, so '$entryName' cannot be created")
        } catch (error: IOException) {
            throw ArchiveIOException("cannot create the link $at: ${error.message}", error)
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

private class ChannelFile(private val channel: FileChannel) : WritableFile {
    override val size: Long get() = channel.size()

    override fun writeAt(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        val buffer = ByteBuffer.wrap(bytes, from, length)
        var at = offset
        while (buffer.hasRemaining()) at += channel.write(buffer, at)
    }

    override fun truncate(size: Long) {
        channel.truncate(size)
    }

    override fun close() = channel.close()
}
