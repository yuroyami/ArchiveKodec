package io.github.yuroyami.archivekodec.io

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Deletes this tree without following symbolic links.
 *
 * Unlike [File.deleteRecursively], which follows links to directories,
 * this deletes a link itself and never what it points to. Use it for every
 * test scratch directory: a tree holding a link to an outside directory
 * would otherwise have that directory's contents deleted too.
 *
 * A directory an archive left read-only is made writable by its owner
 * before its entries are deleted, so the cleanup also works when the tests
 * do not run as root. Only real directories are changed: the walk reports a
 * link as a file and never enters it.
 */
internal fun File.deleteTreeNoFollow() {
    val root = toPath()
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            dir.toFile().run { setReadable(true, true); setWritable(true, true); setExecutable(true, true) }
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.deleteIfExists(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null) throw exc
            Files.deleteIfExists(dir)
            return FileVisitResult.CONTINUE
        }
    })
}
