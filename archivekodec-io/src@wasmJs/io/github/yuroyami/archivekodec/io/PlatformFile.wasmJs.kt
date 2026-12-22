@file:OptIn(ExperimentalWasmJsInterop::class)

package io.github.yuroyami.archivekodec.io

import io.github.yuroyami.archivekodec.base.ArchiveIOException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException

@JsFun("() => (typeof process !== 'undefined' && process.versions && process.versions.node && typeof process.getBuiltinModule === 'function') ? 1 : 0")
private external fun hasNodeFs(): Int

/** Open [path]; return the descriptor, or -1 with the message left for [lastError]. */
@JsFun(
    "(path) => { try { globalThis.__akError = ''; return process.getBuiltinModule('fs').openSync(path, 'r'); } " +
        "catch (e) { globalThis.__akError = String(e && e.message); return -1; } }",
)
private external fun openFile(path: String): Int

/** The size of [fd], or -1 with the message left for [lastError]. */
@JsFun(
    "(fd) => { try { return process.getBuiltinModule('fs').fstatSync(fd).size; } " +
        "catch (e) { globalThis.__akError = String(e && e.message); return -1; } }",
)
private external fun fileSize(fd: Int): Double

@JsFun("() => String(globalThis.__akError || '')")
private external fun lastError(): String

/** Read up to [length] bytes at [position] into a scratch buffer kept on the JS side; return the count, or -1 with the message left for [lastError]. */
@JsFun(
    "(fd, length, position) => { try { const b = globalThis.__akBuffer = new Uint8Array(length); " +
        "return process.getBuiltinModule('fs').readSync(fd, b, 0, length, position); } " +
        "catch (e) { globalThis.__akError = String(e && e.message); return -1; } }",
)
private external fun readIntoScratch(fd: Int, length: Int, position: Double): Int

@JsFun("(i) => globalThis.__akBuffer[i]")
private external fun scratchByte(i: Int): Int

/** Close [fd]; return 0, or -1 with the message left for [lastError]. */
@JsFun(
    "(fd) => { try { process.getBuiltinModule('fs').closeSync(fd); return 0; } " +
        "catch (e) { globalThis.__akError = String(e && e.message); return -1; } }",
)
private external fun closeFile(fd: Int): Int

private fun close(fd: Int) {
    if (closeFile(fd) != 0) throw failure("close", null)
}

/** The size of the just opened [fd], which is closed when it has none. */
private fun sizeOrClose(fd: Int, path: String): Long {
    val size = fileSize(fd)
    if (size >= 0) return size.toLong()
    val error = failure("reading the size of $path", null)
    closeFile(fd)
    throw error
}

private fun failure(what: String, offset: Long?): ArchiveIOException {
    val message = lastError()
    return ArchiveIOException("$what failed: $message", IllegalStateException(message), offset)
}

internal actual fun openPlatformFile(path: String): PlatformFile {
    if (hasNodeFs() == 0) throw ArchiveUnsupportedException("FileRandomAccessSource needs Node.js 20.16 or later; a browser has no file system to open")
    val fd = openFile(path)
    if (fd < 0) {
        val message = lastError()
        throw ArchiveIOException("cannot open $path: $message", IllegalStateException(message))
    }
    return WasmNodeFile(fd, sizeOrClose(fd, path))
}

private class WasmNodeFile(private val fd: Int, override val size: Long) : PlatformFile {
    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
        val n = readIntoScratch(fd, length, offset.toDouble())
        if (n < 0) throw failure("read", offset)
        for (i in 0 until n) into[intoOffset + i] = scratchByte(i).toByte()
        return n
    }

    override fun close() = close(fd)
}

/** Open [path] for writing, created if missing and emptied when [truncate] is 1; return the descriptor, or -1 with the message left for [lastError]. */
@JsFun(
    "(path, truncate) => { try { globalThis.__akError = ''; const fs = process.getBuiltinModule('fs'); " +
        "if (!truncate) fs.closeSync(fs.openSync(path, 'a')); return fs.openSync(path, truncate ? 'w+' : 'r+'); } " +
        "catch (e) { globalThis.__akError = String(e && e.message); return -1; } }",
)
private external fun openWritable(path: String, truncate: Int): Int

@JsFun("(length) => { globalThis.__akOut = new Uint8Array(length); }")
private external fun newOutScratch(length: Int)

@JsFun("(i, b) => { globalThis.__akOut[i] = b; }")
private external fun setOutByte(i: Int, b: Int)

/** Write the first [length] bytes of the output scratch buffer at [position]; return the count, or -1 with the message left for [lastError]. */
@JsFun(
    "(fd, length, position) => { try { return process.getBuiltinModule('fs').writeSync(fd, globalThis.__akOut, 0, length, position); } " +
        "catch (e) { globalThis.__akError = String(e && e.message); return -1; } }",
)
private external fun writeOutScratch(fd: Int, length: Int, position: Double): Int

@JsFun(
    "(fd, size) => { try { process.getBuiltinModule('fs').ftruncateSync(fd, size); return 0; } " +
        "catch (e) { globalThis.__akError = String(e && e.message); return -1; } }",
)
private external fun truncateFile(fd: Int, size: Double): Int

internal actual fun openWritableFile(path: String, truncate: Boolean): WritableFile {
    if (hasNodeFs() == 0) throw ArchiveUnsupportedException("FileRandomAccessSink needs Node.js 20.16 or later; a browser has no file system to open")
    val fd = openWritable(path, if (truncate) 1 else 0)
    if (fd < 0) {
        val message = lastError()
        throw ArchiveIOException("cannot open $path for writing: $message", IllegalStateException(message))
    }
    return WasmNodeWritableFile(fd, sizeOrClose(fd, path))
}

private class WasmNodeWritableFile(private val fd: Int, override val size: Long) : WritableFile {
    override fun writeAt(offset: Long, bytes: ByteArray, from: Int, length: Int) {
        newOutScratch(length)
        for (i in 0 until length) setOutByte(i, bytes[from + i].toInt() and 0xFF)
        var done = 0
        while (done < length) {
            // writeSync takes the buffer from its start, so the rest is written by moving it down.
            if (done > 0) {
                newOutScratch(length - done)
                for (i in 0 until length - done) setOutByte(i, bytes[from + done + i].toInt() and 0xFF)
            }
            val n = writeOutScratch(fd, length - done, (offset + done).toDouble())
            if (n <= 0) {
                val message = lastError()
                throw ArchiveIOException("write failed: $message", IllegalStateException(message), offset + done)
            }
            done += n
        }
    }

    override fun truncate(size: Long) {
        if (truncateFile(fd, size.toDouble()) != 0) {
            val message = lastError()
            throw ArchiveIOException("truncate failed: $message", IllegalStateException(message), size)
        }
    }

    override fun close() = close(fd)
}
