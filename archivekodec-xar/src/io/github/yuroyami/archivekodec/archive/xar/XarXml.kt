package io.github.yuroyami.archivekodec.archive.xar

import io.github.yuroyami.archivekodec.base.ArchiveFormatException

/** One element of a parsed XML document: its name, attributes, child elements and own text. */
internal class XmlElement(val name: String, val attributes: Map<String, String>) {
    val children = ArrayList<XmlElement>()
    private val textBuilder = StringBuilder()
    val text: String get() = textBuilder.toString()

    fun appendText(s: CharSequence) {
        textBuilder.append(s)
    }

    fun child(name: String): XmlElement? = children.firstOrNull { it.name == name }

    fun childText(name: String): String? = child(name)?.text?.trim()
}

/**
 * A small, non-validating XML parser for XAR tables of contents: elements, attributes, text,
 * the five predefined entities and character references, CDATA, comments, processing
 * instructions and a DOCTYPE without an internal subset. Namespaces are kept in the names as
 * written. It uses no recursion, and refuses more than [maxDepth] open elements or
 * [maxElements] elements, so a hostile document cannot exhaust the stack or memory beyond
 * its own size.
 */
internal class XarXml(private val text: String, private val maxDepth: Int = 4096, private val maxElements: Int = 4_000_000) {
    private var p = 0

    private fun fail(message: String): Nothing = throw ArchiveFormatException("XAR: table of contents is not well-formed XML: $message at character $p")

    fun parse(): XmlElement {
        val stack = ArrayList<XmlElement>()
        var root: XmlElement? = null
        var count = 0
        while (p < text.length) {
            val c = text[p]
            if (c != '<') {
                val end = text.indexOf('<', p).let { if (it < 0) text.length else it }
                val top = stack.lastOrNull()
                if (top != null) top.appendText(decodeEntities(p, end))
                else if (text.substring(p, end).isNotBlank()) fail("text outside the root element")
                p = end
                continue
            }
            when {
                text.startsWith("<!--", p) -> {
                    val end = text.indexOf("-->", p + 4)
                    if (end < 0) fail("unterminated comment")
                    p = end + 3
                }
                text.startsWith("<![CDATA[", p) -> {
                    val end = text.indexOf("]]>", p + 9)
                    if (end < 0) fail("unterminated CDATA section")
                    val top = stack.lastOrNull() ?: fail("CDATA outside the root element")
                    top.appendText(text.substring(p + 9, end))
                    p = end + 3
                }
                text.startsWith("<?", p) -> {
                    val end = text.indexOf("?>", p + 2)
                    if (end < 0) fail("unterminated processing instruction")
                    p = end + 2
                }
                text.startsWith("<!", p) -> {
                    val end = text.indexOf('>', p)
                    if (end < 0) fail("unterminated declaration")
                    // Look for '[' only up to the '>': a scan of the rest of the text per declaration is quadratic.
                    for (i in p until end) if (text[i] == '[') fail("internal DTD subsets are not supported")
                    p = end + 1
                }
                text.startsWith("</", p) -> {
                    p += 2
                    val name = readName()
                    skipSpace()
                    if (p >= text.length || text[p] != '>') fail("malformed end tag")
                    p++
                    val top = stack.removeLastOrNull() ?: fail("end tag </$name> without a start tag")
                    if (top.name != name) fail("end tag </$name> does not close <${top.name}>")
                }
                else -> {
                    p++
                    val name = readName()
                    val attributes = LinkedHashMap<String, String>()
                    var selfClosing = false
                    while (true) {
                        skipSpace()
                        if (p >= text.length) fail("unterminated start tag")
                        val ch = text[p]
                        if (ch == '>') { p++; break }
                        if (ch == '/') {
                            if (p + 1 >= text.length || text[p + 1] != '>') fail("malformed start tag")
                            p += 2
                            selfClosing = true
                            break
                        }
                        val attribute = readName()
                        skipSpace()
                        if (p >= text.length || text[p] != '=') fail("attribute $attribute has no value")
                        p++
                        skipSpace()
                        if (p >= text.length || (text[p] != '"' && text[p] != '\'')) fail("attribute $attribute is not quoted")
                        val quote = text[p]
                        val end = text.indexOf(quote, p + 1)
                        if (end < 0) fail("unterminated attribute value")
                        attributes[attribute] = decodeEntities(p + 1, end).toString()
                        p = end + 1
                    }
                    if (++count > maxElements) fail("more than $maxElements elements")
                    val element = XmlElement(name, attributes)
                    val parent = stack.lastOrNull()
                    if (parent != null) parent.children.add(element)
                    else if (root == null) root = element
                    else fail("a second root element")
                    if (!selfClosing) {
                        if (stack.size >= maxDepth) fail("elements nest deeper than $maxDepth")
                        stack.add(element)
                    }
                }
            }
        }
        if (stack.isNotEmpty()) fail("<${stack.last().name}> is not closed")
        return root ?: fail("no root element")
    }

    private fun skipSpace() {
        while (p < text.length && (text[p] == ' ' || text[p] == '\t' || text[p] == '\n' || text[p] == '\r')) p++
    }

    private fun readName(): String {
        val start = p
        while (p < text.length) {
            val c = text[p]
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '>' || c == '/' || c == '=' || c == '<' || c == '"' || c == '\'') break
            p++
        }
        if (p == start) fail("missing name")
        return text.substring(start, p)
    }

    private fun decodeEntities(from: Int, to: Int): CharSequence {
        // Search only [from, to): indexOf would scan the rest of the TOC for every text run.
        var amp = from
        while (amp < to && text[amp] != '&') amp++
        if (amp >= to) return text.subSequence(from, to)
        val out = StringBuilder(to - from)
        var i = from
        while (i < to) {
            val c = text[i]
            if (c != '&') { out.append(c); i++; continue }
            var semi = i + 1
            while (semi < to && semi - i <= 12 && text[semi] != ';') semi++
            if (semi >= to || text[semi] != ';') fail("unterminated entity reference")
            val ref = text.substring(i + 1, semi)
            when {
                ref == "lt" -> out.append('<')
                ref == "gt" -> out.append('>')
                ref == "amp" -> out.append('&')
                ref == "quot" -> out.append('"')
                ref == "apos" -> out.append('\'')
                ref.startsWith("#x") || ref.startsWith("#X") -> appendCodePoint(out, ref.substring(2).toIntOrNull(16))
                ref.startsWith("#") -> appendCodePoint(out, ref.substring(1).toIntOrNull())
                else -> fail("unknown entity &$ref;")
            }
            i = semi + 1
        }
        return out
    }

    private fun appendCodePoint(out: StringBuilder, code: Int?) {
        if (code == null || code < 0 || code > 0x10FFFF || code in 0xD800..0xDFFF) fail("invalid character reference")
        if (code < 0x10000) {
            out.append(code.toChar())
        } else {
            val v = code - 0x10000
            out.append((0xD800 + (v shr 10)).toChar())
            out.append((0xDC00 + (v and 0x3FF)).toChar())
        }
    }
}
