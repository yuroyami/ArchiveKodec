package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.util.readI64Le
import io.github.yuroyami.archivekodec.util.readU16Le
import io.github.yuroyami.archivekodec.util.readU32Le
import kotlin.text.CharacterCodingException

/** The extra fields of local headers and central records: an id, a length and the data of each. */
internal object ZipExtra {
    const val ZIP64: Int = 0x0001
    private const val WINZIP_AES = 0x9901
    private const val UNICODE_PATH = 0x7075
    private const val EXTENDED_TIME = 0x5455
    private const val NTFS = 0x000A
    private const val UNIX_IDS = 0x7875

    /**
     * Give [field] the id, data offset and length of each extra field in `bytes[start, end)`.
     * A field that does not fit ends the scan; [broken] gets its offset and what is wrong.
     */
    inline fun forEach(
        bytes: ByteArray, start: Int, end: Int,
        broken: (at: Int, what: String) -> Unit = { _, _ -> }, field: (id: Int, data: Int, length: Int) -> Unit,
    ) {
        var at = start
        while (at < end) {
            if (end - at < 4) { broken(at, "truncated extra field header"); return }
            val length = readU16Le(bytes, at + 2)
            if (length > end - at - 4) { broken(at, "truncated extra field"); return }
            field(readU16Le(bytes, at), at + 4, length)
            at += 4 + length
        }
    }

    /** The data range of the first field [id], or null. */
    fun find(bytes: ByteArray, start: Int, end: Int, id: Int): IntRange? {
        forEach(bytes, start, end) { found, data, length -> if (found == id) return data until data + length }
        return null
    }

    /** The WinZip AES field: the vendor version, the key strength from 1 to 3 and the method of the data. */
    class Aes(val version: Int, val strength: Int, val method: Int)

    /** The WinZip AES field, or null when it is absent or not valid; reading then refuses the entry. */
    fun aes(bytes: ByteArray, start: Int, end: Int): Aes? {
        val range = find(bytes, start, end, WINZIP_AES) ?: return null
        val data = range.first
        if (range.last + 1 - data < 7 || bytes[data + 2] != 'A'.code.toByte() || bytes[data + 3] != 'E'.code.toByte()) return null
        val version = readU16Le(bytes, data)
        val strength = bytes[data + 4].toInt() and 0xFF
        if (version !in 1..2 || strength !in 1..3) return null
        return Aes(version, strength, readU16Le(bytes, data + 5))
    }

    /**
     * The Info-ZIP Unicode Path name whose CRC-32 matches [storedName], or null. A field that is
     * not valid counts as absent; broken framing and two different names do not, unless [lenient]:
     * a local extra field may end in padding, as zipalign writes it.
     */
    fun unicodeName(
        bytes: ByteArray, start: Int, end: Int, storedName: ByteArray, sourceOffset: Long, diagnosticName: String, lenient: Boolean = false,
    ): String? {
        var result: String? = null
        val broken = { at: Int, what: String ->
            if (!lenient) throw ArchiveFormatException("ZIP: $what", sourceOffset + at, diagnosticName)
        }
        forEach(bytes, start, end, broken) { id, data, length ->
            if (id == UNICODE_PATH && length >= 5 && bytes[data].toInt() == 1 && readU32Le(bytes, data + 1) == Crc32.of(storedName)) {
                val candidate = try {
                    bytes.decodeToString(data + 5, data + length, throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) { null }
                if (candidate != null && result != null && result != candidate) {
                    throw ArchiveFormatException("ZIP: conflicting Unicode Path extra fields", sourceOffset + data - 4, diagnosticName)
                }
                result = candidate ?: result
            }
        }
        return result
    }

    /** Times and owners. */
    class Metadata(val modified: ArchiveTime?, val accessed: ArchiveTime?, val created: ArchiveTime?, val uid: Long?, val gid: Long?)

    /**
     * Times and owners from the NTFS field (times at 100 ns), the Info-ZIP extended timestamp,
     * whose central copy holds only the modification time, and the Info-ZIP Unix ids. These
     * optional fields never fail a listing: a field that is not valid is ignored.
     */
    fun metadata(bytes: ByteArray, start: Int, end: Int): Metadata {
        var modified: ArchiveTime? = null
        var accessed: ArchiveTime? = null
        var created: ArchiveTime? = null
        var extended: ArchiveTime? = null
        var uid: Long? = null
        var gid: Long? = null
        forEach(bytes, start, end) { id, data, length ->
            when (id) {
                EXTENDED_TIME -> if (length >= 5 && bytes[data].toInt() and 1 != 0) {
                    extended = ArchiveTime(readU32Le(bytes, data + 1).toInt().toLong()) // signed 32-bit Unix time
                }
                // Reserved (4), then attributes in the layout of extra fields; attribute 1 holds the times.
                NTFS -> forEach(bytes, data + 4, data + length) { tag, at, size ->
                    if (tag == 1 && size >= 24) {
                        modified = ArchiveTime.fromFileTime(readI64Le(bytes, at))
                        accessed = ArchiveTime.fromFileTime(readI64Le(bytes, at + 8))
                        created = ArchiveTime.fromFileTime(readI64Le(bytes, at + 16))
                    }
                }
                // Version 1, then a size-prefixed little-endian uid and gid.
                UNIX_IDS -> if (length >= 3 && bytes[data].toInt() == 1) {
                    val uidSize = bytes[data + 1].toInt() and 0xFF
                    val gidAt = data + 2 + uidSize
                    if (uidSize in 1..8 && gidAt < data + length) {
                        val gidSize = bytes[gidAt].toInt() and 0xFF
                        if (gidSize in 1..8 && gidAt + 1 + gidSize <= data + length) {
                            uid = littleEndian(bytes, data + 2, uidSize)
                            gid = littleEndian(bytes, gidAt + 1, gidSize)
                        }
                    }
                }
            }
        }
        return Metadata(modified ?: extended, accessed, created, uid, gid)
    }

    private fun littleEndian(bytes: ByteArray, at: Int, size: Int): Long? {
        var value = 0L
        for (i in size - 1 downTo 0) value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
        // An 8-byte id past Long.MAX_VALUE is not a real id; report none.
        return value.takeIf { it >= 0 }
    }
}
