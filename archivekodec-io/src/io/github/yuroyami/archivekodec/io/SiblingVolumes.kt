package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.VolumeResolver
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveIOException

/**
 * A [VolumeResolver] over the files next to [path], the volume a reader is opened on, named
 * the way archivers name them:
 * - a numbered part, `name.7z.001` or `name.zip.001` (any extension of digits): index `i` is
 *   the part numbered `i` past [path]'s, written with as many digits, so `name.7z.003` is
 *   index 2 when [path] is `name.7z.001`;
 * - a split ZIP's last part, `name.zip`: index `i` from 1 is `name.z01`, `name.z02`, ...
 *   (`name.z100` past 99), in the same letter case as `.zip`;
 * - a split WIM's first part, `name.swm`: index `i` from 1 is part `i + 1`, `name2.swm`,
 *   `name3.swm`, ..., as `wimlib-imagex split` and DISM name them;
 * - anything else has no other volumes.
 *
 * Each volume is a new [FileRandomAccessSource]. A volume that cannot be opened, because it
 * does not exist or for another reason, is reported as missing, and the reader then names it.
 * [volumeNamed] opens a file in [path]'s folder, refusing a name with a path separator or `..`:
 * how a CAB set's cabinets are found, by the names each cabinet gives the next.
 *
 * Pass it with the first volume's source:
 * `ArchiveKodec.open(FileRandomAccessSource(path), null, ArchiveOpenOptions { volumes = SiblingVolumes(path) })`.
 */
public class SiblingVolumes(private val path: String) : VolumeResolver {
    private val separator = path.lastIndexOfAny(charArrayOf('/', '\\'))
    private val folder = path.substring(0, separator + 1)
    private val fileName = path.substring(separator + 1)
    private val dot = fileName.lastIndexOf('.')
    private val extension = if (dot > 0) fileName.substring(dot + 1) else ""
    private val stem = if (dot > 0) fileName.substring(0, dot) else fileName
    private val numbered = extension.length in 2..9 && extension.all { it in '0'..'9' }
    private val splitZip = extension.equals("zip", ignoreCase = true)
    private val splitWim = extension.equals("swm", ignoreCase = true)

    /**
     * The path of volume [index] by this naming, or null when [path] has no volume [index].
     * @throws IllegalArgumentException for a negative index.
     */
    public fun path(index: Int): String? {
        require(index >= 0) { "volume index must not be negative, not $index" }
        if (index == 0) return path
        return when {
            numbered -> {
                val number = extension.toLong() + index
                folder + stem + "." + number.toString().padStart(extension.length, '0')
            }
            splitZip -> {
                val z = if (extension[0] == 'Z') "Z" else "z"
                folder + stem + "." + z + index.toString().padStart(2, '0')
            }
            splitWim -> folder + stem + (index + 1L) + "." + extension
            else -> null
        }
    }

    @Throws(ArchiveException::class)
    override fun volume(index: Int): RandomAccessSource? {
        val file = path(index) ?: return null
        return open(file)
    }

    /** The file name of volume [index], or a description when it has none. */
    override fun name(index: Int): String = path(index)?.let { it.substring(separator + 1) } ?: "volume $index of $fileName"

    @Throws(ArchiveException::class)
    override fun volumeNamed(name: String): RandomAccessSource? {
        if (name.isEmpty() || name == "." || name == ".." || name.any { it == '/' || it == '\\' || it == '\u0000' }) return null
        return open(folder + name)
    }

    private fun open(file: String): RandomAccessSource? = try {
        FileRandomAccessSource(file)
    } catch (_: ArchiveIOException) {
        null
    }

    /** Describe the volume set by its first file. */
    override fun toString(): String = "SiblingVolumes(path=$path)"
}
