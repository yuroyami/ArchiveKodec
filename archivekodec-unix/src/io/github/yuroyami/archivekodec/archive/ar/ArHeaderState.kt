package io.github.yuroyami.archivekodec.archive.ar

import io.github.yuroyami.archivekodec.archive.ArchiveEntry
import io.github.yuroyami.archivekodec.archive.ArchiveNameDecoder
import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.decodeStoredName
import io.github.yuroyami.archivekodec.base.ArchiveFormatException

/**
 * What the member headers of an ar archive mean, for the reader that seeks and the one that reads
 * forward. Give each 60-byte header to [onHeader] and do what the [Step] says. In a [thin] archive
 * only the index and name tables have their data inside.
 */
internal class ArHeaderState(options: ArchiveOpenOptions, private val thin: Boolean) {
    private val limits = options.limits
    private val nameDecoder = options.nameDecoder ?: ArchiveNameDecoder.UTF8

    sealed class Step {
        /** The GNU name table: pass its [size] bytes to [onTable], then skip [padding]. */
        class Table(val size: Int, val padding: Int) : Step()

        /** A BSD member: pass the [length] bytes of its name to [onName], which gives the next step. */
        class Name(val length: Int, val reference: String) : Step()

        /** Nothing to report: skip [size] bytes of data, then [padding]. */
        class Skip(val size: Long, val padding: Int) : Step()

        /** A member with [size] bytes of data, then [padding]; or, when not [inline], with none in the archive. */
        class Entry(val entry: ArchiveEntry, val size: Long, val padding: Int, val inline: Boolean) : Step()
    }

    /** The fields of the header read last. */
    private var at = 0L
    private var size = 0L
    private var mtime: Long? = null
    private var mode: Int? = null

    private var count = 0
    private var nameTable: ByteArray? = null
    private var nulDelimitedNames = false
    /** Name table offset to its name: members may share one, so each is decoded once. */
    private val longNames = HashMap<Int, Pair<ByteArray, String>>()

    /** Take the [size][Step.Table.size] bytes of the name table. */
    fun onTable(table: ByteArray) {
        longNames.clear()
        nameTable = table
        // COFF strings end at NUL; an LF inside one remains filename data.
        nulDelimitedNames = 0.toByte() in table
    }

    /** Take the name of a BSD member, stored before its data at [nameAt]. */
    fun onName(stored: ByteArray, nameAt: Long): Step {
        var end = stored.size
        while (end > 0 && stored[end - 1].toInt() == 0) end--
        val nameBytes = stored.copyOf(end)
        val dataSize = size - stored.size
        if (at == FIRST && isBsdSymbolTable(nameBytes.decodeToString())) return Step.Skip(dataSize, (size and 1L).toInt())
        limits.checkEntryCount(++count)
        return entry(nameDecoder.decodeStoredName(nameBytes, nameAt), nameBytes, dataSize, true)
    }

    /** Take the 60-byte [header] at [at], or return null when it is not a member header. */
    fun onHeader(header: ByteArray, at: Long): Step? {
        if ((header[58].toInt() and 0xFF) != 0x60 || (header[59].toInt() and 0xFF) != 0x0A) return null
        var nameEnd = 16
        while (nameEnd > 0 && header[nameEnd - 1].toInt() == 32) nameEnd--
        val nameField = header.copyOf(nameEnd)
        val rawName = nameField.decodeToString() // ASCII format markers, never the configured decoder
        val sizeText = header.decodeToString(48, 58).trim()
        if (sizeText.isEmpty() || sizeText.any { it !in '0'..'9' }) throw ArchiveFormatException("ar: invalid member size '$sizeText'", at + 48, rawName)
        val size = sizeText.toLong() // ten digits at most
        this.at = at
        this.size = size
        // Optional metadata: unparseable fields are reported as absent rather than failing the listing.
        mtime = header.decodeToString(16, 28).trim().takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
        mode = header.decodeToString(40, 48).trim().takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'7' } }
            ?.toIntOrNull(8)?.let { if (it and 0xF000 == 0) it or 0x8000 else it }
        val inTable = rawName.length > 1 && rawName[0] == '/' && rawName[1].isDigit()
        val inline = !thin || rawName == "/" || rawName == "//" || rawName == "/SYM64/"
        if (!inline && !inTable) throw ArchiveFormatException("ar: thin archive member does not use the name table", at, rawName)
        return when {
            rawName == "//" -> {
                if (size > MAX_NAME_TABLE) {
                    throw ArchiveFormatException("ar: name table of $size bytes exceeds the $MAX_NAME_TABLE this reader accepts", at, rawName)
                }
                Step.Table(size.toInt(), (size and 1L).toInt())
            }
            // Symbol tables: GNU's, and a leading BSD ranlib index.
            rawName == "/" || rawName == "/SYM64/" || rawName.isEmpty() -> Step.Skip(size, (size and 1L).toInt())
            at == FIRST && isBsdSymbolTable(rawName.removeSuffix("/")) -> Step.Skip(size, (size and 1L).toInt())
            rawName.startsWith("#1/") -> {
                val digits = rawName.substring(3)
                val length = digits.toLongOrNull()
                if (length == null || digits.any { it !in '0'..'9' }) throw ArchiveFormatException("ar: invalid BSD name length '$rawName'", at, rawName)
                if (length > size) throw ArchiveFormatException("ar: BSD name length $length exceeds member size $size", at, rawName)
                if (length > MAX_NAME) throw ArchiveFormatException("ar: BSD name length $length is too long", at, rawName)
                Step.Name(length.toInt(), rawName)
            }
            inTable -> {
                val digits = rawName.substring(1)
                val offset = digits.toIntOrNull()
                if (offset == null || digits.any { it !in '0'..'9' }) throw ArchiveFormatException("ar: invalid long-name offset '$rawName'", at, rawName)
                val table = nameTable ?: throw ArchiveFormatException("ar: missing long-name table", at, rawName)
                if (offset !in table.indices) throw ArchiveFormatException("ar: long-name offset $offset exceeds table", at, rawName)
                // The entry ceiling comes before any name is decoded.
                limits.checkEntryCount(++count)
                val (nameBytes, name) = longNames.getOrPut(offset) {
                    val bytes = longName(table, offset, rawName)
                    bytes to nameDecoder.decodeStoredName(bytes, at)
                }
                entry(name, nameBytes, size, inline)
            }
            else -> {
                limits.checkEntryCount(++count)
                val nameBytes = if (nameField.last().toInt() == '/'.code) nameField.copyOf(nameField.size - 1) else nameField
                entry(nameDecoder.decodeStoredName(nameBytes, at), nameBytes, size, true)
            }
        }
    }

    private fun entry(name: String, nameBytes: ByteArray, dataSize: Long, inline: Boolean): Step.Entry {
        val entry = ArchiveEntry(name, dataSize, false) {
            lastModifiedEpochSeconds = mtime
            unixMode = mode
            if (!inline) compressedSize = 0
        }.withNameBytes(nameBytes)
        return if (inline) Step.Entry(entry, dataSize, (size and 1L).toInt(), true) else Step.Entry(entry, 0, 0, false)
    }

    private fun longName(table: ByteArray, offset: Int, reference: String): ByteArray {
        val terminator = if (nulDelimitedNames) 0 else 0x0A
        var end = offset
        while (end < table.size && table[end].toInt() != terminator) {
            if (end - offset > MAX_NAME) throw ArchiveFormatException("ar: long name at table offset $offset is longer than $MAX_NAME bytes", at, reference)
            end++
        }
        if (end == table.size) throw ArchiveFormatException("ar: unterminated long name at table offset $offset", at, reference)
        // GNU's final slash frames the LF delimiter. Before a COFF NUL it is name data.
        return table.copyOfRange(offset, if (!nulDelimitedNames && end > offset && table[end - 1].toInt() == '/'.code) end - 1 else end)
    }

    private fun isBsdSymbolTable(name: String): Boolean = name == "__.SYMDEF" ||
        name == "__.SYMDEF SORTED" || name == "__.SYMDEF_64" || name == "__.SYMDEF_64 SORTED"

    companion object {
        const val MAGIC = "!<arch>\n"
        const val THIN_MAGIC = "!<thin>\n"
        const val HEADER_SIZE = 60
        const val BAD_HEADER = "ar: damaged or truncated member header"

        /** Where the first member starts, after the magic. */
        private const val FIRST = 8L

        /** Bytes writers and block devices leave after the last member: NUL and the LF that aligns members. */
        fun isPadding(byte: Byte): Boolean = byte.toInt() == 0 || byte.toInt() == 0x0A
    }
}
