package io.github.yuroyami.archivekodec.security

import kotlin.jvm.JvmStatic

/**
 * Checks that a relative path, as [PathGuard.sanitize] returns it, names a file every common
 * file system can create: Windows (NTFS and FAT), macOS and Linux.
 *
 * A component is refused when Windows reserves it (`CON`, `PRN`, `AUX`, `NUL`, `COM1` to
 * `COM9`, `LPT1` to `LPT9` and their superscript forms, `CONIN$`, `CONOUT$`, with or without an
 * extension, in any case), when it ends in a dot or a space, which Windows drops, when it holds
 * `<>:"|?*` or `\` (a colon names an NTFS stream, and `\` separates folders), or when it is longer than [MAX_COMPONENT_BYTES]
 * bytes of UTF-8, the limit of ext4, APFS and NTFS alike.
 */
public object PortableNames {
    /** The longest component, in bytes of UTF-8, that ext4, APFS, HFS+ and NTFS all accept. */
    public const val MAX_COMPONENT_BYTES: Int = 255

    private const val INVALID = "<>:\"|?*\\"
    private val DEVICES = setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$") +
        (1..9).flatMap { listOf("COM$it", "LPT$it") } +
        listOf("¹", "²", "³").flatMap { listOf("COM$it", "LPT$it") }

    /**
     * Why [path] cannot be created everywhere, naming the component, or null when it can.
     * [path] is a relative path with `/` separators, such as [PathGuard.sanitize] returns.
     */
    @JvmStatic
    public fun problem(path: String): String? {
        for (component in path.split('/')) {
            if (component.isEmpty()) continue
            val bad = component.firstOrNull { it in INVALID || it.code < 0x20 }
            if (bad != null) return "'$component' holds '$bad', which Windows does not allow in names"
            if (component.last() == '.' || component.last() == ' ') return "'$component' ends in a dot or a space, which Windows drops"
            if (isDevice(component)) return "'$component' is a device name on Windows"
            val bytes = component.encodeToByteArray().size
            if (bytes > MAX_COMPONENT_BYTES) return "'${component.take(32)}...' is $bytes bytes long, more than $MAX_COMPONENT_BYTES"
        }
        return null
    }

    /** Whether [path] can be created everywhere: [problem] is null. */
    @JvmStatic
    public fun isPortable(path: String): Boolean = problem(path) == null

    /**
     * [path] with each component made creatable on Windows: a character Windows refuses becomes
     * `_`, a trailing dot or space becomes `_`, and a device name gets a `_` in front, so
     * `a:b/CON.txt` becomes `a_b/_CON.txt`. A component too long for [MAX_COMPONENT_BYTES] is
     * left as it is, since cutting it could make it collide with another; [problem] still names it.
     */
    @JvmStatic
    public fun escape(path: String): String = path.split('/').joinToString("/") { component ->
        if (component.isEmpty()) return@joinToString component
        var name = buildString(component.length) {
            for (ch in component) append(if (ch in INVALID || ch.code < 0x20) '_' else ch)
        }
        if (name.last() == '.' || name.last() == ' ') name = name.dropLast(1) + "_"
        if (isDevice(name)) name = "_$name"
        name
    }

    private fun isDevice(component: String): Boolean {
        // Windows ignores what follows the first dot, and spaces before it.
        val base = component.substringBefore('.').trimEnd(' ').uppercase()
        return base in DEVICES
    }
}
