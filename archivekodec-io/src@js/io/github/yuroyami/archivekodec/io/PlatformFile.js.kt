package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException

/** Node's `fs` module, or null outside Node (a browser). */
internal val nodeFs: dynamic = js(
    "(typeof process !== 'undefined' && process.versions && process.versions.node) ? " +
        "(typeof process.getBuiltinModule === 'function' ? process.getBuiltinModule('fs') : eval('require')('fs')) : null",
)

internal actual fun openPlatformFile(path: String): PlatformFile {
    val fs = nodeFs ?: throw ArchiveUnsupportedException("FileRandomAccessSource needs Node.js; a browser has no file system to open")
    val fd: Int = try {
        fs.openSync(path, "r") as Int
    } catch (error: Throwable) {
        throw ArchiveIOException("cannot open $path: ${error.message}", error)
    }
    val size: Long = try {
        (fs.fstatSync(fd).size as Double).toLong()
    } catch (error: Throwable) {
        fs.closeSync(fd)
        throw ArchiveIOException("cannot read the size of $path: ${error.message}", error)
    }
    return NodeFile(fs, fd, size)
}

private class NodeFile(private val fs: dynamic, private val fd: Int, override val size: Long) : PlatformFile {
    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int =
        // A Kotlin ByteArray is an Int8Array, which fs.readSync fills in place.
        node("read", offset) { (fs.readSync(fd, into, intoOffset, length, offset.toDouble()) as Number).toInt() }

    override fun close() {
        node("close", null) { fs.closeSync(fd) }
    }
}

internal actual fun openWritableFile(path: String, truncate: Boolean): WritableFile {
    val fs = nodeFs ?: throw ArchiveUnsupportedException("FileRandomAccessSink needs Node.js; a browser has no file system to open")
    val fd: Int = try {
        // 'w+' creates or empties; 'r+' keeps the content but needs the file, so create it first with 'a'.
        if (!truncate) fs.closeSync(fs.openSync(path, "a"))
        fs.openSync(path, if (truncate) "w+" else "r+") as Int
    } catch (error: Throwable) {
        throw ArchiveIOException("cannot open $path for writing: ${error.message}", error)
    }
    val size: Long = try {
        (fs.fstatSync(fd).size as Double).toLong()
    } catch (error: Throwable) {
        fs.closeSync(fd)
        throw ArchiveIOException("cannot read the size of $path: ${error.message}", error)
    }
    return NodeWritableFile(fs, fd, size)
}

internal class NodeWritableFile(private val fs: dynamic, private val fd: Int, override val size: Long) : WritableFile {
    override fun writeAt(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        var done = 0
        while (done < length) {
            // A Kotlin ByteArray is an Int8Array, which fs.writeSync reads in place.
            val n = node("write", offset + done) { (fs.writeSync(fd, bytes, from + done, length - done, (offset + done).toDouble()) as Number).toInt() }
            if (n <= 0) throw ArchiveIOException("write failed: nothing written", IllegalStateException("writeSync wrote $n bytes"), offset + done)
            done += n
        }
    }

    override fun truncate(size: Long) {
        node("truncate", size) { fs.ftruncateSync(fd, size.toDouble()) }
    }

    override fun setModified(time: ArchiveTime) {
        try {
            fs.futimesSync(fd, time.toNodeTime(), time.toNodeTime())
        } catch (_: Throwable) {
            // Best effort: every byte is written, and some file systems keep no such time.
        }
    }

    override fun close() {
        node("close", null) { fs.closeSync(fd) }
    }
}

/** Seconds since 1970 with the fraction, as `fs.utimes` takes a time. */
internal fun ArchiveTime.toNodeTime(): Double = epochSeconds.toDouble() + nanoseconds / 1e9

/** Run [call] on Node's `fs`. Its errors are JavaScript ones, which are a [Throwable] but no [Exception]. */
private inline fun <T> node(what: String, offset: Long?, call: () -> T): T = try {
    call()
} catch (error: Throwable) {
    throw ArchiveIOException("$what failed: ${error.message}", error, offset)
}
