package io.github.yuroyami.archivekodec.io

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.util.Comparator

internal actual fun testFiles(): TestFiles? = object : TestFiles {
    override fun newFolder(): String = Files.createTempDirectory("archivekodec-extract").toString()
    override fun write(path: String, bytes: ByteArray) { Files.write(Paths.get(path), bytes) }
    override fun mkdir(path: String) { Files.createDirectory(Paths.get(path)) }
    override fun link(path: String, target: String) { Files.createSymbolicLink(Paths.get(path), Paths.get(target)) }
    override fun read(path: String): ByteArray? {
        val p = Paths.get(path)
        return if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) Files.readAllBytes(p) else null
    }
    override fun linkTarget(path: String): String? {
        val p = Paths.get(path)
        return if (Files.isSymbolicLink(p)) Files.readSymbolicLink(p).toString() else null
    }
    override fun isFolder(path: String): Boolean = Files.isDirectory(Paths.get(path), LinkOption.NOFOLLOW_LINKS)
    override fun exists(path: String): Boolean = Files.exists(Paths.get(path), LinkOption.NOFOLLOW_LINKS)

    // Files.walk does not follow links, so a link is deleted, never what it points to.
    override fun deleteTree(path: String) {
        Files.walk(Paths.get(path)).use { walk -> walk.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
