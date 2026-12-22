package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.O_TRUNC
import platform.posix.errno
import platform.posix.fstat
import platform.posix.open
import platform.posix.stat
import platform.posix.strerror

@OptIn(ExperimentalForeignApi::class)
internal actual fun openPlatformFile(path: String): PlatformFile {
    val fd = retry { open(path, O_RDONLY or O_CLOEXEC).toLong() }.toInt()
    if (fd < 0) throw ArchiveIOException("cannot open $path: ${strerror(errno)?.toKString()}", IllegalStateException("errno $errno"))
    val size = memScoped {
        val info = alloc<stat>()
        if (fstat(fd, info.ptr) != 0) {
            val error = errno
            platform.posix.close(fd)
            throw ArchiveIOException("cannot read the size of $path: ${strerror(error)?.toKString()}", IllegalStateException("errno $error"))
        }
        info.st_size.convert<Long>()
    }
    return PosixFile(fd, size)
}

/** The result of [call], made again for as long as a signal interrupts it. */
private inline fun retry(call: () -> Long): Long {
    while (true) {
        val result = call()
        if (result >= 0 || errno != EINTR) return result
    }
}

/** Reads up to [length] bytes at the 64-bit [offset] of [fd] into [buffer]. Returns the count, or -1 with errno set. */
@OptIn(ExperimentalForeignApi::class)
internal expect fun preadAt(fd: Int, buffer: CPointer<ByteVar>, length: Int, offset: Long): Long

@OptIn(ExperimentalForeignApi::class)
private class PosixFile(private val fd: Int, override val size: Long) : PlatformFile {
    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
        val n = into.usePinned { pinned -> retry { preadAt(fd, pinned.addressOf(intoOffset), length, offset) } }
        if (n < 0) throw ArchiveIOException("read failed: ${strerror(errno)?.toKString()}", IllegalStateException("errno $errno"), offset)
        return n.toInt()
    }

    override fun close() {
        platform.posix.close(fd)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun openWritableFile(path: String, truncate: Boolean): WritableFile {
    // rw-r--r-- for a new file, before the umask.
    val fd = retry { open(path, O_RDWR or O_CREAT or O_CLOEXEC or (if (truncate) O_TRUNC else 0), 0x1A4).toLong() }.toInt()
    if (fd < 0) throw ArchiveIOException("cannot open $path for writing: ${strerror(errno)?.toKString()}", IllegalStateException("errno $errno"))
    val size = memScoped {
        val info = alloc<stat>()
        if (fstat(fd, info.ptr) != 0) {
            val error = errno
            platform.posix.close(fd)
            throw ArchiveIOException("cannot read the size of $path: ${strerror(error)?.toKString()}", IllegalStateException("errno $error"))
        }
        info.st_size.convert<Long>()
    }
    return PosixWritableFile(fd, size)
}

/** Writes up to [length] bytes of [buffer] at the 64-bit [offset] of [fd]. Returns the count, or -1 with errno set. */
@OptIn(ExperimentalForeignApi::class)
internal expect fun pwriteAt(fd: Int, buffer: CPointer<ByteVar>, length: Int, offset: Long): Long

/** Cuts [fd] to the 64-bit [size]. Returns 0, or -1 with errno set. */
internal expect fun truncateAt(fd: Int, size: Long): Int

@OptIn(ExperimentalForeignApi::class)
internal class PosixWritableFile(private val fd: Int, override val size: Long) : WritableFile {
    override fun writeAt(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        var done = 0
        while (done < length) {
            val n = bytes.usePinned { pinned -> retry { pwriteAt(fd, pinned.addressOf(from + done), length - done, offset + done) } }
            if (n <= 0) throw ArchiveIOException("write failed: ${strerror(errno)?.toKString()}", IllegalStateException("errno $errno"), offset + done)
            done += n.toInt()
        }
    }

    override fun truncate(size: Long) {
        if (retry { truncateAt(fd, size).toLong() } != 0L) throw ArchiveIOException("truncate failed: ${strerror(errno)?.toKString()}", IllegalStateException("errno $errno"), size)
    }

    override fun setModified(time: ArchiveTime) {
        // Best effort: every byte is written, and some file systems keep no such time.
        changeTime(fd, time.epochSeconds, time.nanoseconds)
    }

    override fun close() {
        if (platform.posix.close(fd) != 0) throw ArchiveIOException("close failed: ${strerror(errno)?.toKString()}", IllegalStateException("errno $errno"))
    }
}
