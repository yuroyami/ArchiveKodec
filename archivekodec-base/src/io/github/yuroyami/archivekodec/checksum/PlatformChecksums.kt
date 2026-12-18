package io.github.yuroyami.archivekodec.checksum

/**
 * The platform's own CRC-32, where it has one faster than the table code, or null. On the JVM
 * and Android this is `java.util.zip.CRC32`, which HotSpot and ART run as an intrinsic.
 */
internal expect fun platformCrc32(): Checksum?

/** The platform's own Adler-32, where it has one faster than the pure code, or null. */
internal expect fun platformAdler32(): Checksum?

/**
 * The platform's own CRC-32C, or null: `java.util.zip.CRC32C` where the runtime has it (Java 9
 * and later, Android 8 and later), found at run time so the library still runs on Java 8.
 */
internal expect fun platformCrc32c(): Checksum?

/**
 * The little-endian 32-bit word at [index] of [data], for the table CRCs: Kotlin/Native reads it
 * in one access with one bounds check, the other platforms assemble it from four bytes.
 */
internal expect fun checksumWord(data: ByteArray, index: Int): Int
