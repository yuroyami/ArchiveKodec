package io.github.yuroyami.archivekodec.io

/**
 * Node's `fs`, so extractTo's [SafeTree] for Node runs against a real folder; null in a
 * browser. Every check uses `lstat`, and [TestFiles.deleteTree] unlinks a link without entering
 * it (CONTRIBUTING.md, "Symbolic links in tests").
 */
internal actual fun testFiles(): TestFiles? {
    val fs = nodeFs ?: return null
    return NodeTestFiles(fs)
}

private class NodeTestFiles(private val fs: dynamic) : TestFiles {
    private fun stats(path: String): dynamic = try {
        fs.lstatSync(path)
    } catch (_: Throwable) {
        null
    }

    override fun newFolder(): String {
        val base = js("(process.env.TMPDIR || process.env.TEMP || process.env.TMP || '/tmp')") as String
        return fs.mkdtempSync(base.trimEnd('/', '\\') + "/archivekodec-extract-") as String
    }

    override fun write(path: String, bytes: ByteArray) {
        val fd = fs.openSync(path, "w", 0x1A4)
        try {
            // A Kotlin ByteArray is an Int8Array, which fs.writeSync reads in place.
            if (bytes.isNotEmpty()) fs.writeSync(fd, bytes, 0, bytes.size)
        } finally {
            fs.closeSync(fd)
        }
    }

    override fun mkdir(path: String) {
        fs.mkdirSync(path)
    }

    override fun link(path: String, target: String) {
        fs.symlinkSync(target, path)
    }

    override fun read(path: String): ByteArray? {
        val info = stats(path) ?: return null
        if (!(info.isFile() as Boolean)) return null
        val size = (info.size as Number).toInt()
        val out = ByteArray(size)
        val fd = fs.openSync(path, "r")
        try {
            var at = 0
            while (at < size) {
                val n = (fs.readSync(fd, out, at, size - at, at) as Number).toInt()
                if (n <= 0) break
                at += n
            }
            return if (at == size) out else out.copyOf(at)
        } finally {
            fs.closeSync(fd)
        }
    }

    override fun linkTarget(path: String): String? {
        val info = stats(path) ?: return null
        if (!(info.isSymbolicLink() as Boolean)) return null
        return fs.readlinkSync(path) as String
    }

    override fun isFolder(path: String): Boolean {
        val info = stats(path) ?: return false
        return info.isDirectory() as Boolean
    }

    override fun exists(path: String): Boolean = stats(path) != null

    // lstat never follows a link: a link is unlinked, and only real folders are entered.
    override fun deleteTree(path: String) {
        val info = stats(path) ?: return
        if (!(info.isDirectory() as Boolean)) {
            fs.unlinkSync(path)
            return
        }
        val names = fs.readdirSync(path) as Array<String>
        for (name in names) deleteTree("$path/$name")
        fs.rmdirSync(path)
    }
}
