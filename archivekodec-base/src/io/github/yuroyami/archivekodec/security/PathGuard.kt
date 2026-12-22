package io.github.yuroyami.archivekodec.security

import kotlin.jvm.JvmStatic

import io.github.yuroyami.archivekodec.base.ArchiveException

/**
 * Zip-Slip / path-traversal defence (Snyk 2018; CVE-2020-8913; CVE-2023-35947;
 * Android "Zip Path Traversal"). Every entry name read out of an archive MUST pass
 * through [sanitize] before it is joined to an output directory.
 *
 * The guard rejects, by default and impossible to forget:
 *  - empty names and names containing NUL or control characters,
 *  - absolute paths (`/foo`) and Windows drive-letter paths (`C:\foo`),
 *  - any `..` traversal segment (rejected outright, not just resolved),
 *  - all of these with `\` as the separator too, since Windows takes it for one.
 *
 * It returns a clean, forward-slash relative path safe to resolve under a root on every
 * platform. Only `/` separates components: elsewhere than on Windows `a\b` is one file name, and
 * it is kept. Readers of formats that store `\` as the separator list such names with `/`.
 * (Spaces in names are allowed. Only control characters and NUL are rejected.)
 */
public object PathGuard {

    /**
     * Validate and normalise [entryName] to a safe relative path.
     * Names resolving to the root (for example `.`) are rejected as file destinations.
     * Use [isRootDirectory] to skip directory entries naming the root before this call.
     *
     * @throws ArchivePathException if the name is unsafe.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun sanitize(entryName: String): String = normalize(entryName, allowRoot = false)

    /**
     * Whether an entry named [entryName] is a directory naming the extraction root, such as `.`
     * or `./`. Callers can skip this entry before [sanitize], without creating a file or changing
     * the root directory. Empty or unsafe names and non-directory entries return false.
     * A false result does not imply safety: validate the remaining name with [sanitize].
     * `PathGuard.isRootDirectory(entry)`, in the `archive` package, passes an entry's name and kind.
     */
    @JvmStatic
    public fun isRootDirectory(entryName: String, isDirectory: Boolean): Boolean = isDirectory &&
        try { normalize(entryName, allowRoot = true).isEmpty() } catch (_: ArchivePathException) { false }

    private fun normalize(entryName: String, allowRoot: Boolean): String {
        if (entryName.isEmpty()) throw ArchivePathException("empty entry name", entryName)
        for (ch in entryName) {
            if (ch.code < 0x20 || ch.code == 0x7f) {
                throw ArchivePathException("control/NUL character in entry name: '$entryName'", entryName)
            }
        }

        if (entryName[0] == '/' || entryName[0] == '\\') throw ArchivePathException("absolute path: '$entryName'", entryName)

        val stack = ArrayList<String>()
        for (part in entryName.split('/')) {
            when {
                part == ".." || hasWindowsStep(part, "..") -> throw ArchivePathException("path traversal ('..') in: '$entryName'", entryName)
                isCurrentFolder(part) -> {} // collapse empty + current-dir segments
                hasWindowsDrive(part) -> throw ArchivePathException("drive-letter path: '$entryName'", entryName)
                else -> stack.add(part)
            }
        }
        if (stack.isEmpty()) {
            if (allowRoot) return ""
            throw ArchivePathException("entry resolves to nothing: '$entryName'", entryName)
        }
        val result = stack.joinToString("/")
        // Collapsing a leading ./ can expose a Windows drive prefix.
        if (result.length >= 2 && result[1] == ':') {
            throw ArchivePathException("drive-letter path: '$entryName'", entryName)
        }
        return result
    }

    /** Whether [part] is `.` or empty, or only that between the `\` it holds. */
    private fun isCurrentFolder(part: String): Boolean = part.all { it == '.' || it == '\\' } && part.split('\\').all { it.isEmpty() || it == "." }

    /** Whether Windows would see the component [step] in [part], which holds `\`. */
    private fun hasWindowsStep(part: String, step: String): Boolean = '\\' in part && step in part.split('\\')

    /** Whether Windows would see a drive such as `C:` after a `\` in [part], or before one. */
    private fun hasWindowsDrive(part: String): Boolean = '\\' in part && part.split('\\').any { it.length >= 2 && it[1] == ':' }

    /**
     * Where a symbolic link named [linkName] that points at [target] lands, as a safe path
     * relative to the extraction root (empty for the root itself). The target is resolved
     * against the link's own directory after joining, so `a/b/link -> ../c` lands on `a/c`, while
     * `link -> ../../..` leaves the root and is refused. Absolute and drive-letter targets are
     * refused. Check every link with this before creating it from an untrusted archive; the
     * check is on the resolved path, not the stored text. It does not follow links already on
     * disk, so create links only after writing every file, or skip them.
     *
     * @throws ArchivePathException if [linkName] is unsafe or the target leaves the root.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    public fun resolveLink(linkName: String, target: String): String {
        val link = sanitize(linkName)
        if (target.isEmpty()) throw ArchivePathException("empty link target for '$linkName'", linkName)
        for (ch in target) {
            if (ch.code < 0x20 || ch.code == 0x7f) throw ArchivePathException("control/NUL character in link target of '$linkName'", linkName)
        }
        if (target[0] == '/' || target[0] == '\\' || (target.length >= 2 && target[1] == ':')) {
            throw ArchivePathException("link '$linkName' has an absolute target '$target'", linkName)
        }
        val stack = ArrayList(link.split('/').dropLast(1))
        for (part in target.split('/')) {
            when {
                isCurrentFolder(part) -> {}
                hasWindowsStep(part, "..") -> throw ArchivePathException("link '$linkName' has a target '$target' that Windows reads as a path traversal", linkName)
                part == ".." -> if (stack.isEmpty()) {
                    throw ArchivePathException("link '$linkName' -> '$target' leaves the extraction root", linkName)
                } else {
                    stack.removeAt(stack.size - 1)
                }
                else -> {
                    // `./C:/x` drops its `.` and would read as a drive on Windows, and a link's
                    // text is rewritten relative to its folder, so no component may look like one.
                    if (hasWindowsDrive(part) || part.length >= 2 && part[1] == ':' && part[0].isLetter()) {
                        throw ArchivePathException("link '$linkName' has a drive-letter target '$target'", linkName)
                    }
                    stack.add(part)
                }
            }
        }
        return stack.joinToString("/")
    }

    /** Non-throwing variant: true if [entryName] is a safe relative path. */
    @JvmStatic
    public fun isSafe(entryName: String): Boolean =
        try { sanitize(entryName); true } catch (_: ArchivePathException) { false }
}

/** Thrown when an archive entry name fails the [PathGuard] checks. */
public class ArchivePathException : ArchiveException {
    public constructor(message: String) : super(message)
    public constructor(message: String, entryName: String) : super(message, entryName = entryName)
}
