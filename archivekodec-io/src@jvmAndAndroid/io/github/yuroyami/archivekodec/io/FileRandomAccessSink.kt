package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.RandomAccessSink
import io.github.yuroyami.archivekodec.base.ArchiveClosedException
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import java.io.IOException
import java.io.RandomAccessFile

/**
 * A [RandomAccessSink] over the file at [path], created if missing. With [truncate] (the
 * default) an existing file starts empty; otherwise writes patch it and [size] starts at its
 * length. Close the sink to release the file.
 *
 * @throws ArchiveIOException if the file cannot be opened.
 */
public class FileRandomAccessSink @JvmOverloads @Throws(ArchiveException::class) public constructor(
    private val path: String,
    truncate: Boolean = true,
) : RandomAccessSink {
    private var file: RandomAccessFile? = try {
        RandomAccessFile(path, "rw").also { if (truncate) it.setLength(0) }
    } catch (error: IOException) {
        throw ArchiveIOException("cannot open $path for writing: ${error.message}", error)
    }

    override var size: Long = file!!.length()
        private set

    @Throws(ArchiveException::class, IllegalArgumentException::class)
    override fun write(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        require(offset >= 0) { "negative sink offset $offset" }
        require(from >= 0 && length >= 0 && from <= bytes.size && length <= bytes.size - from) {
            "invalid source slice: offset $from, length $length, size ${bytes.size}"
        }
        val file = file ?: throw ArchiveClosedException("file sink is closed: $path")
        if (length == 0) return
        try {
            file.seek(offset)
            file.write(bytes, from, length)
        } catch (error: IOException) {
            throw ArchiveIOException("writing $path at $offset failed: ${error.message}", error, offset)
        }
        if (offset + length > size) size = offset + length
    }

    @Throws(ArchiveException::class)
    override fun close() {
        val file = file ?: return
        this.file = null
        try {
            file.close()
        } catch (error: IOException) {
            throw ArchiveIOException("closing $path failed: ${error.message}", error)
        }
    }

    override fun toString(): String = "FileRandomAccessSink(path=$path, size=$size, ${if (file == null) "closed" else "open"})"
}
