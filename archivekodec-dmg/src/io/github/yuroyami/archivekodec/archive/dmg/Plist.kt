package io.github.yuroyami.archivekodec.archive.dmg

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder

/** A value of an XML property list: what a UDIF image's `blkx` resource needs. */
internal sealed class PlistValue {
    class Dict(val entries: Map<String, PlistValue>) : PlistValue() {
        operator fun get(key: String): PlistValue? = entries[key]
    }

    class Array(val items: List<PlistValue>) : PlistValue()
    class Text(val text: String) : PlistValue()
    class Data(val bytes: ByteArray) : PlistValue()
    class Other(val name: String, val text: String) : PlistValue()
}

/**
 * A bounded reader of Apple's XML property lists (`plist` 1.0): `dict`, `array`, `key`,
 * `string`, `data` (base64) and every other element kept as text. Comments, the XML
 * declaration, the doctype and processing instructions are skipped; the five predefined
 * entities and character references are decoded. Nesting deeper than [MAX_DEPTH] and any
 * malformed markup fail with [ArchiveFormatException].
 */
internal class Plist(private val text: String) {
    private var at = 0

    fun parse(): PlistValue {
        skipMisc()
        val root = element() ?: fail("property list has no root element")
        if (root.first != "plist") return root.second
        return root.second
    }

    private fun fail(message: String): Nothing = throw ArchiveFormatException("DMG: property list: $message (at character $at)")

    /** Skip whitespace, comments, the declaration, processing instructions and doctypes. */
    private fun skipMisc() {
        while (true) {
            while (at < text.length && text[at].isWhitespace()) at++
            when {
                text.startsWith("<!--", at) -> at = end("-->", at + 4)
                text.startsWith("<?", at) -> at = end("?>", at + 2)
                text.startsWith("<!", at) -> at = end(">", at + 2)
                else -> return
            }
        }
    }

    private fun end(token: String, from: Int): Int {
        val i = text.indexOf(token, from)
        if (i < 0) fail("unterminated markup")
        return i + token.length
    }

    /** The next element as its name and value, or null at a closing tag or the end. */
    private fun element(depth: Int = 0): Pair<String, PlistValue>? {
        if (depth > MAX_DEPTH) fail("nested deeper than $MAX_DEPTH")
        skipMisc()
        if (at >= text.length || text.startsWith("</", at)) return null
        if (text[at] != '<') fail("text outside an element")
        val close = text.indexOf('>', at)
        if (close < 0) fail("unterminated tag")
        var tag = text.substring(at + 1, close)
        at = close + 1
        val empty = tag.endsWith("/")
        if (empty) tag = tag.dropLast(1)
        val name = tag.trim().substringBefore(' ').substringBefore('\t').substringBefore('\n').substringBefore('\r')
        if (name.isEmpty()) fail("empty tag name")
        if (empty) {
            return name to when (name) {
                "dict" -> PlistValue.Dict(emptyMap())
                "array" -> PlistValue.Array(emptyList())
                "data" -> PlistValue.Data(ByteArray(0))
                "string", "key" -> PlistValue.Text("")
                else -> PlistValue.Other(name, "")
            }
        }
        val value: PlistValue = when (name) {
            "plist" -> {
                val inner = element(depth + 1)?.second ?: PlistValue.Dict(emptyMap())
                closing(name)
                inner
            }
            "dict" -> {
                val map = LinkedHashMap<String, PlistValue>()
                while (true) {
                    val key = element(depth + 1) ?: break
                    if (key.first != "key") fail("<dict> holds <${key.first}> where a <key> belongs")
                    val keyText = (key.second as PlistValue.Text).text
                    val item = element(depth + 1) ?: fail("<key>$keyText</key> has no value")
                    if (keyText !in map) map[keyText] = item.second
                }
                closing(name)
                PlistValue.Dict(map)
            }
            "array" -> {
                val items = ArrayList<PlistValue>()
                while (true) items += (element(depth + 1) ?: break).second
                closing(name)
                PlistValue.Array(items)
            }
            else -> {
                val start = at
                val stop = text.indexOf('<', at)
                if (stop < 0) fail("unterminated <$name>")
                at = stop
                val raw = text.substring(start, stop)
                closing(name)
                when (name) {
                    "data" -> PlistValue.Data(base64(raw))
                    "string", "key" -> PlistValue.Text(unescape(raw))
                    else -> PlistValue.Other(name, unescape(raw))
                }
            }
        }
        return name to value
    }

    private fun closing(name: String) {
        skipMisc()
        val expected = "</$name"
        if (!text.startsWith(expected, at)) fail("<$name> is not closed")
        at = end(">", at + expected.length)
    }

    private fun unescape(raw: String): String {
        if ('&' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '&') {
                out.append(c)
                i++
                continue
            }
            val semi = raw.indexOf(';', i)
            if (semi < 0 || semi - i > 12) fail("bad entity")
            val entity = raw.substring(i + 1, semi)
            when {
                entity == "amp" -> out.append('&')
                entity == "lt" -> out.append('<')
                entity == "gt" -> out.append('>')
                entity == "quot" -> out.append('"')
                entity == "apos" -> out.append('\'')
                entity.startsWith("#x") || entity.startsWith("#X") -> appendCode(out, entity.substring(2).toIntOrNull(16))
                entity.startsWith("#") -> appendCode(out, entity.substring(1).toIntOrNull())
                else -> fail("unknown entity &$entity;")
            }
            i = semi + 1
        }
        return out.toString()
    }

    private fun appendCode(out: StringBuilder, code: Int?) {
        if (code == null || code < 0 || code > 0x10FFFF) fail("bad character reference")
        if (code < 0x10000) out.append(code.toChar()) else {
            val v = code - 0x10000
            out.append((0xD800 + (v shr 10)).toChar()).append((0xDC00 + (v and 0x3FF)).toChar())
        }
    }

    private fun base64(raw: String): ByteArray {
        val out = ByteArrayBuilder(raw.length * 3 / 4 + 4)
        var bits = 0
        var count = 0
        for (c in raw) {
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+' -> 62
                '/' -> 63
                '=' -> break
                ' ', '\n', '\r', '\t' -> continue
                else -> fail("<data> has an invalid base64 character")
            }
            bits = (bits shl 6) or v
            count += 6
            if (count >= 8) {
                count -= 8
                out.append(((bits ushr count) and 0xFF).toByte())
            }
        }
        return out.takeByteArray()
    }

    private companion object {
        const val MAX_DEPTH = 64
    }
}
