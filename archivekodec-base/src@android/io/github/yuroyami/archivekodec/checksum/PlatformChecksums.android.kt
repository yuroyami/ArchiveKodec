package io.github.yuroyami.archivekodec.checksum

import io.github.yuroyami.archivekodec.util.readI32Le

/** Adapts a `java.util.zip` checksum, whose `getValue` is already unsigned 32-bit. */
private class JdkChecksum(private val delegate: java.util.zip.Checksum) : Checksum {
    override fun update(data: ByteArray, offset: Int, length: Int) {
        checkedChecksumEnd(data.size, offset, length)
        delegate.update(data, offset, length)
    }

    override fun value(): Long = delegate.value

    override fun reset() = delegate.reset()
}

internal actual fun platformCrc32(): Checksum? = JdkChecksum(java.util.zip.CRC32())

internal actual fun platformAdler32(): Checksum? = JdkChecksum(java.util.zip.Adler32())

/** `java.util.zip.CRC32C`'s constructor, or null on a runtime without it (Java 8, Android before 8). */
private val CRC32C_CONSTRUCTOR: java.lang.reflect.Constructor<*>? = try {
    Class.forName("java.util.zip.CRC32C").getConstructor()
} catch (e: ReflectiveOperationException) {
    null
} catch (e: LinkageError) {
    null
}

internal actual fun platformCrc32c(): Checksum? =
    CRC32C_CONSTRUCTOR?.let { JdkChecksum(it.newInstance() as java.util.zip.Checksum) }

internal actual fun checksumWord(data: ByteArray, index: Int): Int = readI32Le(data, index)
