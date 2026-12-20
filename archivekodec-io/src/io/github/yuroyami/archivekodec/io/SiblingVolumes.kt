package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.RandomAccessSource
import io.github.yuroyami.archivekodec.archive.VolumeResolver
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.security.PortableNames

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
 * - a RAR volume numbered in its name, `name.part1.rar` (or `part01`, `part001`, ...): index `i`
 *   is the part numbered `i` past [path]'s, written with at least as many digits;
 * - another RAR archive, `name.rar`: index `i` from 1 is `name.r00`, `name.r01`, ... `name.r99`,
 *   then `name.s00`, ..., in the same letter case as `.rar`, as RAR names old-style volumes;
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
    private val rar = extension.equals("rar", ignoreCase = true)

    /** For `name.partN.rar`: the digits of N in [stem]. */
    private val partDigits: IntRange? = if (!rar) null else {
        val marker = stem.lastIndexOf(".part", ignoreCase = true)
        val digits = if (marker >= 0) stem.substring(marker + 5) else ""
        if (marker > 0 && digits.length in 1..9 && digits.all { it in '0'..'9' }) (marker + 5) until stem.length else null
    }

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
            partDigits != null -> {
                val digits = stem.substring(partDigits.first)
                val number = digits.toLong() + index
                folder + stem.substring(0, partDigits.first) + number.toString().padStart(digits.length, '0') + "." + extension
            }
            rar -> {
                // name.r00 to name.r99, then name.s00 and on through the alphabet.
                val letter = extension[0] + (index - 1) / 100
                if (letter > (if (extension[0].isUpperCase()) 'Z' else 'z')) return null
                folder + stem + "." + letter + ((index - 1) % 100).toString().padStart(2, '0')
            }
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
        if (name.isEmpty() || name == "." || name == ".." || name.any { it == '/' || it == '\\' || it == '\u0000' || it == ':' }) return null
        // A Windows device name, such as CON or NUL.cab, is no file in the folder either.
        if (PortableNames.problem(name) != null) return null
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
