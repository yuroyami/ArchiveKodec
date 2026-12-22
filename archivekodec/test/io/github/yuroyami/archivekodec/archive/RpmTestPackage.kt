package io.github.yuroyami.archivekodec.archive

import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/**
 * Writes small RPM packages for tests, laid out as rpm 4.x writes them (lead, signature header
 * with the main header's SHA-256, main header, cpio payload): newc, or the stripped `07070X`
 * cpio rpm 4.12 writes for files of 4 GiB or more; compressed file names or OLDFILENAMES.
 * Files sharing an [File.inode] are a hard-link group whose data the last one carries.
 */
internal class RpmTestPackage(
    private val stripped: Boolean = false,
    private val oldNames: Boolean = false,
    private val compressor: String? = null,
    private val compress: (ByteArray) -> ByteArray = { it },
    private val digestAlgorithm: Int = 8,
) {
    class File(
        val path: String,
        val mode: Int,
        val data: ByteArray = ByteArray(0),
        val link: String = "",
        val inode: Int = 0,
        val flags: Int = 0,
        val digest: String? = null,
        val rdev: Int = 0,
    )

    val files = ArrayList<File>()

    /** Tags added to the main header, by tag: type and value bytes. */
    val extraTags = LinkedHashMap<Int, Pair<Int, ByteArray>>()

    /** Overrides the signature header's SHA-256 of the main header. */
    var headerDigest: String? = null

    fun file(path: String, data: ByteArray, mode: Int = 0x81A4, inode: Int = 0, digest: String? = null) {
        files += File(path, mode, data, inode = if (inode != 0) inode else files.size + 1, digest = digest)
    }

    fun directory(path: String) {
        files += File(path, 0x41ED, inode = files.size + 1)
    }

    fun symlink(path: String, target: String) {
        files += File(path, 0xA1FF, link = target, inode = files.size + 1)
    }

    fun ghost(path: String) {
        files += File(path, 0x81A4, inode = files.size + 1, flags = 0x40)
    }

    /** The package, with [edit] applied to its main header and its payload before they are digested. */
    fun build(edit: (ByteArray) -> Unit = {}): ByteArray {
        val main = header(mainTags()).also(edit)
        val signature = header(listOf(273 to (STRING to "${headerDigest ?: hex(Sha256().apply { update(main) }.digest())}\u0000".encodeToByteArray())))
        val out = ByteArrayBuilder(1024)
        val lead = ByteArray(96)
        byteArrayOf(0xED.toByte(), 0xAB.toByte(), 0xEE.toByte(), 0xDB.toByte(), 3, 0).copyInto(lead)
        "test-1.0-1".encodeToByteArray().copyInto(lead, 10)
        lead[79] = 1
        lead[81] = 5
        out.append(lead)
        out.append(signature)
        repeat(((8 - signature.size % 8) % 8)) { out.append(byteArrayOf(0)) }
        out.append(main)
        out.append(compress(payload().also(edit)))
        return out.takeByteArray()
    }

    private fun mainTags(): List<Pair<Int, Pair<Int, ByteArray>>> {
        val tags = ArrayList<Pair<Int, Pair<Int, ByteArray>>>()
        tags += 1000 to (STRING to "test\u0000".encodeToByteArray())
        if (oldNames) {
            tags += 1027 to (STRING_ARRAY to strings(files.map { it.path }))
        } else {
            val dirs = files.map { it.path.substringBeforeLast('/') + "/" }.distinct()
            tags += 1116 to (INT32 to int32s(files.map { dirs.indexOf(it.path.substringBeforeLast('/') + "/") }))
            tags += 1117 to (STRING_ARRAY to strings(files.map { it.path.substringAfterLast('/') }))
            tags += 1118 to (STRING_ARRAY to strings(dirs))
        }
        tags += 1028 to (INT32 to int32s(files.map { if (it.mode and 0xF000 == 0xA000) it.link.length else it.data.size }))
        tags += 1030 to (INT16 to ByteArray(files.size * 2).also { b -> files.forEachIndexed { i, f -> b[2 * i] = (f.mode shr 8).toByte(); b[2 * i + 1] = f.mode.toByte() } })
        tags += 1033 to (INT16 to ByteArray(files.size * 2).also { b -> files.forEachIndexed { i, f -> b[2 * i] = (f.rdev shr 8).toByte(); b[2 * i + 1] = f.rdev.toByte() } })
        tags += 1034 to (INT32 to int32s(files.map { MTIME }))
        tags += 1035 to (STRING_ARRAY to strings(files.map { f -> f.digest ?: if (f.mode and 0xF000 == 0x8000 && f.flags == 0) hex(digest(f.data)) else "" }))
        tags += 1036 to (STRING_ARRAY to strings(files.map { it.link }))
        tags += 1037 to (INT32 to int32s(files.map { it.flags }))
        tags += 1039 to (STRING_ARRAY to strings(files.map { "root" }))
        tags += 1040 to (STRING_ARRAY to strings(files.map { "wheel" }))
        tags += 1095 to (INT32 to int32s(files.map { 1 }))
        tags += 1096 to (INT32 to int32s(files.map { it.inode }))
        tags += 1124 to (STRING to "cpio\u0000".encodeToByteArray())
        if (compressor != null) tags += 1125 to (STRING to "$compressor\u0000".encodeToByteArray())
        tags += 5011 to (INT32 to int32s(listOf(digestAlgorithm)))
        for ((tag, value) in extraTags) {
            tags.removeAll { it.first == tag }
            tags += tag to value
        }
        return tags
    }

    private fun digest(data: ByteArray): ByteArray = when (digestAlgorithm) {
        8 -> Sha256().apply { update(data) }.digest()
        else -> error("test packages hold SHA-256 digests")
    }

    private fun payload(): ByteArray {
        val out = ByteArrayBuilder(1024)
        val present = files.indices.filter { files[it].flags and 0x40 == 0 }
        val lastOfInode = HashMap<Int, Int>()
        for (i in present) if (files[i].mode and 0xF000 == 0x8000) lastOfInode[files[i].inode] = i
        val links = present.groupingBy { files[it].inode }.eachCount()
        for (i in present) {
            val f = files[i]
            val body = when {
                f.mode and 0xF000 == 0xA000 -> f.link.encodeToByteArray()
                f.mode and 0xF000 != 0x8000 -> ByteArray(0)
                lastOfInode[f.inode] != i -> ByteArray(0)
                else -> f.data
            }
            if (stripped) {
                out.append("07070X${hex8(i)}\u0000\u0000".encodeToByteArray())
            } else {
                newc(out, f.inode, f.mode, links.getValue(f.inode), body.size, "./" + f.path.trimStart('/'))
            }
            out.append(body)
            pad(out)
        }
        newc(out, 0, 0, 1, 0, "TRAILER!!!")
        return out.takeByteArray()
    }

    private fun newc(out: ByteArrayBuilder, inode: Int, mode: Int, links: Int, size: Int, name: String) {
        val nameBytes = name.encodeToByteArray()
        val fields = intArrayOf(inode, mode, 0, 0, links, MTIME, size, 0, 0, 0, 0, nameBytes.size + 1, 0)
        out.append(("070701" + fields.joinToString("") { hex8(it) }).encodeToByteArray())
        out.append(nameBytes)
        out.append(byteArrayOf(0))
        pad(out)
    }

    private fun pad(out: ByteArrayBuilder) {
        while (out.size % 4 != 0) out.append(byteArrayOf(0))
    }

    companion object {
        const val MTIME = 1_577_934_245
        const val INT16 = 3
        const val INT32 = 4
        const val STRING = 6
        const val STRING_ARRAY = 8

        fun header(tags: List<Pair<Int, Pair<Int, ByteArray>>>): ByteArray {
            val store = ByteArrayBuilder(256)
            val index = ByteArrayBuilder(16 * tags.size)
            for ((tag, value) in tags) {
                val (type, bytes) = value
                val align = when (type) { INT16 -> 2; INT32 -> 4; 5 -> 8; else -> 1 }
                while (store.size % align != 0) store.append(byteArrayOf(0))
                val count = when (type) {
                    INT16 -> bytes.size / 2
                    INT32 -> bytes.size / 4
                    STRING -> 1
                    STRING_ARRAY -> bytes.count { it == 0.toByte() }
                    else -> bytes.size
                }
                index.append(int32s(listOf(tag, type, store.size, count)))
                store.append(bytes)
            }
            val out = ByteArrayBuilder(16 + index.size + store.size)
            out.append(byteArrayOf(0x8E.toByte(), 0xAD.toByte(), 0xE8.toByte(), 1, 0, 0, 0, 0))
            out.append(int32s(listOf(tags.size, store.size)))
            out.append(index.takeByteArray())
            out.append(store.takeByteArray())
            return out.takeByteArray()
        }

        fun int32s(values: List<Int>): ByteArray = ByteArray(values.size * 4).also { b ->
            values.forEachIndexed { i, v -> for (k in 0 until 4) b[4 * i + k] = (v ushr (24 - 8 * k)).toByte() }
        }

        fun strings(values: List<String>): ByteArray = values.joinToString("") { "$it\u0000" }.encodeToByteArray()

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1) }

        private fun hex8(value: Int): String = (value.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')
    }
}
