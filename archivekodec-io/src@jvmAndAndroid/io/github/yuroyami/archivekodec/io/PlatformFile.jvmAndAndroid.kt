package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveIOException
import java.io.IOException
import java.io.RandomAccessFile

internal actual fun openPlatformFile(path: String): PlatformFile {
    val file = try {
        RandomAccessFile(path, "r")
    } catch (error: IOException) {
        throw ArchiveIOException("cannot open $path: ${error.message}", error)
    }
    return try {
        JavaFile(file, file.length())
    } catch (error: IOException) {
        file.close()
        throw ArchiveIOException("cannot read the size of $path: ${error.message}", error)
    }
}

private class JavaFile(private val file: RandomAccessFile, override val size: Long) : PlatformFile {
    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
        file.seek(offset)
        return file.read(into, intoOffset, length)
    }

    override fun close() = file.close()
}

internal actual fun openWritableFile(path: String, truncate: Boolean): WritableFile {
    val file = try {
        RandomAccessFile(path, "rw")
    } catch (error: IOException) {
        throw ArchiveIOException("cannot open $path for writing: ${error.message}", error)
    }
    return try {
        if (truncate) file.setLength(0)
        JavaWritableFile(file, file.length())
    } catch (error: IOException) {
        file.close()
        throw ArchiveIOException("cannot open $path for writing: ${error.message}", error)
    }
}

private class JavaWritableFile(private val file: RandomAccessFile, override val size: Long) : WritableFile {
    override fun writeAt(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        file.seek(offset)
        file.write(bytes, from, length)
    }

    override fun truncate(size: Long) = file.setLength(size)

    override fun close() = file.close()
}
