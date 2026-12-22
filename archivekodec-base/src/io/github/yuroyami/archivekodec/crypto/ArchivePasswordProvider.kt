package io.github.yuroyami.archivekodec.crypto

import kotlin.jvm.JvmStatic

/**
 * Supplies passwords for encrypted members. Readers call it when they meet encrypted
 * data: with the member's name, or with null for archive-wide encryption such as 7z's
 * encrypted headers. Returning null means no password is known, which fails that read
 * with [io.github.yuroyami.archivekodec.base.ArchivePasswordException].
 *
 * The returned array is read and not retained: readers copy it, wipe their copy, and leave the
 * returned array as it is, so a provider may return the same array every time and the caller
 * may clear it afterwards.
 */
public fun interface ArchivePasswordProvider {
    /** The password for [entryName], or null when there is none. */
    public fun password(entryName: String?): CharArray?

    /** Fixed-password providers. */
    public companion object {
        /** A provider that answers [password] for every member; the array is copied. */
        @JvmStatic
        public fun of(password: CharArray): ArchivePasswordProvider {
            val copy = password.copyOf()
            // The same array each time, as the contract allows, so reads leave no copies behind.
            return ArchivePasswordProvider { copy }
        }

        /** A provider that answers [password] for every member. */
        @JvmStatic
        public fun of(password: String): ArchivePasswordProvider = of(password.toCharArray())
    }
}
