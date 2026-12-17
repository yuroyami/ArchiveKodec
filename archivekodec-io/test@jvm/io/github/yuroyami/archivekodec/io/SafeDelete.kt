package io.github.yuroyami.archivekodec.io

import java.io.File
import java.nio.file.Files

/**
 * Deletes this tree without following symbolic links.
 *
 * Unlike [File.deleteRecursively], which follows links to directories,
 * this deletes a link itself and never what it points to. Use it for every
 * test scratch directory: a tree holding a link to an outside directory
 * would otherwise have that directory's contents deleted too.
 */
internal fun File.deleteTreeNoFollow() {
    val root = toPath()
    if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}
