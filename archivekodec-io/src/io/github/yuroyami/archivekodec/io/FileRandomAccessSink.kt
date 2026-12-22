package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import kotlin.jvm.JvmOverloads

/**
 * A [RandomAccessSink] over the file at [path], created if missing. With [truncate] (the
 * default) an existing file starts empty; otherwise writes patch it and [size] starts at its
 * length, as editing a ZIP in place needs (`ZipEditor`). [truncate] with a size cuts the file.
 * Close the sink to release the file.
 *
 * The file is opened with the platform's own API, as [FileRandomAccessSource] opens it:
 * `java.io.RandomAccessFile` on the JVM and Android, POSIX `pwrite` and `ftruncate` on Apple,
 * Linux and Android native, `WriteFile` and `SetEndOfFile` on Windows, and Node's `fs` module
 * on Kotlin/JS and Kotlin/Wasm (JS). Browsers and WASI have no file system to open, so there
 * the constructor throws [ArchiveUnsupportedException]. Not thread-safe.
 *
 * @param path a file path in the platform's syntax.
 * @throws ArchiveIOException if the file cannot be opened.
 * @throws ArchiveUnsupportedException on a platform without a file system.
 */
public class FileRandomAccessSink @JvmOverloads @Throws(ArchiveException::class) public constructor(
    private val path: String,
    truncate: Boolean = true,
) : RandomAccessSink {
    private var file: WritableFile? = openWritableFile(path, truncate)

    override var size: Long = handle().size
        private set

    private fun handle(): WritableFile = file ?: throw ArchiveClosedException("file sink is closed: $path")

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun write(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        require(offset >= 0) { "negative sink offset $offset" }
        require(from >= 0 && length >= 0 && from <= bytes.size && length <= bytes.size - from) {
            "invalid source slice: offset $from, length $length, size ${bytes.size}"
        }
        val file = handle()
        if (length == 0) return
        io("writing $path at $offset", offset) { file.writeAt(offset, bytes, from, length) }
        if (offset + length > size) size = offset + length
    }

    /** Cut the file to [size] bytes; a size at or past the current one changes nothing. */
    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun truncate(size: Long) {
        require(size >= 0) { "negative sink size $size" }
        val file = handle()
        if (size >= this.size) return
        io("truncating $path to $size", size) { file.truncate(size) }
        this.size = size
    }

    @Throws(ArchiveException::class)
    override fun close() {
        val open = file ?: return
        file = null
        io("closing $path", null) { open.close() }
    }

    override fun toString(): String = "FileRandomAccessSink(path=$path, size=$size, ${if (file == null) "closed" else "open"})"

    private inline fun io(what: String, offset: Long?, block: () -> Unit) {
        try {
            block()
        } catch (error: ArchiveException) {
            throw error
        } catch (error: Exception) {
            throw ArchiveIOException("$what failed: ${error.message}", error, offset)
        }
    }
}

/** One file open for reading and writing, as each platform provides it. */
internal interface WritableFile {
    /** The file size at opening. */
    val size: Long

    /** Write all of `bytes[from, from + length)` at [offset]. */
    fun writeAt(offset: Long, bytes: ByteArray, from: Int, length: Int)

    /** Cut the file to [size] bytes. */
    fun truncate(size: Long)

    /** Give the file the time [time] once it is closed; does nothing where the file system refuses. */
    fun setModified(time: ArchiveTime) {}

    fun close()
}

/**
 * Open [path] for writing, created if missing and emptied when [truncate].
 *
 * @throws ArchiveIOException if it cannot be opened.
 * @throws ArchiveUnsupportedException where the platform has no file system.
 */
internal expect fun openWritableFile(path: String, truncate: Boolean): WritableFile
